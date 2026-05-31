package dev.claudevm.core.fleet

import dev.claudevm.core.backend.GuestCredentials
import dev.claudevm.core.backend.VmBackend
import dev.claudevm.core.log.LogLine
import dev.claudevm.core.log.LogSink
import dev.claudevm.core.log.error
import dev.claudevm.core.log.info
import dev.claudevm.core.log.warn
import dev.claudevm.core.model.Checkpoint
import dev.claudevm.core.model.CommitInfo
import dev.claudevm.core.model.FleetConfig
import dev.claudevm.core.model.GoldenImageSpec
import dev.claudevm.core.model.GoldenImageState
import dev.claudevm.core.model.GoldenImageStatus
import dev.claudevm.core.model.GuestCommand
import dev.claudevm.core.model.GuestShell
import dev.claudevm.core.model.PowerState
import dev.claudevm.core.model.PreflightReport
import dev.claudevm.core.model.TaskAssignment
import dev.claudevm.core.model.TaskTarget
import dev.claudevm.core.model.VmStatus
import dev.claudevm.core.model.WorkerId
import dev.claudevm.core.model.WorkerRuntime
import dev.claudevm.core.model.WorkerSpec
import dev.claudevm.core.preflight.HostPreflight
import dev.claudevm.core.workflow.WorkflowEvent
import dev.claudevm.core.workflow.WorkflowRunner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap

/**
 * The concrete [FleetController]: orchestrates the golden image + a fleet of isolated worker VMs by
 * wiring a [VmBackend] (Hyper-V / VirtualBox), the [WorkflowRunner] (idempotent, resumable steps) and
 * the injected [FleetWorkflows] (which builds the actual step lists).
 *
 * CONCURRENCY MODEL
 *  - All mutable UI state lives in [MutableStateFlow]s, mutated only via `.update { }` so concurrent
 *    background jobs never lose writes (read-modify-write is atomic per update).
 *  - Long/parallel work runs on [managerScope], an INTERNAL scope derived from the caller's context
 *    plus a [SupervisorJob]: one worker's failure must not cancel its siblings or the manager.
 *    [close] cancels it, tearing down every background job.
 *  - Backend I/O runs on [Dispatchers.IO]; workflow fan-out on [Dispatchers.Default]. We never block
 *    the UI scope — methods that "start" something LAUNCH a job on [managerScope] and return, so the
 *    UI stays responsive while a multi-minute build / `claude -p` run streams progress via the flows.
 *
 * ISOLATION MODEL
 *  Every worker is its OWN VM with its OWN differencing disk and guest filesystem, on its OWN git
 *  branch (fleet/worker-N). Workers share NO host state, so the parallel jobs below need no locking
 *  between each other — each touches only its own runtime slot and its own VM. The HOST is untouched.
 *
 * SECURITY
 *  Guest credentials are held in memory only ([guestCredentials], @Volatile) and never logged or
 *  persisted. No Claude/GitHub tokens are ever read, stored, or injected here; GH_TOKEN comes from the
 *  environment at runtime, and the human signs into Claude by hand inside each VM.
 */
