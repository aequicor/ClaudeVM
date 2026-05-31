package dev.claudevm.core.fleet

import dev.claudevm.core.backend.GuestCredentials
import dev.claudevm.core.log.LogLine
import dev.claudevm.core.model.Checkpoint
import dev.claudevm.core.model.FleetConfig
import dev.claudevm.core.model.GoldenImageState
import dev.claudevm.core.model.PreflightReport
import dev.claudevm.core.model.TaskAssignment
import dev.claudevm.core.model.TaskTarget
import dev.claudevm.core.model.WorkerId
import dev.claudevm.core.model.WorkerRuntime
import kotlinx.coroutines.flow.StateFlow

/**
 * The orchestration surface the GUI talks to. The Compose layer depends ONLY on this interface (via
 * [dev.claudevm.app.viewmodel.FleetViewModel]); the concrete [FleetManager] wires it to a
 * [dev.claudevm.core.backend.VmBackend] + [dev.claudevm.core.workflow.WorkflowRunner].
 *
 * State is exposed as [StateFlow]s so Compose recomposes reactively as VMs boot, provision, run
 * tasks and commit — no polling in the UI. Mutating operations are `suspend` and update those flows.
 */
interface FleetController {
    val config: FleetConfig

    /** One snapshot per change. Ordered by worker index. */
    val fleet: StateFlow<List<WorkerRuntime>>
    val goldenImage: StateFlow<GoldenImageState>

    /** Bounded, aggregated recent log across the fleet (for the Logs screen's "all" view). */
    val fleetLog: StateFlow<List<LogLine>>

    // --- Preflight ---
    suspend fun preflight(): PreflightReport

    // --- Golden image + fleet provisioning (each runs an idempotent workflow) ---
    suspend fun buildGoldenImage()
    suspend fun createFleet()

    /** Resize the fleet. Implementations MUST reject newSize < [FleetConfig.MIN_FLEET_SIZE]. */
    suspend fun scale(newSize: Int)

    // --- Bulk lifecycle ---
    suspend fun startAll()
    suspend fun stopAll()
    suspend fun destroyAll()

    // --- Per-worker lifecycle ---
    suspend fun startWorker(id: WorkerId)
    suspend fun stopWorker(id: WorkerId)
    suspend fun restartWorker(id: WorkerId)
    suspend fun destroyWorker(id: WorkerId)

    // --- Checkpoints ---
    suspend fun checkpoint(id: WorkerId, name: String)
    suspend fun restoreCheckpoint(id: WorkerId, name: String)
    suspend fun listCheckpoints(id: WorkerId): List<Checkpoint>

    // --- Tasks (headless `claude -p`, broadcast or individual) ---
    fun assignTask(assignment: TaskAssignment)
    suspend fun runTask(target: TaskTarget)

    // --- Manual handoff helpers ---
    suspend fun openRdp(id: WorkerId)
    /** Records the human-confirmed "signed into Claude + computer-use enabled" checklist state. */
    fun setClaudeReady(id: WorkerId, ready: Boolean)

    /**
     * Provide the SANDBOX guest admin credentials needed for guest exec. Held in memory only, never
     * persisted (see [GuestCredentials]). Required before provisioning / running tasks.
     */
    fun setGuestCredentials(credentials: GuestCredentials)

    /** Re-probe live VM power/git state and refresh the flows. */
    suspend fun refresh()

    /** Per-worker live log stream (the Logs screen subscribes to the selected worker). */
    fun workerLog(id: WorkerId): StateFlow<List<LogLine>>

    /** Release background resources (coroutine scope, watchers). */
    fun close()
}
