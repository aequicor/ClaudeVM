package dev.claudevm.core.backend.virtualbox

import dev.claudevm.core.backend.GuestCredentials
import dev.claudevm.core.backend.VmBackend
import dev.claudevm.core.log.LogLevel
import dev.claudevm.core.log.LogSink
import dev.claudevm.core.log.NoopLogSink
import dev.claudevm.core.log.info
import dev.claudevm.core.log.log
import dev.claudevm.core.log.warn
import dev.claudevm.core.model.BackendAvailability
import dev.claudevm.core.model.BackendKind
import dev.claudevm.core.model.Checkpoint
import dev.claudevm.core.model.FleetConfig
import dev.claudevm.core.model.GoldenImageSpec
import dev.claudevm.core.model.GuestCommand
import dev.claudevm.core.model.GuestResult
import dev.claudevm.core.model.GuestShell
import dev.claudevm.core.model.PowerState
import dev.claudevm.core.model.WorkerSpec
import dev.claudevm.core.process.ProcessResult
import dev.claudevm.core.process.ProcessRunner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.nio.file.Files
import kotlin.time.Duration.Companion.seconds

/**
 * VirtualBox fallback [VmBackend] for Windows Home, where Hyper-V is unavailable. Driven through the
 * VBoxManage CLI. Concepts map cleanly onto Hyper-V:
 *  - Hyper-V differencing VHDX  ->  VBox "diff" medium (createmedium --diffparent), i.e. a linked clone.
 *  - Hyper-V checkpoints        ->  VBox snapshots (snapshot take/restore/list).
 *  - Hyper-V PowerShell Direct  ->  VBox guestcontrol (REQUIRES Guest Additions installed in the golden image).
 *
 * Coexistence warning (surfaced in [checkAvailable]): on Windows, VirtualBox and Hyper-V fight over
 * the VT-x hypervisor — only one can own it at a time. If Hyper-V is enabled, VirtualBox VMs run slow
 * or refuse to start.
 *
 * Like the Hyper-V backend, every method degrades gracefully when VBoxManage is absent (returns
 * unavailable/empty rather than throwing) so the tool can at least start on any host.
 */
class VirtualBoxBackend(private val config: FleetConfig) : VmBackend {

    override val kind: BackendKind = BackendKind.VIRTUALBOX

    private val runner = ProcessRunner()

    private fun goldenVmName(): String = "${config.vmNamePrefix}golden"

    // ---------------------------------------------------------------------
    // Availability
    // ---------------------------------------------------------------------

    override suspend fun checkAvailable(): BackendAvailability {
        val result = try {
            vbox(listOf("--version"))
        } catch (t: Throwable) {
            return BackendAvailability(
                backend = kind,
                available = false,
                issues = listOf("VBoxManage not found on PATH (${t.message}). Install VirtualBox to use this fallback."),
            )
        }
        val issues = mutableListOf(
            "On Windows, VirtualBox and Hyper-V cannot both own VT-x. If Hyper-V is enabled, disable it " +
                "(or use the Hyper-V backend instead) — otherwise VirtualBox VMs run slowly or fail to start.",
        )
        if (!result.ok) issues += "VBoxManage returned a non-zero exit for --version."
        return BackendAvailability(
            backend = kind,
            available = result.ok,
            version = result.stdout.trim().takeIf { it.isNotEmpty() },
            issues = issues,
        )
    }

    // ---------------------------------------------------------------------
    // Golden image
    // ---------------------------------------------------------------------

    override suspend fun goldenImageExists(spec: GoldenImageSpec): Boolean =
        Files.exists(spec.outputVhdx)

    override suspend fun createGoldenImage(spec: GoldenImageSpec, log: LogSink) {
        val vmName = goldenVmName()
        if (vmExists(vmName)) {
            log.info("vbox", "Golden VM '$vmName' already exists; skipping create.")
            return
        }
        spec.outputVhdx.parent?.let { Files.createDirectories(it) }
        // Register a Windows-typed VM, size it, create the base medium and attach it + the install ISO.
        vboxOrThrow(listOf("createvm", "--name", vmName, "--ostype", "Windows10_64", "--register"), log)
        vboxOrThrow(listOf("modifyvm", vmName, "--memory", spec.resources.memoryMb.toString(), "--cpus", spec.resources.cpuCores.toString()), log)
        vboxOrThrow(listOf("createmedium", "disk", "--filename", spec.outputVhdx.toString(), "--size", (spec.resources.diskGb * 1024).toString(), "--format", "VHD"), log)
        vboxOrThrow(listOf("storagectl", vmName, "--name", "SATA", "--add", "sata", "--controller", "IntelAhci"), log)
        vboxOrThrow(listOf("storageattach", vmName, "--storagectl", "SATA", "--port", "0", "--device", "0", "--type", "hdd", "--medium", spec.outputVhdx.toString()), log)
        if (spec.isoPath != null) {
            vboxOrThrow(listOf("storagectl", vmName, "--name", "IDE", "--add", "ide"), log)
            vboxOrThrow(listOf("storageattach", vmName, "--storagectl", "IDE", "--port", "0", "--device", "0", "--type", "dvddrive", "--medium", spec.isoPath.toString()), log)
        }
        log.info("vbox", "Created golden VM shell '$vmName'. Windows install + Guest Additions are manual steps.")
    }

