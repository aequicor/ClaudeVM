package dev.claudevm.core.model

import dev.claudevm.core.workflow.WorkflowProgress
import java.nio.file.Path

/**
 * Domain model shared by [dev.claudevm.core] and the Compose UI.
 *
 * Everything here is plain data — no behavior that touches Hyper-V — so both the orchestration layer
 * and the GUI can depend on it freely. Runtime types use [java.nio.file.Path]; the serializable
 * config DTOs (string paths) live next to the config store.
 */

// ---------------------------------------------------------------------------
// Backend & resources
// ---------------------------------------------------------------------------

/** Which hypervisor backend to use. Hyper-V is the v1 target; VirtualBox is the Win-Home fallback. */
enum class BackendKind(val id: String, val display: String) {
    HYPERV("hyperv", "Hyper-V"),
    VIRTUALBOX("virtualbox", "VirtualBox (fallback)"),
}

/**
 * Network posture for a worker VM.
 *
 * IMPORTANT: a VM bounds damage to the HOST, not the outside world. With a token present an agent can
 * still reach the network. [RESTRICTED_OUTBOUND] is where we add egress allow-listing (git/gh + the
 * Anthropic endpoints) for tighter control.
 */
enum class NetworkMode(val display: String, val description: String) {
    NAT("NAT (default)", "Internet via host NAT switch. Workers cannot see each other."),
    INTERNAL("Internal only", "Host<->VM only, no internet. Breaks git push and Claude login."),
    PRIVATE("Private (VM<->VM)", "VMs can see each other but not the host/internet. Rarely wanted."),
    RESTRICTED_OUTBOUND("Restricted outbound", "NAT + host-firewall allow-list for git/gh/Anthropic only."),
}

/** Per-worker hardware allocation. */
data class ResourceSpec(
    val cpuCores: Int,
    val memoryMb: Long,
    val diskGb: Int,
) {
    fun memoryGb(): Double = memoryMb / 1024.0
    companion object {
        /** Sensible floor for a usable Windows desktop + Claude tooling. */
        val DEFAULT = ResourceSpec(cpuCores = 2, memoryMb = 4096, diskGb = 60)
    }
}

// ---------------------------------------------------------------------------
// Worker identity & fleet config
// ---------------------------------------------------------------------------

/** A worker's stable index in the fleet (1-based in the UI). */
data class WorkerId(val index: Int) {
    override fun toString(): String = "worker-$index"
}

/**
 * The full, validated configuration of a fleet. Created from the onboarding screen / config.toml.
 *
 * Note the derived helpers ([vmName], [branchFor], [diffVhdxPath]): keeping naming in one place means
 * the backend, FleetManager and UI never disagree about what a worker's VM or branch is called.
 */
data class FleetConfig(
    val backend: BackendKind,
    /** Windows install media — only needed to BUILD the golden image, not to run workers. */
    val windowsIsoPath: Path?,
    /** The golden (parent) VHDX. Workers attach differencing children of this. */
    val goldenVhdxPath: Path,
    val projectRepoUrl: String,
    val baseBranch: String = "main",
    val branchPrefix: String = "fleet/worker-",
    val fleetSize: Int,
    val perWorker: ResourceSpec = ResourceSpec.DEFAULT,
    val network: NetworkMode = NetworkMode.NAT,
    /** Run-state, logs, differencing disks live here. Git-ignored. */
    val workDir: Path,
    val vmNamePrefix: String = "claude-fleet-w",
    val switchName: String = "ClaudeVM-NAT",
) {
    fun vmName(id: WorkerId): String = "$vmNamePrefix${id.index}"
    fun branchFor(id: WorkerId): String = "$branchPrefix${id.index}"

    /** Differencing child VHDX path for a worker (parent = [goldenVhdxPath]). */
    fun diffVhdxPath(id: WorkerId): Path =
        workDir.resolve("workers").resolve("worker-${id.index}").resolve("disk.vhdx")

    fun workerDir(id: WorkerId): Path = workDir.resolve("workers").resolve("worker-${id.index}")

    fun workerIds(): List<WorkerId> = (1..fleetSize).map { WorkerId(it) }

    companion object {
        /** Hard minimum — the product exists to run a *fleet*. UI must reject anything smaller. */
        const val MIN_FLEET_SIZE = 3
        const val MAX_FLEET_SIZE = 16
    }
}

// ---------------------------------------------------------------------------
// Worker runtime state (what the dashboard renders)
// ---------------------------------------------------------------------------

