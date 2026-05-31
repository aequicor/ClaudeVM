package dev.claudevm.core.workflow.steps

import dev.claudevm.core.backend.GuestCredentials
import dev.claudevm.core.backend.VmBackend
import dev.claudevm.core.log.error
import dev.claudevm.core.log.info
import dev.claudevm.core.log.warn
import dev.claudevm.core.model.FleetConfig
import dev.claudevm.core.model.GoldenImageSpec
import dev.claudevm.core.model.GuestResult
import dev.claudevm.core.model.PowerState
import dev.claudevm.core.model.TaskAssignment
import dev.claudevm.core.model.WorkerId
import dev.claudevm.core.model.WorkerSpec
import dev.claudevm.core.provision.Provisioning
import dev.claudevm.core.workflow.RetryPolicy
import dev.claudevm.core.workflow.Step
import dev.claudevm.core.workflow.StepContext
import kotlinx.coroutines.delay
import java.nio.file.Files

/**
 * Concrete [Step] implementations for the golden-image, worker-create and task-run workflows.
 *
 * Design rules followed throughout (these mirror the [Step] contract):
 *  - [Step.isSatisfied] is a CHEAP, side-effect-free probe. For guest state it is at most one
 *    PowerShell Direct round-trip; it never mutates anything. If it returns true the runner SKIPS run().
 *  - [Step.run] does the work and is itself idempotent where it can be (it relies on idempotent backend
 *    ops and idempotent guest commands), so a resumed workflow "fills in" only what is missing.
 *  - Human-gated steps (Windows install/sign-in, Claude login, computer-use toggle) are NEVER automated
 *    around. They detect completion via isSatisfied and otherwise throw a clear manual-handoff error so
 *    the runner stops and the UI shows exactly what the person must do — no infinite polling.
 *  - SECRETS: a guest local-admin password lives only in [GuestCredentials] in memory. No password and
 *    no GH_TOKEN is ever written to [StepContext.values] or to the log. Reporting steps store only
 *    commit metadata.
 */

/** A [WorkerSpec] derived purely from config — every step that talks to the backend needs one. */
internal fun FleetConfig.workerSpec(id: WorkerId): WorkerSpec =
    WorkerSpec(
        id = id,
        vmName = vmName(id),
        parentVhdx = goldenVhdxPath,
        diffVhdx = diffVhdxPath(id),
        resources = perWorker,
        switchName = switchName,
        network = network,
    )

/** A [GoldenImageSpec] derived from config — the create/probe golden steps share it. */
internal fun FleetConfig.goldenSpec(): GoldenImageSpec =
    GoldenImageSpec(
        isoPath = windowsIsoPath,
        outputVhdx = goldenVhdxPath,
        resources = perWorker,
        switchName = switchName,
    )

/** Stable VM name for the golden image's own VM (distinct from any worker, e.g. "claude-fleet-wgolden"). */
internal fun FleetConfig.goldenVmName(): String = "${vmNamePrefix}golden"

/**
 * A [WorkerSpec] that addresses the GOLDEN image's VM for guest exec / power ops.
 *
 * `execInGuest`, `stopWorker` and `powerState` are all keyed on a [WorkerSpec], but the golden VM is
 * not a worker — it writes directly to the golden VHDX and has no differencing child. We model it with
 * the golden disk as BOTH `parentVhdx` and `diffVhdx` (the backend only needs the VM name to target a
 * running guest for exec/stop/power). The synthetic [WorkerId] index 0 keeps it clearly out of the
 * 1..fleetSize range so it can never collide with a real worker.
 */
internal fun FleetConfig.goldenWorkerSpec(): WorkerSpec =
    WorkerSpec(
        id = WorkerId(0),
        vmName = goldenVmName(),
        parentVhdx = goldenVhdxPath,
        diffVhdx = goldenVhdxPath,
        resources = perWorker,
        switchName = switchName,
        network = network,
    )