    // ---------------------------------------------------------------------
    // Worker lifecycle (linked-clone diff medium + VM)
    // ---------------------------------------------------------------------

    override suspend fun workerExists(spec: WorkerSpec): Boolean =
        vmExists(spec.vmName) || Files.exists(spec.diffVhdx)

    override suspend fun createWorker(spec: WorkerSpec, log: LogSink) {
        if (vmExists(spec.vmName)) {
            log.info(spec.vmName, "VM already exists; skipping create.")
            return
        }
        spec.diffVhdx.parent?.let { Files.createDirectories(it) }
        // The VirtualBox analogue of a Hyper-V differencing child: a diff medium whose parent is the
        // golden disk. Only this worker's deltas are stored — cheap, fast clones for the fleet.
        vboxOrThrow(listOf("createmedium", "disk", "--filename", spec.diffVhdx.toString(), "--diffparent", spec.parentVhdx.toString()), log)
        vboxOrThrow(listOf("createvm", "--name", spec.vmName, "--ostype", "Windows10_64", "--register"), log)
        vboxOrThrow(listOf("modifyvm", spec.vmName, "--memory", spec.resources.memoryMb.toString(), "--cpus", spec.resources.cpuCores.toString()), log)
        vboxOrThrow(listOf("storagectl", spec.vmName, "--name", "SATA", "--add", "sata", "--controller", "IntelAhci"), log)
        vboxOrThrow(listOf("storageattach", spec.vmName, "--storagectl", "SATA", "--port", "0", "--device", "0", "--type", "hdd", "--medium", spec.diffVhdx.toString()), log)
        log.info(spec.vmName, "Created worker VM from golden parent (linked diff medium).")
    }

    override suspend fun startWorker(spec: WorkerSpec, log: LogSink) {
        // headless: no host window — workers are accessed via RDP/VRDE, not the host desktop.
        vboxOrThrow(listOf("startvm", spec.vmName, "--type", "headless"), log)
    }

    override suspend fun stopWorker(spec: WorkerSpec, log: LogSink, force: Boolean) {
        val verb = if (force) "poweroff" else "acpipowerbutton"
        vbox(listOf("controlvm", spec.vmName, verb), log) // tolerate "not running"
    }

    override suspend fun destroyWorker(spec: WorkerSpec, log: LogSink, deleteDisks: Boolean) {
        vbox(listOf("controlvm", spec.vmName, "poweroff"), log) // best-effort
        // --delete removes the VM's OWN media (the diff medium). The golden parent is a separate
        // medium and is left intact.
        val args = if (deleteDisks) listOf("unregistervm", spec.vmName, "--delete")
        else listOf("unregistervm", spec.vmName)
        vbox(args, log)
        log.info(spec.vmName, "Destroyed worker VM${if (deleteDisks) " and its diff medium" else ""}.")
    }

    override suspend fun powerState(spec: WorkerSpec): PowerState {
        val result = try {
            vbox(listOf("showvminfo", spec.vmName, "--machinereadable"))
        } catch (_: Throwable) {
            return PowerState.UNKNOWN
        }
        val state = result.stdout.lineSequence()
            .firstOrNull { it.startsWith("VMState=") }
            ?.substringAfter('=')?.trim('"', ' ')
            .orEmpty()
        return when (state.lowercase()) {
            "running" -> PowerState.RUNNING
            "poweroff", "aborted" -> PowerState.OFF
            "saved" -> PowerState.SAVED
            "paused" -> PowerState.PAUSED
            "starting", "restoring" -> PowerState.STARTING
            "stopping", "saving" -> PowerState.STOPPING
            else -> PowerState.UNKNOWN
        }
    }

    // ---------------------------------------------------------------------
    // Snapshots (== Hyper-V checkpoints)
    // ---------------------------------------------------------------------

    override suspend fun createCheckpoint(spec: WorkerSpec, name: String, log: LogSink) {
        vboxOrThrow(listOf("snapshot", spec.vmName, "take", name), log)
    }

    override suspend fun restoreCheckpoint(spec: WorkerSpec, name: String, log: LogSink) {
        vboxOrThrow(listOf("snapshot", spec.vmName, "restore", name), log)
    }