class FleetManager(
    override val config: FleetConfig,
    private val backend: VmBackend,
    private val runner: WorkflowRunner,
    private val workflows: FleetWorkflows,
    scope: CoroutineScope,
) : FleetController {

    // Internal supervisor scope: inherits the caller's dispatcher but isolates child failures and is
    // cancelled wholesale by close(). Concrete dispatchers are chosen per-launch (IO vs Default).
    private val managerScope = CoroutineScope(scope.coroutineContext + SupervisorJob())

    // --- Reactive state ---------------------------------------------------------------------------

    private val _fleet = MutableStateFlow(
        config.workerIds().map { id -> WorkerRuntime(id = id, vmName = config.vmName(id), branch = config.branchFor(id)) },
    )
    override val fleet: StateFlow<List<WorkerRuntime>> = _fleet.asStateFlow()

    private val _goldenImage = MutableStateFlow(GoldenImageState())
    override val goldenImage: StateFlow<GoldenImageState> = _goldenImage.asStateFlow()

    private val _fleetLog = MutableStateFlow<List<LogLine>>(emptyList())
    override val fleetLog: StateFlow<List<LogLine>> = _fleetLog.asStateFlow()

    /** Per-worker bounded log rings. Thread-safe map; created lazily so scaling up just works. */
    private val workerLogs = ConcurrentHashMap<WorkerId, MutableStateFlow<List<LogLine>>>()

    /**
     * Full [TaskAssignment]s per worker (keeps commitAndPush, which the UI-facing
     * [WorkerRuntime.assignedTask] string cannot). Set by [assignTask], consumed by [runTask].
     */
    private val assignments = ConcurrentHashMap<WorkerId, TaskAssignment>()

    // SECURITY: in-memory only; never persisted, never logged. @Volatile for safe cross-thread reads.
    @Volatile
    private var guestCredentials: GuestCredentials? = null

    init {
        // Pre-create the per-worker log flows so the UI has stable references from the first frame.
        config.workerIds().forEach { workerLogFlow(it) }
    }

    // --- Log sinks (route a line to the right flow(s)) -------------------------------------------

    private val fleetSink = LogSink { line -> appendBounded(_fleetLog, line, FLEET_LOG_CAP) }

    /** A line from a worker's workflow goes to that worker's ring AND the aggregated fleet log. */
    private fun workerSink(id: WorkerId): LogSink = LogSink { line ->
        appendBounded(workerLogFlow(id), line, WORKER_LOG_CAP)
        appendBounded(_fleetLog, line, FLEET_LOG_CAP)
    }

    private fun appendBounded(flow: MutableStateFlow<List<LogLine>>, line: LogLine, cap: Int) {
        flow.update { (it + line).takeLast(cap) }
    }

    private fun workerLogFlow(id: WorkerId): MutableStateFlow<List<LogLine>> =
        workerLogs.computeIfAbsent(id) { MutableStateFlow(emptyList()) }

    override fun workerLog(id: WorkerId): StateFlow<List<LogLine>> = workerLogFlow(id).asStateFlow()

    // --- Preflight --------------------------------------------------------------------------------

    override suspend fun preflight(): PreflightReport {
        // Combine the backend's own availability probe with the host resource / ToS checks.
        val availability = backend.checkAvailable()
        return HostPreflight().run(config, availability)
    }

    // --- Golden image -----------------------------------------------------------------------------

    override suspend fun buildGoldenImage() {
        val spec = GoldenImageSpec(
            isoPath = config.windowsIsoPath,
            outputVhdx = config.goldenVhdxPath,
            resources = config.perWorker,
            switchName = config.switchName,
        )
        // LAUNCH on the manager scope so the call returns immediately; progress is observed via the
        // goldenImage flow. Building Windows from ISO is long and partly MANUAL (install/activation) —
        // the workflow's isSatisfied probes surface a manual-handoff state instead of looping forever.
        managerScope.launch(Dispatchers.Default) {
            _goldenImage.update { it.copy(status = GoldenImageStatus.BUILDING, message = "Building golden image…") }
            fleetSink.info(GOLDEN_SOURCE, "starting golden image build")
            try {
                runner.run(workflows.goldenImageWorkflow(spec, guestCredentials), fleetSink).collect { ev ->
                    _goldenImage.update { it.copy(progress = ev.progress) }
                    when (ev) {
                        is WorkflowEvent.Completed ->
                            _goldenImage.update {
                                it.copy(status = GoldenImageStatus.READY, vhdxPath = config.goldenVhdxPath, message = null)
                            }
                        is WorkflowEvent.Failed ->
                            _goldenImage.update { it.copy(status = GoldenImageStatus.ERROR, message = ev.cause) }
                        else -> {}
                    }
                }
            } catch (c: CancellationException) {
                throw c // never swallow cancellation (close() / scope teardown)
            } catch (t: Throwable) {
                _goldenImage.update { it.copy(status = GoldenImageStatus.ERROR, message = t.message) }
                fleetSink.error(GOLDEN_SOURCE, "golden image build failed: ${t.message}")
            }
        }
    }

    // --- Fleet provisioning -----------------------------------------------------------------------

    override suspend fun createFleet() {
        val creds = guestCredentials ?: run {
            fleetSink.warn(FLEET_SOURCE, "set guest credentials before creating the fleet")
            return
        }
        // PARALLEL FAN-OUT: launch every worker's create-workflow at once. Workers are isolated VMs
        // (own diff disk, own guest FS) sharing no host state, so there is nothing to synchronize —
        // each coroutine mutates only its own runtime slot. We launch-and-return; per-worker progress
        // is visible through the fleet flow.
        _fleet.value.forEach { w -> launchWorkerCreate(w.id, creds) }
    }

    private fun launchWorkerCreate(id: WorkerId, creds: GuestCredentials) {
        managerScope.launch(Dispatchers.Default) {
            updateWorker(id) { it.copy(error = null) }
            try {
                runner.run(workflows.createWorkerWorkflow(id, creds), workerSink(id))
                    .collect { ev -> applyWorkerEvent(id, ev, provisioning = true) }
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                workerSink(id).error(id.toString(), "create failed: ${t.message}")
                updateWorker(id) { it.copy(status = VmStatus.ERROR, error = t.message) }
            }
        }
    }

    override suspend fun scale(newSize: Int) {
        // The product exists to run a *fleet*; reject anything outside the supported band.
        require(newSize in FleetConfig.MIN_FLEET_SIZE..FleetConfig.MAX_FLEET_SIZE) {
            "fleet size must be in ${FleetConfig.MIN_FLEET_SIZE}..${FleetConfig.MAX_FLEET_SIZE}, was $newSize"
        }
        val current = _fleet.value
        when {
            newSize > current.size -> {
                // GROW: append contiguous slots, then create their diff VMs in parallel.
                val newIds = (current.size + 1..newSize).map { WorkerId(it) }
                _fleet.update { list ->
                    list + newIds.map { id -> WorkerRuntime(id = id, vmName = config.vmName(id), branch = config.branchFor(id)) }
                }
                newIds.forEach { workerLogFlow(it) }
                val creds = guestCredentials
                if (creds == null) {
                    fleetSink.warn(FLEET_SOURCE, "added ${newIds.size} slot(s); set guest credentials, then create them")
                    return
                }
                newIds.forEach { launchWorkerCreate(it, creds) }
            }
            newSize < current.size -> {
                // SHRINK from the TOP: destroy the highest-index workers. Diff disk only — the golden
                // parent is shared and MUST stay. Run in parallel and await so the list reflects reality.
                val victims = current.filter { it.id.index > newSize }
                coroutineScope {
                    victims.map { w ->
                        async(Dispatchers.IO) {
                            runCatching { backend.destroyWorker(workerSpec(w.id), workerSink(w.id), deleteDisks = true) }
                                .onFailure { e ->
                                    if (e is CancellationException) throw e
                                    fleetSink.error(FLEET_SOURCE, "failed to destroy ${w.vmName}: ${e.message}")
                                }
                        }
                    }.awaitAll()
                }
                _fleet.update { list -> list.filter { it.id.index <= newSize } }
                victims.forEach { assignments.remove(it.id); workerLogs.remove(it.id) }
            }
            else -> { /* no change */ }
        }
    }

    // --- Bulk lifecycle (parallel over the fleet) ------------------------------------------------

    override suspend fun startAll() = forEachWorkerParallel { startOne(it) }
    override suspend fun stopAll() = forEachWorkerParallel { stopOne(it) }
    override suspend fun destroyAll() = forEachWorkerParallel { destroyOne(it) }

    /** Run [op] on every worker concurrently (Dispatchers.IO), isolating per-worker failures. */
    private suspend fun forEachWorkerParallel(op: suspend (WorkerId) -> Unit) {
        coroutineScope {
            _fleet.value.map { w ->
                async(Dispatchers.IO) {
                    runCatching { op(w.id) }.onFailure { e ->
                        if (e is CancellationException) throw e
                        logWorkerError(w.id, e)
                    }
                }
            }.awaitAll()
        }
    }

    // --- Per-worker lifecycle ---------------------------------------------------------------------

    override suspend fun startWorker(id: WorkerId) = guardWorker(id) { startOne(id) }
    override suspend fun stopWorker(id: WorkerId) = guardWorker(id) { stopOne(id) }
    override suspend fun restartWorker(id: WorkerId) = guardWorker(id) { restartOne(id) }
    override suspend fun destroyWorker(id: WorkerId) = guardWorker(id) { destroyOne(id) }

    private suspend fun startOne(id: WorkerId) {
        val spec = workerSpec(id)
        setStatus(id, VmStatus.BOOTING)
        backend.startWorker(spec, workerSink(id))
        probeAndSet(id)
    }

    private suspend fun stopOne(id: WorkerId) {
        val spec = workerSpec(id)
        setStatus(id, VmStatus.STOPPING)
        backend.stopWorker(spec, workerSink(id)) // graceful by default
        setStatus(id, VmStatus.OFF)
    }

    private suspend fun restartOne(id: WorkerId) {
        val spec = workerSpec(id)
        setStatus(id, VmStatus.STOPPING)
        backend.stopWorker(spec, workerSink(id))
        setStatus(id, VmStatus.BOOTING)
        backend.startWorker(spec, workerSink(id))
        probeAndSet(id)
    }

    private suspend fun destroyOne(id: WorkerId) {
        // deleteDisks=true removes only this worker's DIFFERENCING child; the golden parent is untouched.
        backend.destroyWorker(workerSpec(id), workerSink(id), deleteDisks = true)
        updateWorker(id) {
            it.copy(
                status = VmStatus.ABSENT,
                workflow = null,
                taskRunning = false,
                lastCommit = null,
                claudeReady = false,
                error = null,
            )
        }
    }

    /** Surface per-worker failures to the UI (status/error) and rethrow so the caller can show it. */
    private suspend fun guardWorker(id: WorkerId, op: suspend () -> Unit) {
        try {
            op()
        } catch (c: CancellationException) {
            throw c
        } catch (t: Throwable) {
            logWorkerError(id, t)
            updateWorker(id) { it.copy(error = t.message) }
            throw t
        }
    }

    // --- Checkpoints (delegate to backend) -------------------------------------------------------

    override suspend fun checkpoint(id: WorkerId, name: String) {
        backend.createCheckpoint(workerSpec(id), name, workerSink(id))
    }

    override suspend fun restoreCheckpoint(id: WorkerId, name: String) {
        backend.restoreCheckpoint(workerSpec(id), name, workerSink(id))
        // Restoring may change power state (e.g. back to a running snapshot) — re-probe.
        probeAndSet(id)
    }

    override suspend fun listCheckpoints(id: WorkerId): List<Checkpoint> =
        backend.listCheckpoints(workerSpec(id))

    // --- Tasks ------------------------------------------------------------------------------------

    override fun assignTask(assignment: TaskAssignment) {
        val ids = resolveTarget(assignment.target)
        ids.forEach { id ->
            // Store the FULL assignment (keeps commitAndPush) for runTask, and mirror the prompt into
            // the runtime so the dashboard shows what each worker will do. Does NOT start the task.
            assignments[id] = TaskAssignment(TaskTarget.Single(id), assignment.prompt, assignment.commitAndPush)
            updateWorker(id) { it.copy(assignedTask = assignment.prompt) }
        }
        fleetSink.info(FLEET_SOURCE, "assigned task to ${ids.size} worker(s)")
    }

    override suspend fun runTask(target: TaskTarget) {
        val creds = guestCredentials ?: run {
            fleetSink.warn(FLEET_SOURCE, "set guest credentials before running tasks")
            return
        }
        val ids = resolveTarget(target)
        // PARALLEL: each worker runs `claude -p` on ITS OWN branch in an isolated VM, so results never
        // collide. We launch-and-return — per-worker taskRunning drives the UI, so a long headless run
        // doesn't block the caller. NUANCE: `claude -p` consumes interactive subscription limits until
        // 2026-06-15, then a separate Agent SDK credit (surfaced in preflight).
        ids.forEach { id -> launchTask(id, creds) }
    }

    private fun launchTask(id: WorkerId, creds: GuestCredentials) {
        managerScope.launch(Dispatchers.Default) {
            val assignment = assignments[id]
            if (assignment == null) {
                workerSink(id).warn(id.toString(), "no task assigned; skipping run")
                return@launch
            }
            updateWorker(id) { it.copy(taskRunning = true, error = null) }
            var failedCause: String? = null
            try {
                runner.run(workflows.runTaskWorkflow(id, assignment, creds), workerSink(id)).collect { ev ->
                    updateWorker(id) { it.copy(workflow = ev.progress) }
                    when (ev) {
                        is WorkflowEvent.StepStarted -> statusForStep(ev.stepId, started = true)?.let { setStatus(id, it) }
                        is WorkflowEvent.StepCompleted -> statusForStep(ev.stepId, started = false)?.let { setStatus(id, it) }
                        is WorkflowEvent.Failed -> failedCause = ev.cause
                        else -> {}
                    }
                }
                if (failedCause == null) {
                    // Best-effort: read the resulting commit so the Results screen reflects the new work.
                    fetchLastCommit(id, creds, assignment.commitAndPush)?.let { commit ->
                        updateWorker(id) { it.copy(lastCommit = commit) }
                    }
                } else {
                    updateWorker(id) { it.copy(error = failedCause) }
                }
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                workerSink(id).error(id.toString(), "task run failed: ${t.message}")
                updateWorker(id) { it.copy(error = t.message) }
            } finally {
                updateWorker(id) { it.copy(taskRunning = false) }
            }
        }
    }

    /**
     * Read the worker's last commit via guest exec (PowerShell Direct), so the dashboard reflects the
     * work the `report` step just produced. Best-effort: any failure returns null and leaves lastCommit
     * untouched.
     *
     * ASSUMPTION: the project is checked out at [GUEST_PROJECT_DIR] inside the guest. That path is
     * owned by the `load-project` step in [FleetWorkflows]; if that step uses a different location,
     * adjust [GUEST_PROJECT_DIR] (or have the report step expose the commit through another channel).
     */
    private suspend fun fetchLastCommit(id: WorkerId, creds: GuestCredentials, pushed: Boolean): CommitInfo? = try {
        // Field-separated, single-line output so parsing is locale-independent and quote-safe.
        val command = "git -C \"$GUEST_PROJECT_DIR\" log -1 --pretty=format:\"%h$COMMIT_SEP%s$COMMIT_SEP%an$COMMIT_SEP%ct\""
        val result = backend.execInGuest(
            spec = workerSpec(id),
            command = GuestCommand(command = command, shell = GuestShell.POWERSHELL, workingDir = GUEST_PROJECT_DIR, timeoutSeconds = 30),
            credentials = creds,
            log = workerSink(id),
        )
        if (!result.ok) return null
        val parts = result.stdout.trim().split(COMMIT_SEP)
        if (parts.size < 4) return null
        CommitInfo(
            shortHash = parts[0].trim(),
            message = parts[1].trim(),
            author = parts[2].trim(),
            timestampEpochSec = parts[3].trim().toLongOrNull() ?: 0L,
            branch = config.branchFor(id),
            pushed = pushed,
        )
    } catch (c: CancellationException) {
        throw c
    } catch (_: Exception) {
        null
    }

    // --- Connectivity / manual handoff -----------------------------------------------------------

    override suspend fun openRdp(id: WorkerId) {
        backend.openRdp(workerSpec(id), workerSink(id))
    }

    override fun setClaudeReady(id: WorkerId, ready: Boolean) {
        // Human-confirmed checklist: signed into Claude Desktop + computer-use toggle on. We do NOT
        // automate that login (ToS) — this just records what the person confirmed.
        updateWorker(id) { it.copy(claudeReady = ready) }
    }

    override fun setGuestCredentials(credentials: GuestCredentials) {
        // SECURITY: memory only. Never persisted, never logged (note: we log presence, not the value).
        guestCredentials = credentials
        fleetSink.info(FLEET_SOURCE, "guest credentials set (held in memory only; never logged or persisted)")
    }

    override suspend fun refresh() = coroutineScope {
        // Re-probe live power state for every worker in parallel and update the flows. Cheap probe;
        // git/commit refresh is intentionally left to runTask (the guest checkout path is owned by the
        // load-project step) to avoid guessing wrong here.
        _fleet.value.map { w ->
            async(Dispatchers.IO) {
                val ps = runCatching { backend.powerState(workerSpec(w.id)) }.getOrNull()
                if (ps != null) setStatus(w.id, ps.toVmStatus())
            }
        }.awaitAll()
        Unit
    }

    override fun close() {
        // Cancel every background job (workflows, parallel lifecycle ops). Idempotent.
        fleetSink.info(FLEET_SOURCE, "shutting down fleet manager; cancelling background jobs")
        managerScope.cancel()
    }

    // --- Internals --------------------------------------------------------------------------------

    /** Build the backend spec for a worker. Single naming source: VM name, diff/parent disks, switch. */
    private fun workerSpec(id: WorkerId): WorkerSpec = WorkerSpec(
        id = id,
        vmName = config.vmName(id),
        parentVhdx = config.goldenVhdxPath,          // shared golden parent
        diffVhdx = config.diffVhdxPath(id),          // per-worker differencing child
        resources = config.perWorker,
        switchName = config.switchName,
        network = config.network,
    )

    private fun resolveTarget(target: TaskTarget): List<WorkerId> = when (target) {
        is TaskTarget.All -> _fleet.value.map { it.id }
        is TaskTarget.Single -> listOf(target.id)
    }

    /** Apply a workflow event to a worker: always store progress, then infer VM status from the step. */
    private suspend fun applyWorkerEvent(id: WorkerId, ev: WorkflowEvent, provisioning: Boolean) {
        updateWorker(id) { it.copy(workflow = ev.progress) }
        when (ev) {
            is WorkflowEvent.StepStarted -> statusForStep(ev.stepId, started = true)?.let { setStatus(id, it) }
            is WorkflowEvent.StepCompleted -> statusForStep(ev.stepId, started = false)?.let { setStatus(id, it) }
            is WorkflowEvent.Completed -> if (provisioning) probeAndSet(id)
            is WorkflowEvent.Failed -> if (provisioning) updateWorker(id) { it.copy(status = VmStatus.ERROR, error = ev.cause) }
            else -> {}
        }
    }

    /**
     * Map a workflow step id to the VM status it implies, for live dashboard feedback. Uses the
     * CANONICAL step ids of the worker/task workflows. Returns null to leave the status unchanged.
     */
    private fun statusForStep(stepId: String, started: Boolean): VmStatus? = when (stepId) {
        "create-diff-disk", "create-vm" -> if (started) VmStatus.CREATING else null
        "start-vm" -> VmStatus.BOOTING
        "ensure-running" -> if (started) VmStatus.BOOTING else VmStatus.RUNNING
        "wait-guest-ready" -> if (started) VmStatus.BOOTING else VmStatus.RUNNING
        "load-project" -> if (started) VmStatus.PROVISIONING else VmStatus.RUNNING
        else -> null
    }

    /** Authoritative status refresh for one worker from the backend's power state. */
    private suspend fun probeAndSet(id: WorkerId) {
        val ps = runCatching { backend.powerState(workerSpec(id)) }.getOrNull() ?: return
        setStatus(id, ps.toVmStatus())
    }

    private fun setStatus(id: WorkerId, status: VmStatus) = updateWorker(id) { it.copy(status = status) }

    /** Atomic read-modify-write of a single worker's runtime slot (guards concurrent updates). */
    private fun updateWorker(id: WorkerId, transform: (WorkerRuntime) -> WorkerRuntime) {
        _fleet.update { list -> list.map { if (it.id == id) transform(it) else it } }
    }

    private fun logWorkerError(id: WorkerId, t: Throwable) {
        workerSink(id).error(id.toString(), t.message ?: t.toString())
    }

    /** Backend [PowerState] (hypervisor-level) -> UI [VmStatus] (dashboard buckets). */
    private fun PowerState.toVmStatus(): VmStatus = when (this) {
        PowerState.OFF -> VmStatus.OFF
        PowerState.RUNNING -> VmStatus.RUNNING
        PowerState.STARTING -> VmStatus.BOOTING
        PowerState.STOPPING -> VmStatus.STOPPING
        PowerState.PAUSED -> VmStatus.RUNNING  // paused guest is still "live" from the user's view
        PowerState.SAVED -> VmStatus.OFF       // saved-state ~ powered off
        PowerState.UNKNOWN -> VmStatus.UNKNOWN
    }

    private companion object {
        const val FLEET_SOURCE = "fleet"
        const val GOLDEN_SOURCE = "golden"
        const val FLEET_LOG_CAP = 1000   // aggregated ring across the fleet
        const val WORKER_LOG_CAP = 500   // per-worker ring
        const val COMMIT_SEP = ""  // ASCII unit separator — won't appear in commit text

        // Conventional guest checkout path; MUST match FleetWorkflows' load-project step. See fetchLastCommit.
        const val GUEST_PROJECT_DIR = "C:\\claude\\project"
    }
}
