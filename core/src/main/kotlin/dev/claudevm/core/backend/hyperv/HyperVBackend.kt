package dev.claudevm.core.backend.hyperv

import dev.claudevm.core.backend.GuestCredentials
import dev.claudevm.core.backend.VmBackend
import dev.claudevm.core.log.LogSink
import dev.claudevm.core.log.debug
import dev.claudevm.core.log.info
import dev.claudevm.core.log.warn
import dev.claudevm.core.model.BackendAvailability
import dev.claudevm.core.model.BackendKind
import dev.claudevm.core.model.Checkpoint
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
import java.nio.charset.StandardCharsets
import java.nio.file.Path
import java.util.Base64
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Hyper-V implementation of [VmBackend], driven entirely through PowerShell cmdlets (New-VM,
 * New-VHD, Checkpoint-VM, Invoke-Command, ...). This is the v1 primary backend.
 *
 * Design notes specific to Hyper-V:
 *  - Workers are differencing VHDX children of one golden parent — fast, space-cheap clones (only the
 *    per-worker delta is stored). A fleet of N is NOT N full Windows installs on disk (it is still
 *    N times the RAM/CPU though — see preflight).
 *  - Guest exec uses PowerShell Direct (Invoke-Command -VMName -Credential), which travels the VMBus
 *    and needs NO guest networking — exactly what we want for isolated workers and for provisioning
 *    before the network is even configured.
 *  - Every method degrades gracefully on a non-Windows host (powershell.exe absent): probes return
 *    false/empty/unavailable rather than throwing, so the macOS dev host can at least construct it.
 *
 * SECURITY: the guest admin password (a throwaway SANDBOX local account, never a Claude/GitHub
 * credential) is handed to the child PowerShell ONLY via an environment variable and reconstructed
 * into a PSCredential inside the script. It never appears on a command line and is never written to
 * the LogSink (we log the script text, which references only $env:CLAUDEVM_GUEST_PW).
 */
class HyperVBackend(private val config: dev.claudevm.core.model.FleetConfig) : VmBackend {

    override val kind: BackendKind = BackendKind.HYPERV

    private val runner = ProcessRunner()

    /** Stable golden VM name (config carries no explicit name, so derive one deterministically). */
    private fun goldenVmName(): String = "${config.vmNamePrefix}golden"

    // ---------------------------------------------------------------------
    // Availability
    // ---------------------------------------------------------------------

    override suspend fun checkAvailable(): BackendAvailability {
        val script = """
            ${'$'}ErrorActionPreference = 'SilentlyContinue'
            ${'$'}info = [ordered]@{}
            ${'$'}info.hyperv_cmd = [bool](Get-Command New-VM -ErrorAction SilentlyContinue)
            ${'$'}info.hyperv_feature = (Get-WindowsOptionalFeature -Online -FeatureName Microsoft-Hyper-V-All -ErrorAction SilentlyContinue).State
            ${'$'}os = Get-CimInstance Win32_OperatingSystem -ErrorAction SilentlyContinue
            ${'$'}info.edition = ${'$'}os.Caption
            ${'$'}info.version = ${'$'}os.Version
            ${'$'}cpu = Get-CimInstance Win32_Processor -ErrorAction SilentlyContinue | Select-Object -First 1
            ${'$'}info.vt = ${'$'}cpu.VirtualizationFirmwareEnabled
            ${'$'}info.slat = ${'$'}cpu.SecondLevelAddressTranslationExtensions
            ${'$'}info.GetEnumerator() | ForEach-Object { "${'$'}(${'$'}_.Key)=${'$'}(${'$'}_.Value)" }
        """.trimIndent()

        val result = try {
            runner.powershell(script, source = "hyperv")
        } catch (t: Throwable) {
            // powershell.exe not found (non-Windows host) or fatal launch failure.
            return BackendAvailability(
                backend = kind,
                available = false,
                issues = listOf("powershell.exe not available — the Hyper-V backend requires a Windows host (${t.message})."),
            )
        }

        val kv = parseKv(result.stdout)
        val issues = mutableListOf<String>()
        val hasCmd = kv.bool("hyperv_cmd")
        val edition = kv["edition"].orEmpty()

        if (!hasCmd) issues += "Hyper-V PowerShell module not found. Enable Hyper-V (requires Windows Pro/Enterprise/Education)."
        if (edition.contains("Home", ignoreCase = true)) {
            issues += "Windows Home does not support Hyper-V — switch to the VirtualBox fallback backend."
        }
        if (kv.containsKey("vt") && !kv.bool("vt")) {
            issues += "Hardware virtualization (VT-x/AMD-V) appears disabled. Enable it in firmware/BIOS."
        }
        if (kv.containsKey("slat") && !kv.bool("slat")) {
            issues += "Second Level Address Translation (SLAT) not detected — required by Hyper-V."
        }

        return BackendAvailability(
            backend = kind,
            available = hasCmd && !edition.contains("Home", ignoreCase = true),
            version = kv["version"],
            issues = issues,
        )
    }

