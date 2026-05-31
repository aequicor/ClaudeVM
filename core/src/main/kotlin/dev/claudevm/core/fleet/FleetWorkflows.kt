package dev.claudevm.core.fleet
import dev.claudevm.core.workflow.steps.*

import dev.claudevm.core.backend.GuestCredentials
import dev.claudevm.core.backend.VmBackend
import dev.claudevm.core.model.FleetConfig
import dev.claudevm.core.model.GoldenImageSpec
import dev.claudevm.core.model.TaskAssignment
import dev.claudevm.core.model.WorkerId
import dev.claudevm.core.workflow.Step
import dev.claudevm.core.workflow.Workflow

/**
 * Builds the three concrete [Workflow]s the fleet runs, each as an ordered list of idempotent [Step]s
 * using the CANONICAL step ids so `workflow.yaml` and the UI stay consistent.
 *
 * This class only ASSEMBLES steps; the steps themselves (in
 * [dev.claudevm.core.workflow.steps]) hold the logic. A [dev.claudevm.core.workflow.WorkflowRunner]
 * executes them: it skips satisfied steps, retries per policy, persists progress, and streams events.
 *
 * SECURITY posture wired in by construction:
 *  - No ANTHROPIC_API_KEY is ever required or read. computer-use comes from Claude Desktop on the
 *    user's subscription, signed in by a human inside the VM.
 *  - Claude/GitHub sign-ins are MANUAL, by hand, inside each VM. We never automate or inject them.
 *  - git/gh authenticate via a credential helper reading GH_TOKEN from the GUEST environment at
 *    runtime; no token is ever hardcoded, persisted, or logged.
 *  - The guest local-admin password ([GuestCredentials]) is a throwaway sandbox account held in memory
 *    only — never logged, never persisted, never placed in StepContext.
 */
class FleetWorkflows(
    private val config: FleetConfig,
    private val backend: VmBackend,
) {

    /**
     * "golden-image": build the shared parent disk.
     *
     * Order: preflight -> ensure-workdir -> create-golden-vm -> install-windows (MANUAL) ->
     * wait-guest-ready -> provision-tooling -> finalize-golden.
     *
     * [credentials] are the sandbox local-admin account used for guest exec; they may be null before
     * the human has created the account during Windows setup, in which case the guest-touching steps
     * simply report "not ready yet" and the workflow stops at the manual handoff.
     */
    fun goldenImageWorkflow(spec: GoldenImageSpec, credentials: GuestCredentials?): Workflow {
        // The golden VM is addressed via a synthetic WorkerSpec (see goldenWorkerSpec()).
        val goldenSpec = config.goldenWorkerSpec()

        // Everything past the manual install gate needs working guest exec, which needs credentials. If
        // they are absent we still BUILD the full step list (so the UI shows the whole plan), but those
        // steps will surface a clear error when run without an account — the workflow cannot get past
        // install-windows until the human provides the sandbox login anyway.
        val creds = credentials ?: GuestCredentials("", "")

        val steps: List<Step> = listOf(
            // preflight: cheap host-side gate. We do NOT re-probe the hypervisor here (the doctor screen
            // / FleetManager owns deep checks); this just asserts the ISO needed to BUILD the image is
            // configured, failing fast with a clear message rather than deep in VM creation.
            PreflightStep(config, spec),
            EnsureWorkdirStep(config),
            CreateGoldenVmStep(config, backend),
            // MANUAL handoff: Windows install + first sign-in + sandbox account. Detected, never driven.
            InstallWindowsStep(config, backend, credentials),
            WaitGuestReadyStep(config, backend, creds, goldenSpec),
            ProvisionToolingStep(config, backend, creds, goldenSpec),
            FinalizeGoldenStep(config, backend, goldenSpec),
        )

        return Workflow(id = "golden-image", title = "Build golden image", steps = steps)
    }

    /**
     * "worker-<index>": create one worker from the golden parent and load the project onto its branch.
     *
     * Order: create-diff-disk -> create-vm -> start-vm -> wait-guest-ready -> load-project -> report.
     * (create-diff-disk and create-vm both delegate to the idempotent backend.createWorker, which makes
     * the differencing disk and the VM together; the second step is normally a confirming SKIP.)
     */
    fun createWorkerWorkflow(id: WorkerId, credentials: GuestCredentials): Workflow {
        val spec = config.workerSpec(id)
        val steps = listOf(
            // create-diff-disk + create-vm: backend.createWorker makes both; we keep both canonical
            // stage ids for the UI, and the second step is a confirming SKIP (see step docs).
            CreateDiffDiskStep(config, backend, id),
            CreateVmStep(config, backend, id),
            StartWorkerStep(config, backend, id),
            WaitGuestReadyStep(config, backend, credentials, spec),
            LoadProjectStep(config, backend, credentials, id),
            ReportStep(config, backend, credentials, id),
        )
        return Workflow(id = id.toString(), title = "Create ${id}", steps = steps)
    }

    /**
     * "task-worker-<index>": run a headless `claude -p` task on a worker, optionally committing/pushing.
     *
     * Order: ensure-running -> run-claude -> commit-push -> report.
     */
    fun runTaskWorkflow(id: WorkerId, assignment: TaskAssignment, credentials: GuestCredentials): Workflow {
        val steps = listOf(
            EnsureRunningStep(config, backend, id),
            RunClaudeStep(config, backend, credentials, id, assignment),
            CommitPushStep(config, backend, credentials, id, assignment),
            ReportStep(config, backend, credentials, id),
        )
        return Workflow(id = "task-${id}", title = "Run task on ${id}", steps = steps)
    }
}