/**
 * Thrown by a human-gated step when the human has not finished their part yet. Carrying a distinct type
 * lets the UI render manual-handoff guidance differently from a genuine failure if it wants to; the
 * message alone is already actionable.
 */
class ManualHandoffRequiredException(message: String) : RuntimeException(message)

// ===========================================================================
// GOLDEN IMAGE — workflow id "golden-image"
// ===========================================================================

/**
 * preflight: cheap host-side gate before we start building the golden image.
 *
 * Deep hypervisor/host checks (Hyper-V feature on, VT-x, free disk) belong to the doctor/preflight
 * screen and [dev.claudevm.core.backend.VmBackend.checkAvailable]; duplicating them here would be slow
 * and side-effectful. This step only asserts the one thing the golden BUILD specifically needs that the
 * generic backend probe doesn't: a Windows install ISO. It fails fast with an actionable message rather
 * than deep inside VM creation.
 *
 * isSatisfied: the ISO is configured and present on disk. (If the golden image already exists, the build
 * can proceed without an ISO — so we treat a present golden disk as satisfying preflight too.)
 */
class PreflightStep(
    private val config: FleetConfig,
    private val spec: GoldenImageSpec,
) : Step {
    override val id = "preflight"
    override val description = "Check prerequisites for building the golden image"

    private fun isoPresent(): Boolean {
        val iso = spec.isoPath ?: return false
        return Files.isRegularFile(iso)
    }

    override suspend fun isSatisfied(ctx: StepContext): Boolean =
        // Either the ISO is available (we can build) or the golden disk already exists (nothing to build).
        isoPresent() || Files.isRegularFile(config.goldenVhdxPath)

    override suspend fun run(ctx: StepContext) {
        // We only get here if neither condition holds. The only fixable cause is a missing/wrong ISO.
        val msg =
            "Cannot build the golden image: no Windows install ISO is configured or it is missing " +
                "(expected at ${spec.isoPath ?: "<not set>"}). Set the ISO path in the fleet config and re-run."
        ctx.log.error(id, msg)
        throw IllegalStateException(msg)
    }
}

/**
 * ensure-workdir: make sure [FleetConfig.workDir] and the per-worker parent dir exist on the HOST.
 *
 * `Files.createDirectories` is itself idempotent, but we still gate run() on the probe to keep the
 * step's reported status meaningful (SKIPPED vs DONE).
 */
class EnsureWorkdirStep(private val config: FleetConfig) : Step {
    override val id = "ensure-workdir"
    override val description = "Create host work directories"

    private val workersDir = config.workDir.resolve("workers")

    override suspend fun isSatisfied(ctx: StepContext): Boolean =
        Files.isDirectory(config.workDir) && Files.isDirectory(workersDir)

    override suspend fun run(ctx: StepContext) {
        ctx.log.info(id, "Creating work dir ${config.workDir} and workers dir $workersDir")
        Files.createDirectories(config.workDir)
        Files.createDirectories(workersDir)
    }
}

/**
 * create-golden-vm: build the golden parent VHDX + VM from the ISO via the backend.
 *
 * Idempotency: probe with [VmBackend.goldenImageExists]; the backend's [VmBackend.createGoldenImage] is
 * also expected to be a no-op/repair if partially present.
 */
class CreateGoldenVmStep(
    private val config: FleetConfig,
    private val backend: VmBackend,
) : Step {
    override val id = "create-golden-vm"
    override val description = "Create golden VM and parent disk from ISO"

    override suspend fun isSatisfied(ctx: StepContext): Boolean =
        backend.goldenImageExists(config.goldenSpec())

    override suspend fun run(ctx: StepContext) {
        ctx.log.info(id, "Creating golden image at ${config.goldenVhdxPath}")
        backend.createGoldenImage(config.goldenSpec(), ctx.log)
    }
}