    // ---------------------------------------------------------------------
    // Golden image (parent disk)
    // ---------------------------------------------------------------------

    override suspend fun goldenImageExists(spec: GoldenImageSpec): Boolean =
        testPath(spec.outputVhdx)

    override suspend fun createGoldenImage(spec: GoldenImageSpec, log: LogSink) {
        val vmName = goldenVmName()
        // Idempotent: if the VM already exists we assume the shell is built; skip re-creation.
        if (vmExists(vmName)) {
            log.info("hyperv", "Golden VM '$vmName' already exists; skipping create.")
            return
        }

        val script = buildString {
            appendLine("New-Item -ItemType Directory -Force -Path (Split-Path -Parent ${psq(spec.outputVhdx)}) | Out-Null")
            // Parent disk: dynamic so it only grows as Windows is installed.
            appendLine("New-VHD -Path ${psq(spec.outputVhdx)} -SizeBytes ${spec.resources.diskGb}GB -Dynamic | Out-Null")
            // Generation 2 = UEFI; the modern default for Windows guests.
            appendLine("New-VM -Name ${psq(vmName)} -Generation 2 -MemoryStartupBytes ${spec.resources.memoryMb}MB -VHDPath ${psq(spec.outputVhdx)} | Out-Null")
            appendLine("Set-VMProcessor -VMName ${psq(vmName)} -Count ${spec.resources.cpuCores}")
            appendLine("Connect-VMNetworkAdapter -VMName ${psq(vmName)} -SwitchName ${psq(spec.switchName)} -ErrorAction SilentlyContinue")
            if (spec.isoPath != null) {
                appendLine("Add-VMDvdDrive -VMName ${psq(vmName)} -Path ${psq(spec.isoPath!!)}")
                // Boot from the DVD first so Windows setup runs on first power-on.
                appendLine("${'$'}dvd = Get-VMDvdDrive -VMName ${psq(vmName)}")
                appendLine("Set-VMFirmware -VMName ${psq(vmName)} -FirstBootDevice ${'$'}dvd")
            }
        }
        psOrThrow(script, log, "hyperv")
        log.info("hyperv", "Created golden VM shell '$vmName'. Windows install is a manual/autounattend step.")
    }

    // ---------------------------------------------------------------------
    // Worker lifecycle (differencing disk + VM)
    // ---------------------------------------------------------------------

    override suspend fun workerExists(spec: WorkerSpec): Boolean =
        vmExists(spec.vmName) || testPath(spec.diffVhdx)

    override suspend fun createWorker(spec: WorkerSpec, log: LogSink) {
        if (vmExists(spec.vmName)) {
            log.info(spec.vmName, "VM already exists; skipping create.")
            return
        }
        val script = buildString {
            appendLine("New-Item -ItemType Directory -Force -Path (Split-Path -Parent ${psq(spec.diffVhdx)}) | Out-Null")
            // The crux of fleet scaling: a differencing child of the golden parent. Creating this is
            // near-instant and stores only this worker's deltas — N workers do not cost N installs.
            appendLine("New-VHD -Path ${psq(spec.diffVhdx)} -ParentPath ${psq(spec.parentVhdx)} -Differencing | Out-Null")
            appendLine("New-VM -Name ${psq(spec.vmName)} -Generation 2 -MemoryStartupBytes ${spec.resources.memoryMb}MB -VHDPath ${psq(spec.diffVhdx)} | Out-Null")
            appendLine("Set-VMProcessor -VMName ${psq(spec.vmName)} -Count ${spec.resources.cpuCores}")
            appendLine("Connect-VMNetworkAdapter -VMName ${psq(spec.vmName)} -SwitchName ${psq(spec.switchName)} -ErrorAction SilentlyContinue")
        }
        psOrThrow(script, log, spec.vmName)
        log.info(spec.vmName, "Created worker VM from golden parent (differencing disk).")
    }

    override suspend fun startWorker(spec: WorkerSpec, log: LogSink) {
        psOrThrow("Start-VM -Name ${psq(spec.vmName)}", log, spec.vmName)
    }

    override suspend fun stopWorker(spec: WorkerSpec, log: LogSink, force: Boolean) {
        // -Force suppresses the "are you sure"; -TurnOff is a hard power-off (no clean shutdown).
        val cmd = if (force) "Stop-VM -Name ${psq(spec.vmName)} -TurnOff -Force"
        else "Stop-VM -Name ${psq(spec.vmName)} -Force"
        psOrThrow(cmd, log, spec.vmName)
    }