enum class VmStatus {
    /** No VM/disk created yet. */
    ABSENT,
    CREATING,
    OFF,
    BOOTING,
    PROVISIONING,
    RUNNING,
    STOPPING,
    ERROR,
    UNKNOWN,
}

/** Last commit on a worker's branch, for the Results screen. */
data class CommitInfo(
    val shortHash: String,
    val message: String,
    val author: String,
    val timestampEpochSec: Long,
    val branch: String,
    /** GitHub compare/PR URL the user can click to review/merge, if derivable. */
    val compareUrl: String? = null,
    val pushed: Boolean = false,
)

/**
 * Everything the dashboard shows for one worker. Immutable snapshot — FleetManager emits a new list
 * on every change so Compose recomposes cleanly.
 */
data class WorkerRuntime(
    val id: WorkerId,
    val vmName: String,
    val branch: String,
    val status: VmStatus = VmStatus.ABSENT,
    val assignedTask: String? = null,
    val taskRunning: Boolean = false,
    val lastCommit: CommitInfo? = null,
    /** Stage tracker for the worker's current workflow (create/provision/run-task). */
    val workflow: WorkflowProgress? = null,
    val rdpAddress: String? = null,
    /** Human-confirmed: signed into Claude Desktop + computer-use toggle on (manual handoff). */
    val claudeReady: Boolean = false,
    val error: String? = null,
)

// ---------------------------------------------------------------------------
// Golden image
// ---------------------------------------------------------------------------

enum class GoldenImageStatus { ABSENT, BUILDING, READY, ERROR }

data class GoldenImageState(
    val status: GoldenImageStatus = GoldenImageStatus.ABSENT,
    val progress: WorkflowProgress? = null,
    val vhdxPath: Path? = null,
    val message: String? = null,
)

/** Inputs for building the golden parent disk. */
data class GoldenImageSpec(
    val isoPath: Path?,
    val outputVhdx: Path,
    val resources: ResourceSpec,
    val switchName: String,
)

// ---------------------------------------------------------------------------
// Backend operation specs & results
// ---------------------------------------------------------------------------

/** Inputs for creating a single worker VM from the golden parent. */
data class WorkerSpec(
    val id: WorkerId,
    val vmName: String,
    val parentVhdx: Path,
    val diffVhdx: Path,
    val resources: ResourceSpec,
    val switchName: String,
    val network: NetworkMode,
)

enum class GuestShell { POWERSHELL, CMD }

/**
 * A command to run *inside* a guest VM. On Hyper-V this is delivered via PowerShell Direct
 * (`Invoke-Command -VMName ...`), which needs no guest network — important when workers are isolated.
 */
data class GuestCommand(
    val command: String,
    val shell: GuestShell = GuestShell.POWERSHELL,
    val workingDir: String? = null,
    val env: Map<String, String> = emptyMap(),
    val timeoutSeconds: Long? = null,
)

data class GuestResult(val exitCode: Int, val stdout: String, val stderr: String) {
    val ok: Boolean get() = exitCode == 0
}

data class Checkpoint(
    val name: String,
    val createdEpochSec: Long?,
    val parentName: String?,
)

enum class PowerState { OFF, RUNNING, PAUSED, SAVED, STARTING, STOPPING, UNKNOWN }

/** Result of probing whether a backend can actually be used on this host. */
data class BackendAvailability(
    val backend: BackendKind,
    val available: Boolean,
    val version: String? = null,
    /** Human-readable blockers (e.g. "Hyper-V feature not enabled", "VT-x disabled in BIOS"). */
    val issues: List<String> = emptyList(),
)

// ---------------------------------------------------------------------------
// Preflight / doctor
// ---------------------------------------------------------------------------

enum class CheckStatus { PASS, WARN, FAIL, INFO }

data class PreflightCheck(
    val id: String,
    val title: String,
    val status: CheckStatus,
    val detail: String,
    val remediation: String? = null,
)

data class PreflightReport(val checks: List<PreflightCheck>) {
    val hasFailures: Boolean get() = checks.any { it.status == CheckStatus.FAIL }
    val hasWarnings: Boolean get() = checks.any { it.status == CheckStatus.WARN }
}

// ---------------------------------------------------------------------------
// Tasks (broadcast or individual `claude -p` runs)
// ---------------------------------------------------------------------------

/** Which workers a task targets. */
sealed interface TaskTarget {
    /** Every worker in the fleet (broadcast). */
    data object All : TaskTarget

    data class Single(val id: WorkerId) : TaskTarget
}

data class TaskAssignment(
    val target: TaskTarget,
    val prompt: String,
    /** If true, the worker commits & pushes its branch after `claude -p` succeeds. */
    val commitAndPush: Boolean = true,
)