/**
 * install-windows: MANUAL handoff.
 *
 * Installing/activating Windows and creating the sandbox local-admin account is a human task (or driven
 * by an unattend file the backend supplies); either way we must not script around the human. We detect
 * completion by checking the guest answers PowerShell Direct with the sandbox credentials. If it does
 * NOT answer, we throw a clear manual-handoff error so the runner STOPS — we do not loop waiting for a
 * person.
 */
class InstallWindowsStep(
    private val config: FleetConfig,
    private val backend: VmBackend,
    private val credentials: GuestCredentials?,
) : Step {
    override val id = "install-windows"
    override val description = "Complete Windows installation and sign-in (manual)"

    private val spec = config.goldenWorkerSpec()

    // Single quick probe; NOT a long retry loop — a human either finished Windows setup or didn't.
    // We require credentials (the sandbox account the unattend file creates) to even attempt the probe;
    // with none we treat the guest as unreachable and fall through to the manual-handoff message.
    private suspend fun guestReachable(ctx: StepContext): Boolean {
        val creds = credentials ?: return false
        return runCatching {
            backend.execInGuest(spec, Provisioning.ping(), creds, ctx.log).ok
        }.getOrDefault(false)
    }

    override suspend fun isSatisfied(ctx: StepContext): Boolean = guestReachable(ctx)

    override suspend fun run(ctx: StepContext) {
        // If we reached run(), the probe said the guest is NOT answering yet. That means Windows setup /
        // first sign-in is incomplete. Surface a precise, non-looping handoff and STOP (do not poll a
        // human). The runner marks the step FAILED and the UI shows this message verbatim.
        val msg =
            "Manual step required: finish the Windows installation and first sign-in inside the golden " +
                "VM '${spec.vmName}' (let the unattend file create the sandbox local-admin account and " +
                "reach the desktop), then re-run this workflow. " +
                "ClaudeVM never automates Windows setup or any sign-in."
        ctx.log.warn(id, msg)
        throw ManualHandoffRequiredException(msg)
    }
}

/**
 * wait-guest-ready: poll PowerShell Direct until the guest answers, bounded by [retryPolicy].
 *
 * This is the automatable readiness wait AFTER a known-good guest boots (vs the manual install gate).
 * The probe and run() do the same trivial echo; the runner's retry loop provides the backoff, and we
 * also sleep between in-run polls so a single attempt can ride out a slow boot.
 */
class WaitGuestReadyStep(
    private val config: FleetConfig,
    private val backend: VmBackend,
    private val credentials: GuestCredentials,
    private val spec: WorkerSpec,
    private val pollAttempts: Int = 30,
    private val pollIntervalMs: Long = 5_000,
) : Step {
    override val id = "wait-guest-ready"
    override val description = "Wait for guest to accept PowerShell Direct"

    // A few coarse retries on top of the in-run polling, in case PowerShell Direct itself is flaky.
    override val retryPolicy = RetryPolicy.retries(maxAttempts = 3, initialBackoffMs = 5_000)

    private suspend fun reachable(ctx: StepContext): Boolean =
        runCatching { backend.execInGuest(spec, Provisioning.ping(), credentials, ctx.log).ok }
            .getOrDefault(false)

    override suspend fun isSatisfied(ctx: StepContext): Boolean = reachable(ctx)

    override suspend fun run(ctx: StepContext) {
        ctx.log.info(id, "Waiting for ${spec.vmName} to accept PowerShell Direct…")
        repeat(pollAttempts) { attempt ->
            if (reachable(ctx)) {
                ctx.log.info(id, "${spec.vmName} is responsive")
                return
            }
            ctx.log.info(id, "Guest not ready yet (poll ${attempt + 1}/$pollAttempts); waiting…")
            delay(pollIntervalMs)
        }
        // Bounded: give up after pollAttempts so we never loop forever.
        throw IllegalStateException(
            "Guest ${spec.vmName} did not become responsive after ${pollAttempts} polls. " +
                "Check the VM booted and the sandbox account is valid, then re-run."
        )
    }
}