    override suspend fun destroyWorker(spec: WorkerSpec, log: LogSink, deleteDisks: Boolean) {
        val script = buildString {
            appendLine("Stop-VM -Name ${psq(spec.vmName)} -TurnOff -Force -ErrorAction SilentlyContinue")
            appendLine("Remove-VM -Name ${psq(spec.vmName)} -Force -ErrorAction SilentlyContinue")
            if (deleteDisks) {
                // Delete ONLY the worker's differencing disk. The golden parent is never touched.
                appendLine("Remove-Item -LiteralPath ${psq(spec.diffVhdx)} -Force -ErrorAction SilentlyContinue")
            }
        }
        psOrThrow(script, log, spec.vmName)
        log.info(spec.vmName, "Destroyed worker VM${if (deleteDisks) " and its differencing disk" else ""}.")
    }

    override suspend fun powerState(spec: WorkerSpec): PowerState {
        val out = ps("(Get-VM -Name ${psq(spec.vmName)} -ErrorAction SilentlyContinue).State").stdout.trim()
        return when (out.lowercase()) {
            "off", "stopped" -> PowerState.OFF
            "running" -> PowerState.RUNNING
            "paused" -> PowerState.PAUSED
            "saved" -> PowerState.SAVED
            "starting" -> PowerState.STARTING
            "stopping" -> PowerState.STOPPING
            else -> PowerState.UNKNOWN
        }
    }

    // ---------------------------------------------------------------------
    // Checkpoints (instant rollback)
    // ---------------------------------------------------------------------

    override suspend fun createCheckpoint(spec: WorkerSpec, name: String, log: LogSink) {
        psOrThrow("Checkpoint-VM -Name ${psq(spec.vmName)} -SnapshotName ${psq(name)}", log, spec.vmName)
    }

    override suspend fun restoreCheckpoint(spec: WorkerSpec, name: String, log: LogSink) {
        psOrThrow("Restore-VMSnapshot -VMName ${psq(spec.vmName)} -Name ${psq(name)} -Confirm:${'$'}false", log, spec.vmName)
    }

