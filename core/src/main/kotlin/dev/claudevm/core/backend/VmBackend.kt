package dev.claudevm.core.backend

import dev.claudevm.core.log.LogSink
import dev.claudevm.core.model.BackendAvailability
import dev.claudevm.core.model.BackendKind
import dev.claudevm.core.model.Checkpoint
import dev.claudevm.core.model.GoldenImageSpec
import dev.claudevm.core.model.GuestCommand
import dev.claudevm.core.model.GuestResult
import dev.claudevm.core.model.PowerState
import dev.claudevm.core.model.WorkerSpec

/**
 * Local admin credentials for a guest VM, used for guest exec (PowerShell Direct on Hyper-V).
 *
 * SECURITY: this is the SANDBOX's own throwaway local-admin account (created by the golden image's
 * unattend file) — NOT a Claude/GitHub credential. It is held only in memory, never logged, never
 * persisted to config or git. The user's Claude/GitHub logins are done by a human inside the VM.
 */
data class GuestCredentials(val username: String, val password: String) {
    // Avoid leaking the password through accidental logging/toString.
    override fun toString(): String = "GuestCredentials(username=$username, password=***)"

    companion object {
        const val DEFAULT_USERNAME = "claude"
    }
}

/**
 * Abstraction over a hypervisor. v1 ships [BackendKind.HYPERV]; [BackendKind.VIRTUALBOX] is a
 * documented fallback for Windows Home. A macOS backend is intentionally out of scope but the
 * interface deliberately avoids Windows-only types so one can be added later.
 *
 * All long-running operations take a [LogSink] so the GUI can stream their output live. Methods are
 * `suspend` and expected to be safe to call from coroutines on [kotlinx.coroutines.Dispatchers.IO].
 *
 * Implementations MUST be idempotent where the workflow engine relies on it (see `isSatisfied`
 * probes): e.g. [createWorker] on an existing VM should be a no-op or repair, not a hard failure.
 */
interface VmBackend {
    val kind: BackendKind

    /** Probe whether this backend is usable on the host (feature enabled, VT-x on, CLI present). */
    suspend fun checkAvailable(): BackendAvailability

    // --- Golden image (the shared parent disk) ---

    suspend fun goldenImageExists(spec: GoldenImageSpec): Boolean

    /**
     * Build the golden parent VHDX: create VM from ISO, (the provisioning of git/gh/Claude tooling is
     * driven separately via guest exec / [GuestCommand]), then leave a clean parent disk that workers
     * attach as differencing children. Heavy + partly manual (Windows install) — see workflow steps.
     */
    suspend fun createGoldenImage(spec: GoldenImageSpec, log: LogSink)

    // --- Worker lifecycle (differencing disk + VM) ---

    suspend fun workerExists(spec: WorkerSpec): Boolean

    /**
     * Create a worker: a differencing VHDX whose parent is the golden disk, plus a VM bound to it.
     * Differencing disks make this fast and space-cheap — only the worker's *changes* are stored, so
     * a fleet of N workers does not cost N full Windows installs on disk (it still costs N× RAM/CPU).
     */
    suspend fun createWorker(spec: WorkerSpec, log: LogSink)

    suspend fun startWorker(spec: WorkerSpec, log: LogSink)
    suspend fun stopWorker(spec: WorkerSpec, log: LogSink, force: Boolean = false)

    /** Destroy the VM and (optionally) delete its differencing disk. The golden parent is untouched. */
    suspend fun destroyWorker(spec: WorkerSpec, log: LogSink, deleteDisks: Boolean = true)

    suspend fun powerState(spec: WorkerSpec): PowerState

    // --- Checkpoints (instant rollback) ---

    suspend fun createCheckpoint(spec: WorkerSpec, name: String, log: LogSink)
    suspend fun restoreCheckpoint(spec: WorkerSpec, name: String, log: LogSink)
    suspend fun listCheckpoints(spec: WorkerSpec): List<Checkpoint>

    // --- Guest exec ---

    /**
     * Run a command INSIDE the guest. On Hyper-V this uses PowerShell Direct
     * (`Invoke-Command -VMName ... -Credential ...`), which works over the VM bus with NO guest
     * networking — essential for provisioning and for headless `claude -p` runs on isolated workers.
     */
    suspend fun execInGuest(
        spec: WorkerSpec,
        command: GuestCommand,
        credentials: GuestCredentials,
        log: LogSink,
    ): GuestResult

    // --- Connectivity ---

    /** Address (IP or VM name) a human can RDP to, if known. */
    suspend fun rdpAddress(spec: WorkerSpec): String?

    /** Launch the host's RDP client against the worker (manual computer-use handoff). */
    suspend fun openRdp(spec: WorkerSpec, log: LogSink)
}