/**
 * provision-tooling: run setup.ps1 in the guest to install git, gh, Claude Code and Claude Desktop.
 *
 * isSatisfied runs the combined `git --version; gh --version; claude --version` probe. NOTE this proves
 * the tooling is INSTALLED, not that the human is signed in to Claude/GitHub — those logins are manual,
 * by design, and happen later inside the VM.
 */
class ProvisionToolingStep(
    private val config: FleetConfig,
    private val backend: VmBackend,
    private val credentials: GuestCredentials,
    private val spec: WorkerSpec,
) : Step {
    override val id = "provision-tooling"
    override val description = "Install git, gh, Claude Code and Claude Desktop in the guest"

    // Installers can hit transient network hiccups; allow a couple of retries.
    override val retryPolicy = RetryPolicy.retries(maxAttempts = 2, initialBackoffMs = 10_000)

    override suspend fun isSatisfied(ctx: StepContext): Boolean =
        runCatching {
            backend.execInGuest(spec, Provisioning.verifyToolingInstalled(), credentials, ctx.log).ok
        }.getOrDefault(false)

    override suspend fun run(ctx: StepContext) {
        ctx.log.info(id, "Running guest provisioning script ${Provisioning.GUEST_SETUP_SCRIPT}")
        val result = backend.execInGuest(spec, Provisioning.runSetupScript(), credentials, ctx.log)
        if (!result.ok) {
            throw IllegalStateException(
                "Provisioning script failed (exit ${result.exitCode}). " +
                    "See the guest log above; re-run to retry the install."
            )
        }
        // Confirm the CLIs actually answer now — the script could exit 0 yet leave PATH stale.
        val verify = backend.execInGuest(spec, Provisioning.verifyToolingInstalled(), credentials, ctx.log)
        if (!verify.ok) {
            throw IllegalStateException(
                "Tooling check failed after provisioning (git/gh/claude --version). " +
                    "A reboot may be needed to refresh PATH; re-run the workflow."
            )
        }
    }
}

/**
 * finalize-golden: stop the golden VM so its parent VHDX is in a clean, consistent state before any
 * worker attaches a differencing child to it.
 *
 * SYSPREP TRADEOFF (intentionally NOT performed here — see this note):
 *  - `sysprep /generalize` would strip the machine SID and unique identifiers so each worker boots with
 *    a fresh identity, avoiding SID collisions on a domain. BUT generalize also wipes the user profile
 *    and forces the out-of-box experience again — which would DESTROY any Claude/GitHub sign-in the
 *    human performed in the golden image and force them to repeat it in every worker.
 *  - Our workers are isolated, non-domain sandboxes that never join Active Directory, so duplicate SIDs
 *    are practically harmless here. We therefore SKIP sysprep and keep the provisioned, (optionally)
 *    signed-in profile intact. If you ever domain-join these VMs, revisit this and generalize instead.
 *
 * isSatisfied: the VM is already OFF.
 */
class FinalizeGoldenStep(
    private val config: FleetConfig,
    private val backend: VmBackend,
    private val spec: WorkerSpec,
) : Step {
    override val id = "finalize-golden"
    override val description = "Stop the golden VM to leave a clean parent disk"

    override suspend fun isSatisfied(ctx: StepContext): Boolean =
        backend.powerState(spec) == PowerState.OFF

    override suspend fun run(ctx: StepContext) {
        ctx.log.info(id, "Stopping golden VM ${spec.vmName} to finalize the parent disk")
        // Graceful stop; the backend may fall back to force if the guest hangs.
        backend.stopWorker(spec, ctx.log, force = false)
    }
}

// ===========================================================================
// WORKER — workflow id "worker-<index>"
// ===========================================================================