    override suspend fun listCheckpoints(spec: WorkerSpec): List<Checkpoint> {
        // Emit one "name|epoch|parent" line per snapshot for easy parsing.
        val script =
            "Get-VMSnapshot -VMName ${psq(spec.vmName)} -ErrorAction SilentlyContinue | " +
                "ForEach-Object { \"${'$'}(${'$'}_.Name)|${'$'}([int][double]::Parse((Get-Date ${'$'}_.CreationTime -UFormat %s)))|${'$'}(${'$'}_.ParentSnapshotName)\" }"
        val out = try {
            ps(script).stdout
        } catch (_: Throwable) {
            return emptyList()
        }
        return out.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() && it.contains('|') }
            .mapNotNull { line ->
                val parts = line.split('|')
                val name = parts.getOrNull(0)?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                Checkpoint(
                    name = name,
                    createdEpochSec = parts.getOrNull(1)?.toLongOrNull(),
                    parentName = parts.getOrNull(2)?.takeIf { it.isNotBlank() },
                )
            }
            .toList()
    }

    // ---------------------------------------------------------------------
    // Guest exec (PowerShell Direct)
    // ---------------------------------------------------------------------

    override suspend fun execInGuest(
        spec: WorkerSpec,
        command: GuestCommand,
        credentials: GuestCredentials,
        log: LogSink,
    ): GuestResult {
        // Compose the full guest command (env + working dir + the command) then base64 it as UTF-16LE
        // so arbitrary multi-line input survives without fragile quote escaping across the host->guest
        // boundary. The marker line lets us recover the guest's REAL exit code (not just the transport
        // code from Invoke-Command).
        val full = buildString {
            if (command.shell == GuestShell.POWERSHELL) {
                command.env.forEach { (k, v) -> append("${'$'}env:$k='${v.replace("'", "''")}'; ") }
                command.workingDir?.let { append("Set-Location -LiteralPath '${it.replace("'", "''")}'; ") }
            } else {
                command.workingDir?.let { append("cd /d \"$it\" && ") }
            }
            append(command.command)
        }
        val b64 = Base64.getEncoder().encodeToString(full.toByteArray(StandardCharsets.UTF_16LE))

        val invoke = when (command.shell) {
            GuestShell.POWERSHELL -> "& powershell.exe -NoProfile -NonInteractive -Command ${'$'}cmd"
            GuestShell.CMD -> "& cmd.exe /c ${'$'}cmd"
        }

        val script = """
            ${'$'}ErrorActionPreference = 'Stop'
            ${'$'}pw = ConvertTo-SecureString ${'$'}env:CLAUDEVM_GUEST_PW -AsPlainText -Force
            ${'$'}cred = New-Object System.Management.Automation.PSCredential('${credentials.username}', ${'$'}pw)
            ${'$'}cmd = [System.Text.Encoding]::Unicode.GetString([System.Convert]::FromBase64String('$b64'))
            ${'$'}out = Invoke-Command -VMName ${psq(spec.vmName)} -Credential ${'$'}cred -ScriptBlock {
                param(${'$'}cmd)
                ${'$'}global:LASTEXITCODE = 0
                $invoke
                "__CLAUDEVM_EXIT__${'$'}LASTEXITCODE"
            } -ArgumentList ${'$'}cmd 2>&1
            ${'$'}out | ForEach-Object { ${'$'}_.ToString() }
        """.trimIndent()

        val result = try {
            runner.powershell(
                script,
                env = mapOf("CLAUDEVM_GUEST_PW" to credentials.password), // never logged
                log = log,
                source = spec.vmName,
                timeout = command.timeoutSeconds?.seconds,
            )
        } catch (t: Throwable) {
            return GuestResult(exitCode = -1, stdout = "", stderr = t.message ?: "guest exec failed")
        }

        // Pull the guest exit code out of the marker line; everything else is stdout.
        var guestExit = result.exitCode
        val sb = StringBuilder()
        result.stdout.lineSequence().forEach { line ->
            val marker = line.indexOf("__CLAUDEVM_EXIT__")
            if (marker >= 0) {
                guestExit = line.substring(marker + "__CLAUDEVM_EXIT__".length).trim().toIntOrNull() ?: guestExit
            } else {
                sb.appendLine(line)
            }
        }
        return GuestResult(exitCode = guestExit, stdout = sb.toString(), stderr = result.stderr)
    }

    // ---------------------------------------------------------------------
    // Connectivity
    // ---------------------------------------------------------------------

    override suspend fun rdpAddress(spec: WorkerSpec): String? {
        val script =
            "(Get-VMNetworkAdapter -VMName ${psq(spec.vmName)} -ErrorAction SilentlyContinue).IPAddresses | " +
                "Where-Object { ${'$'}_ -match '^\\d+\\.\\d+\\.\\d+\\.\\d+${'$'}' } | Select-Object -First 1"
        return try {
            ps(script).stdout.trim().takeIf { it.isNotEmpty() }
        } catch (_: Throwable) {
            null
        }
    }

    override suspend fun openRdp(spec: WorkerSpec, log: LogSink) {
        // Manual computer-use handoff: open the host's RDP client against the worker. Fire-and-forget
        // (do not wait for mstsc to close). Fall back to the VM name if no IP is known yet.
        val target = rdpAddress(spec) ?: spec.vmName
        log.info(spec.vmName, "Opening RDP to $target")
        withContext(Dispatchers.IO) {
            runCatching { ProcessBuilder("mstsc.exe", "/v:$target").start() }
                .onFailure { log.warn(spec.vmName, "Could not launch mstsc.exe: ${it.message}") }
        }
    }

    // ---------------------------------------------------------------------
    // PowerShell helpers
    // ---------------------------------------------------------------------

    /** Single-quote a string as a PowerShell literal (doubling embedded quotes). */
    private fun psq(value: String): String = "'" + value.replace("'", "''") + "'"
    private fun psq(path: Path): String = psq(path.toString())

    /** Run a script with strict error handling; throws on non-zero exit (for mutating operations). */
    private suspend fun psOrThrow(script: String, log: LogSink?, source: String): ProcessResult {
        val full = "${'$'}ErrorActionPreference = 'Stop'\n$script"
        val result = runner.powershell(full, log = log, source = source)
        if (!result.ok) {
            throw RuntimeException("Hyper-V command failed (exit ${result.exitCode}): ${result.stderr.trim().take(400)}")
        }
        return result
    }

    /** Run a probe script; best-effort, never throws on launch (returns the raw result). */
    private suspend fun ps(script: String): ProcessResult =
        runner.powershell(script, source = "hyperv")

    private suspend fun vmExists(name: String): Boolean = try {
        ps("[bool](Get-VM -Name ${psq(name)} -ErrorAction SilentlyContinue)").stdout.trim()
            .equals("True", ignoreCase = true)
    } catch (_: Throwable) {
        false
    }

    private suspend fun testPath(path: Path): Boolean = try {
        ps("Test-Path -LiteralPath ${psq(path)}").stdout.trim().equals("True", ignoreCase = true)
    } catch (_: Throwable) {
        false
    }

    private fun parseKv(output: String): Map<String, String> =
        output.lineSequence()
            .mapNotNull { line ->
                val idx = line.indexOf('=')
                if (idx <= 0) null else line.substring(0, idx).trim() to line.substring(idx + 1).trim()
            }
            .toMap()

    private fun Map<String, String>.bool(key: String): Boolean =
        this[key]?.equals("True", ignoreCase = true) == true
}