    override suspend fun listCheckpoints(spec: WorkerSpec): List<Checkpoint> {
        val result = try {
            vbox(listOf("snapshot", spec.vmName, "list", "--machinereadable"))
        } catch (_: Throwable) {
            return emptyList()
        }
        // Lines look like: SnapshotName="base"  /  SnapshotName-1="child" ...
        return result.stdout.lineSequence()
            .filter { it.substringBefore('=').startsWith("SnapshotName") }
            .map { it.substringAfter('=').trim('"', ' ') }
            .filter { it.isNotEmpty() }
            .map { Checkpoint(name = it, createdEpochSec = null, parentName = null) }
            .toList()
    }

    // ---------------------------------------------------------------------
    // Guest exec (guestcontrol — needs Guest Additions)
    // ---------------------------------------------------------------------

    override suspend fun execInGuest(
        spec: WorkerSpec,
        command: GuestCommand,
        credentials: GuestCredentials,
        log: LogSink,
    ): GuestResult {
        val (exe, leading) = when (command.shell) {
            GuestShell.POWERSHELL ->
                "C:\\Windows\\System32\\WindowsPowerShell\\v1.0\\powershell.exe" to listOf("-NoProfile", "-NonInteractive", "-Command")
            GuestShell.CMD -> "C:\\Windows\\System32\\cmd.exe" to listOf("/c")
        }
        val full = buildString {
            if (command.shell == GuestShell.POWERSHELL) {
                command.workingDir?.let { append("Set-Location -LiteralPath '${it.replace("'", "''")}'; ") }
            } else {
                command.workingDir?.let { append("cd /d \"$it\" && ") }
            }
            append(command.command)
        }
        val args = buildList {
            add("guestcontrol"); add(spec.vmName); add("run")
            add("--username"); add(credentials.username)
            add("--password"); add(credentials.password) // see SECURITY note below
            add("--exe"); add(exe)
            add("--"); addAll(leading); add(full)
        }

        // SECURITY: the password is a CLI argument to VBoxManage (a known guestcontrol limitation —
        // briefly visible to `ps` on the user's OWN host). We pass NoopLogSink as the process log so it
        // is NEVER written to our log/UI, then surface only the captured output below.
        val result = try {
            runner.run(
                command = listOf("VBoxManage") + args,
                log = NoopLogSink,
                source = spec.vmName,
                timeout = command.timeoutSeconds?.seconds,
            )
        } catch (t: Throwable) {
            return GuestResult(exitCode = -1, stdout = "", stderr = t.message ?: "guestcontrol failed")
        }
        // Echo OUTPUT (not the command) to the live log.
        result.stdout.lineSequence().forEach { if (it.isNotBlank()) log.log(LogLevel.INFO, spec.vmName, it) }
        result.stderr.lineSequence().forEach { if (it.isNotBlank()) log.log(LogLevel.WARN, spec.vmName, it) }
        return GuestResult(result.exitCode, result.stdout, result.stderr)
    }

    // ---------------------------------------------------------------------
    // Connectivity
    // ---------------------------------------------------------------------

    override suspend fun rdpAddress(spec: WorkerSpec): String? {
        // Reported by Guest Additions; absent until they are installed and the network is up.
        val result = try {
            vbox(listOf("guestproperty", "get", spec.vmName, "/VirtualBox/GuestInfo/Net/0/V4/IP"))
        } catch (_: Throwable) {
            return null
        }
        // Output: "Value: 192.168.x.y" or "No value set!"
        return result.stdout.trim().removePrefix("Value:").trim().takeIf { it.isNotEmpty() && it.first().isDigit() }
    }

    override suspend fun openRdp(spec: WorkerSpec, log: LogSink) {
        val target = rdpAddress(spec) ?: spec.vmName
        log.info(spec.vmName, "Opening RDP to $target")
        withContext(Dispatchers.IO) {
            runCatching { ProcessBuilder("mstsc.exe", "/v:$target").start() }
                .onFailure { log.warn(spec.vmName, "Could not launch mstsc.exe: ${it.message}") }
        }
    }

    // ---------------------------------------------------------------------
    // VBoxManage helpers
    // ---------------------------------------------------------------------

    private suspend fun vbox(args: List<String>, log: LogSink? = null): ProcessResult =
        runner.run(command = listOf("VBoxManage") + args, log = log, source = "vbox")

    private suspend fun vboxOrThrow(args: List<String>, log: LogSink?): ProcessResult {
        val result = vbox(args, log)
        if (!result.ok) {
            throw RuntimeException("VBoxManage ${args.firstOrNull()} failed (exit ${result.exitCode}): ${result.stderr.trim().take(400)}")
        }
        return result
    }

    private suspend fun vmExists(name: String): Boolean = try {
        vbox(listOf("showvminfo", name)).ok
    } catch (_: Throwable) {
        false
    }
}