/**
 * create-diff-disk: ensure the worker's differencing child VHDX (parent = golden) exists.
 *
 * The backend's [VmBackend.createWorker] makes BOTH the differencing disk AND the VM atomically (the
 * disk and VM binding are created together on Hyper-V). We keep two canonical stage ids for the UI /
 * workflow.yaml, but both delegate to the single idempotent backend call: whichever step runs first
 * materializes everything, and the other then finds it already present and is skipped. This is safe
 * precisely because [VmBackend.createWorker] is documented to be a no-op/repair when already present.
 *
 * Idempotency probe: the diff VHDX file exists on the host (or the whole worker already exists).
 */
class CreateDiffDiskStep(
    private val config: FleetConfig,
    private val backend: VmBackend,
    private val id_: WorkerId,
) : Step {
    override val id = "create-diff-disk"
    override val description = "Create the worker's differencing disk from the golden parent"

    private val spec = config.workerSpec(id_)

    override suspend fun isSatisfied(ctx: StepContext): Boolean =
        Files.exists(spec.diffVhdx) || backend.workerExists(spec)

    override suspend fun run(ctx: StepContext) {
        ctx.log.info(id, "Creating worker ${spec.vmName} (diff disk ${spec.diffVhdx} on parent ${spec.parentVhdx})")
        // Creates the differencing disk and the VM together; the create-vm step will then be satisfied.
        backend.createWorker(spec, ctx.log)
    }

    // Best-effort cleanup: if the worker create fails, tear down the half-made disk/VM so a fresh re-run
    // starts clean. The golden PARENT is never touched (deleteDisks only removes the child diff disk).
    override suspend fun rollback(ctx: StepContext) {
        ctx.log.warn(id, "Rolling back: destroying partially-created worker ${spec.vmName}")
        runCatching { backend.destroyWorker(spec, ctx.log, deleteDisks = true) }
    }
}

/**
 * create-vm: ensure the worker VM bound to the differencing disk exists.
 *
 * In practice [CreateDiffDiskStep] already created the VM via the same atomic backend call; this step is
 * therefore usually a SKIP that simply confirms the VM is present (and repairs it if, e.g., the disk
 * existed but the VM was deleted). See [CreateDiffDiskStep] for why double-delegation is safe.
 *
 * Idempotency probe: [VmBackend.workerExists].
 */
class CreateVmStep(
    private val config: FleetConfig,
    private val backend: VmBackend,
    private val id_: WorkerId,
) : Step {
    override val id = "create-vm"
    override val description = "Create the worker VM bound to the differencing disk"

    private val spec = config.workerSpec(id_)

    override suspend fun isSatisfied(ctx: StepContext): Boolean = backend.workerExists(spec)

    override suspend fun run(ctx: StepContext) {
        ctx.log.info(id, "Ensuring worker VM ${spec.vmName} exists")
        backend.createWorker(spec, ctx.log)
    }
}

/** start-vm: power on the worker. isSatisfied = already RUNNING. */
class StartWorkerStep(
    private val config: FleetConfig,
    private val backend: VmBackend,
    private val id_: WorkerId,
) : Step {
    override val id = "start-vm"
    override val description = "Start the worker VM"

    private val spec = config.workerSpec(id_)

    override suspend fun isSatisfied(ctx: StepContext): Boolean =
        backend.powerState(spec) == PowerState.RUNNING

    override suspend fun run(ctx: StepContext) {
        ctx.log.info(id, "Starting worker ${spec.vmName}")
        backend.startWorker(spec, ctx.log)
    }
}

/**
 * load-project: configure the git credential helper (GH_TOKEN-from-environment), clone the project, and
 * check out the worker's isolated branch.
 *
 * SECURITY: the credential helper reads GH_TOKEN from the GUEST ENVIRONMENT at runtime; no token is
 * embedded here, persisted, or logged. See [Provisioning.gitConfigureCredentialHelper].
 *
 * Idempotency probe: repo dir + the expected branch already exist/current in the guest.
 */
class LoadProjectStep(
    private val config: FleetConfig,
    private val backend: VmBackend,
    private val credentials: GuestCredentials,
    private val id_: WorkerId,
) : Step {
    override val id = "load-project"
    override val description = "Clone project and check out the worker branch"

    private val spec = config.workerSpec(id_)

    override suspend fun isSatisfied(ctx: StepContext): Boolean =
        runCatching {
            backend.execInGuest(spec, Provisioning.verifyProjectLoaded(config, id_), credentials, ctx.log).ok
        }.getOrDefault(false)

    override suspend fun run(ctx: StepContext) {
        // 1) Install the GH_TOKEN-from-environment credential helper (no secret in the command).
        ctx.log.info(id, "Configuring git credential helper (reads GH_TOKEN from the guest environment)")
        backend.execInGuest(spec, Provisioning.gitConfigureCredentialHelper(), credentials, ctx.log)
            .throwIfFailed("configure git credential helper")

        // 2) Clone — only if not already present, so a resumed run does not error on an existing dir.
        val alreadyCloned = runCatching {
            backend.execInGuest(spec, Provisioning.repoExists(), credentials, ctx.log).ok
        }.getOrDefault(false)

        if (!alreadyCloned) {
            ctx.log.info(id, "Cloning ${config.projectRepoUrl} into ${Provisioning.GUEST_REPO_DIR}")
            backend.execInGuest(spec, Provisioning.gitClone(config), credentials, ctx.log)
                .throwIfFailed("git clone")
        } else {
            ctx.log.info(id, "Repo already present; skipping clone")
        }

        // 3) Create/switch to the isolated worker branch.
        val branch = config.branchFor(id_)
        ctx.log.info(id, "Checking out worker branch $branch")
        backend.execInGuest(spec, Provisioning.gitCheckoutWorkerBranch(config, id_), credentials, ctx.log)
            .throwIfFailed("git checkout -b $branch")
    }
}

/**
 * report: read the last commit on the worker branch via `git log` and store a SHORT summary in
 * [StepContext.values]. Stores commit metadata only — never a token or password.
 */
class ReportStep(
    private val config: FleetConfig,
    private val backend: VmBackend,
    private val credentials: GuestCredentials,
    private val id_: WorkerId,
) : Step {
    override val id = "report"
    override val description = "Record the worker's last commit"

    private val spec = config.workerSpec(id_)

    // Reporting is observational; it has no persistent "done" state to probe, so always run it (cheap).
    override suspend fun isSatisfied(ctx: StepContext): Boolean = false

    override suspend fun run(ctx: StepContext) {
        val result = runCatching {
            backend.execInGuest(spec, Provisioning.gitLastCommitSummary(), credentials, ctx.log)
        }.getOrNull()

        val summary = result?.stdout?.trim()?.lineSequence()?.firstOrNull()?.takeIf { it.isNotBlank() }
            ?: "no commits yet"
        // Plain commit metadata only — safe to persist with progress.
        ctx.values["lastCommit"] = summary
        ctx.values["branch"] = config.branchFor(id_)
        ctx.log.info(id, "Worker ${spec.vmName} last commit: $summary")
    }
}

// ===========================================================================
// TASK — workflow id "task-worker-<index>"
// ===========================================================================

/** ensure-running: start the worker if it is not already RUNNING (idempotent). */
class EnsureRunningStep(
    private val config: FleetConfig,
    private val backend: VmBackend,
    private val id_: WorkerId,
) : Step {
    override val id = "ensure-running"
    override val description = "Ensure the worker VM is running"

    private val spec = config.workerSpec(id_)

    override suspend fun isSatisfied(ctx: StepContext): Boolean =
        backend.powerState(spec) == PowerState.RUNNING

    override suspend fun run(ctx: StepContext) {
        ctx.log.info(id, "Worker ${spec.vmName} not running; starting it")
        backend.startWorker(spec, ctx.log)
    }
}

/**
 * run-claude: headless `claude -p "<prompt>"` in the repo dir, streaming guest output to the LogSink.
 *
 * AUTH/ToS (surfaced as a warning, NOT a blocker):
 *  - Runs on the human's claude.ai SUBSCRIPTION signed in by hand inside the VM. No ANTHROPIC_API_KEY,
 *    no injected OAuth token. computer-use (if used) comes from Claude Desktop, not the API.
 *  - Today `claude -p` consumes the SAME interactive usage limits as a normal session. From 2026-06-15
 *    it draws from a SEPARATE monthly Agent SDK credit instead. Running >=3 of these in parallel on one
 *    subscription is resource-heavy and near the edge of normal individual use — not an always-on /
 *    business scenario.
 *
 * This step is intentionally NOT idempotent-skippable: re-running re-issues the task. The commit/report
 * steps that follow capture the outcome.
 */
class RunClaudeStep(
    private val config: FleetConfig,
    private val backend: VmBackend,
    private val credentials: GuestCredentials,
    private val id_: WorkerId,
    private val assignment: TaskAssignment,
) : Step {
    override val id = "run-claude"
    override val description = "Run claude -p in the guest"

    private val spec = config.workerSpec(id_)

    override suspend fun isSatisfied(ctx: StepContext): Boolean = false

    override suspend fun run(ctx: StepContext) {
        ctx.log.warn(
            id,
            "Running 'claude -p' on the user's subscription. Note: until 2026-06-15 this consumes " +
                "interactive usage limits; afterwards it uses the separate Agent SDK monthly credit. " +
                "Running a fleet of workers in parallel is resource-heavy."
        )
        ctx.log.info(id, "Dispatching task to ${spec.vmName}")
        // execInGuest streams stdout/stderr to ctx.log already, so the UI sees claude's output live.
        // We never log the prompt at WARN/ERROR or place it in values — it is the user's content, and
        // we keep values free of anything but safe metadata.
        val result = backend.execInGuest(spec, Provisioning.runClaude(assignment.prompt), credentials, ctx.log)
        if (!result.ok) {
            throw IllegalStateException(
                "claude -p exited ${result.exitCode} on ${spec.vmName}. " +
                    "If this is an auth/limit issue, sign in to Claude inside the VM or check usage limits."
            )
        }
    }
}

/**
 * commit-push: stage/commit/push the worker branch — only when [TaskAssignment.commitAndPush] is set.
 *
 * `git push` authenticates via the credential helper (GH_TOKEN from the guest environment). No token is
 * present in any command, value, or log line here.
 */
class CommitPushStep(
    private val config: FleetConfig,
    private val backend: VmBackend,
    private val credentials: GuestCredentials,
    private val id_: WorkerId,
    private val assignment: TaskAssignment,
) : Step {
    override val id = "commit-push"
    override val description = "Commit and push the worker branch"

    private val spec = config.workerSpec(id_)

    // If the task did not ask to push, the step is trivially satisfied (becomes a SKIP).
    override suspend fun isSatisfied(ctx: StepContext): Boolean = !assignment.commitAndPush

    override suspend fun run(ctx: StepContext) {
        ctx.log.info(id, "Committing and pushing ${config.branchFor(id_)} (auth via GH_TOKEN in guest env)")
        backend.execInGuest(spec, Provisioning.gitCommitAndPush(config, id_), credentials, ctx.log)
            .throwIfFailed("git commit/push")
    }
}

// --- small shared helper ---

/** Throw a uniform error on a failed guest command, keeping stderr short and secret-free in the message. */
private fun GuestResult.throwIfFailed(what: String): GuestResult {
    if (!ok) {
        throw IllegalStateException("Guest command failed ($what): exit $exitCode ${stderr.trim().take(300)}")
    }
    return this
}
