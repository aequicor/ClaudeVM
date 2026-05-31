package dev.claudevm.core.preflight

import dev.claudevm.core.model.BackendAvailability
import dev.claudevm.core.model.BackendKind
import dev.claudevm.core.model.CheckStatus
import dev.claudevm.core.model.FleetConfig
import dev.claudevm.core.model.PreflightCheck
import dev.claudevm.core.model.PreflightReport
import dev.claudevm.core.process.ProcessRunner
import java.lang.management.ManagementFactory
import java.nio.file.Path
import java.time.LocalDate
import kotlin.io.path.exists
import kotlin.time.Duration.Companion.seconds

/**
 * Builds the host [PreflightReport]: a set of [PreflightCheck] cards that tell the user whether this
 * machine can host the fleet, plus the ToS / subscription / resource caveats the project must surface.
 *
 * Two probe families:
 *  - JVM-native (cross-platform, reliable): total RAM, logical CPU count, free disk on the work/golden
 *    volumes, presence of GH_TOKEN. These work on the macOS dev host too.
 *  - Windows-only host probes (VT-x/SLAT in firmware, Windows edition) via PowerShell. BEST-EFFORT:
 *    on a non-Windows host (or if PowerShell is unavailable) they degrade to an INFO card rather than
 *    crash. On the real Windows target they give an authoritative answer.
 *
 * The resource math is the crux of the ">=3 workers is heavy" story:
 *   RAM  needed = fleetSize * perWorker.memoryMb   (NOT shareable across VMs)
 *   vCPU needed = fleetSize * perWorker.cpuCores   (oversubscription only contends, never errors)
 *   Disk: differencing VHDX children START small but GROW toward the parent; they save DISK, but NOT
 *         RAM or CPU — every running guest pays full memory/CPU cost.
 *
 * [ProcessRunner] is injectable for testing; the default real one is used in production.
 */
class HostPreflight(private val runner: ProcessRunner = ProcessRunner()) {

    /**
     * Run all checks and assemble the report.
     *
     * @param backendAvailability the result of [dev.claudevm.core.backend.VmBackend.checkAvailable];
     *        FleetManager probes the backend and hands it here so the report has a single source of
     *        truth and HostPreflight stays backend-agnostic.
     */
    suspend fun run(config: FleetConfig, backendAvailability: BackendAvailability): PreflightReport {
        val checks = buildList {
            add(backendCard(backendAvailability))
            add(virtualizationCard(config.backend))
            add(windowsEditionCard(config.backend))
            add(ramCard(config))
            add(diskCard(config))
            add(cpuCard(config))
            add(ghTokenCard())
            // ToS / subscription / usage caveats — required by the project's auth constraints.
            add(subscriptionLimitCard())
            add(claudeAgentCreditCard())
            add(fleetSizeCaveatCard(config))
        }
        return PreflightReport(checks)
    }

    // --- Backend availability (fed in from VmBackend.checkAvailable) ------------------------------

    private fun backendCard(a: BackendAvailability): PreflightCheck {
        val title = "${a.backend.display} available"
        val version = a.version?.let { " ($it)" } ?: ""
        return if (a.available) {
            PreflightCheck("backend", title, CheckStatus.PASS, "Backend is usable$version.")
        } else {
            // No usable hypervisor is fatal: nothing downstream can run.
            PreflightCheck(
                id = "backend",
                title = title,
                status = CheckStatus.FAIL,
                detail = "Backend is not usable$version." + a.issues.joinToString(prefix = " ", separator = " "),
                remediation = if (a.backend == BackendKind.HYPERV)
                    "Enable the Hyper-V Windows feature (Pro/Enterprise/Education) or switch to the VirtualBox fallback."
                else
                    "Install VirtualBox and ensure VBoxManage is on PATH.",
            )
        }
    }

    // --- Hardware virtualization (VT-x/AMD-V + SLAT) ---------------------------------------------

    private suspend fun virtualizationCard(backend: BackendKind): PreflightCheck {
        val id = "virtualization"
        val title = "Hardware virtualization (VT-x/AMD-V + SLAT)"
        val probe = probeVirtualization()
            ?: return PreflightCheck(
                id, title, CheckStatus.INFO,
                "Could not determine firmware virtualization state (host probe unavailable — not a Windows host?).",
                remediation = "On the target host, confirm VT-x/AMD-V and SLAT are enabled in BIOS/UEFI.",
            )

        // If a hypervisor is already present, the firmware features are necessarily on.
        if (probe.hypervisorPresent) {
            return PreflightCheck(id, title, CheckStatus.PASS, "Enabled (a hypervisor is already running).")
        }
        val vtEnabled = probe.vmMonitorModeExtensions && probe.virtualizationFirmwareEnabled
        if (!vtEnabled) {
            // Fatal for both backends: 64-bit Windows guests require hardware virtualization.
            return PreflightCheck(
                id, title, CheckStatus.FAIL,
                "Hardware virtualization (VT-x/AMD-V) is disabled in firmware/BIOS.",
                remediation = "Reboot into BIOS/UEFI and enable Intel VT-x / AMD-V (and IOMMU/VT-d if present).",
            )
        }
        if (!probe.secondLevelAddressTranslation) {
            return if (backend == BackendKind.HYPERV) {
                PreflightCheck(
                    id, title, CheckStatus.FAIL,
                    "Hyper-V requires SLAT (EPT/NPT), which is not available on this CPU.",
                    remediation = "Use the VirtualBox fallback, or run on a CPU with SLAT.",
                )
            } else {
                PreflightCheck(id, title, CheckStatus.WARN, "SLAT (nested paging) unavailable; VirtualBox will run but slower.")
            }
        }
        return PreflightCheck(id, title, CheckStatus.PASS, "VT-x/AMD-V and SLAT are enabled.")
    }

    // --- Windows edition (Hyper-V is absent on Home) ---------------------------------------------

    private suspend fun windowsEditionCard(backend: BackendKind): PreflightCheck {
        val id = "windows-edition"
        val title = "Windows edition supports Hyper-V"
        val caption = probeWindowsCaption()
            ?: return PreflightCheck(
                id, title, CheckStatus.INFO,
                "Could not determine Windows edition (host probe unavailable).",
                remediation = "Hyper-V needs Pro/Enterprise/Education; Windows Home must use the VirtualBox fallback.",
            )
        val isHome = caption.contains("Home", ignoreCase = true)
        return when {
            backend == BackendKind.VIRTUALBOX ->
                PreflightCheck(id, title, CheckStatus.INFO, "$caption — VirtualBox fallback selected; Hyper-V edition requirement N/A.")
            isHome ->
                // Recommend the documented fallback rather than failing silently.
                PreflightCheck(
                    id, title, CheckStatus.FAIL,
                    "$caption does not include Hyper-V.",
                    remediation = "Switch the backend to the VirtualBox fallback (the Windows-Home path).",
                )
            else ->
                PreflightCheck(id, title, CheckStatus.PASS, "$caption includes Hyper-V.")
        }
    }

    // --- RAM ---------------------------------------------------------------------------------------

    private fun ramCard(config: FleetConfig): PreflightCheck {
        val id = "ram"
        val title = "RAM for fleet"
        val totalMb = totalPhysicalMemoryMb()
            ?: return PreflightCheck(id, title, CheckStatus.INFO, "Could not read total physical memory.")
        // RAM is NOT shared between guests: every running VM costs its full memoryMb.
        val neededMb = config.fleetSize.toLong() * config.perWorker.memoryMb
        val freeAfter = totalMb - neededMb
        val detail = "Fleet of ${config.fleetSize} x ${config.perWorker.memoryMb} MB = $neededMb MB; host has $totalMb MB " +
            "(reserve ~$HOST_RAM_HEADROOM_MB MB for the host OS)."
        return when {
            neededMb + HOST_RAM_HEADROOM_MB > totalMb ->
                PreflightCheck(id, title, CheckStatus.FAIL, "$detail Not enough RAM once host headroom is reserved.",
                    remediation = "Reduce the fleet size or per-worker memory, or add RAM.")
            freeAfter < 2 * HOST_RAM_HEADROOM_MB ->
                PreflightCheck(id, title, CheckStatus.WARN, "$detail Little headroom left; the host may swap under load.")
            else ->
                PreflightCheck(id, title, CheckStatus.PASS, detail)
        }
    }

    // --- Disk --------------------------------------------------------------------------------------

    private fun diskCard(config: FleetConfig): PreflightCheck {
        val id = "disk"
        val title = "Free disk space"
        val workFreeGb = usableSpaceGb(config.workDir)
        val goldenFreeGb = usableSpaceGb(config.goldenVhdxPath.parent ?: config.goldenVhdxPath)
        if (workFreeGb == null && goldenFreeGb == null) {
            return PreflightCheck(id, title, CheckStatus.INFO, "Could not read free disk space for the work/golden volumes.")
        }
        // Differencing children grow toward the parent, so budget per-worker growth even though they start tiny.
        val neededGb = GOLDEN_DISK_GB + config.fleetSize.toLong() * PER_WORKER_DISK_GROWTH_GB
        val worstFreeGb = listOfNotNull(workFreeGb, goldenFreeGb).min()
        val volumes = buildString {
            workFreeGb?.let { append("workDir volume: $it GB free") }
            if (goldenFreeGb != null && goldenFreeGb != workFreeGb) {
                if (isNotEmpty()) append("; ")
                append("golden volume: $goldenFreeGb GB free")
            }
        }
        val detail = "$volumes. Estimate ~$neededGb GB (golden ~$GOLDEN_DISK_GB GB + ${config.fleetSize} differencing disks). " +
            "Differencing VHDX saves DISK, but not RAM or CPU."
        return when {
            worstFreeGb < MIN_FREE_DISK_GB_HARD ->
                PreflightCheck(id, title, CheckStatus.FAIL, "$detail Critically low free space.",
                    remediation = "Free up space or move workDir/golden to a larger volume.")
            worstFreeGb < neededGb ->
                PreflightCheck(id, title, CheckStatus.WARN, "$detail May run out as differencing disks grow.")
            else ->
                PreflightCheck(id, title, CheckStatus.PASS, detail)
        }
    }

    // --- CPU ---------------------------------------------------------------------------------------

    private fun cpuCard(config: FleetConfig): PreflightCheck {
        val id = "cpu"
        val title = "CPU cores for fleet"
        val cores = Runtime.getRuntime().availableProcessors()
        val neededVcpu = config.fleetSize * config.perWorker.cpuCores
        val detail = "Fleet wants ${config.fleetSize} x ${config.perWorker.cpuCores} = $neededVcpu vCPU; host has $cores logical cores."
        return when {
            neededVcpu > 2 * cores ->
                PreflightCheck(id, title, CheckStatus.FAIL, "$detail Heavily oversubscribed; guests will be very slow.",
                    remediation = "Reduce the fleet size or per-worker cores.")
            neededVcpu > cores ->
                // Oversubscription contends but never errors — WARN, not FAIL.
                PreflightCheck(id, title, CheckStatus.WARN, "$detail Oversubscribed; cores will be shared and contended.")
            else ->
                PreflightCheck(id, title, CheckStatus.PASS, detail)
        }
    }

    // --- GH_TOKEN ----------------------------------------------------------------------------------

    private fun ghTokenCard(): PreflightCheck {
        val id = "gh-token"
        val title = "GH_TOKEN in environment"
        // SECURITY: we only check for PRESENCE; the value is never read into state, logged, or persisted.
        // git uses a credential helper that reads GH_TOKEN from the env at runtime.
        return if (System.getenv("GH_TOKEN").isNullOrBlank()) {
            PreflightCheck(
                id, title, CheckStatus.WARN,
                "GH_TOKEN is not set. git push / gh to private repos will fail in the guests until it is set.",
                remediation = "Set GH_TOKEN in the environment that launches the workers (never commit it).",
            )
        } else {
            PreflightCheck(
                id, title, CheckStatus.INFO,
                "GH_TOKEN is present. It is read by the git credential helper at runtime and never stored or logged.",
            )
        }
    }

    // --- ToS / subscription caveats (required by project auth constraints) ------------------------

    private fun subscriptionLimitCard(): PreflightCheck = PreflightCheck(
        id = "subscription-usage",
        title = "Claude subscription usage",
        status = CheckStatus.WARN,
        detail = "computer-use (Claude Desktop) and headless `claude -p` run on your Claude.ai SUBSCRIPTION, not the API " +
            "(no ANTHROPIC_API_KEY; not via Bedrock/Vertex/Foundry). A parallel fleet draws heavily on subscription limits.",
    )

    private fun claudeAgentCreditCard(): PreflightCheck {
        // Date-aware: before the cutover, `claude -p` spends interactive limits; after, a separate Agent SDK credit.
        val today = LocalDate.now()
        val detail = if (today.isBefore(AGENT_SDK_CUTOVER)) {
            "Until $AGENT_SDK_CUTOVER, headless `claude -p` CONSUMES your interactive usage limits. " +
                "From $AGENT_SDK_CUTOVER it draws from a separate monthly Agent SDK credit instead."
        } else {
            "Since $AGENT_SDK_CUTOVER, headless `claude -p` draws from your separate monthly Agent SDK credit " +
                "(no longer your interactive limits)."
        }
        return PreflightCheck("claude-agent-credit", "Headless `claude -p` billing", CheckStatus.INFO, detail)
    }

    private fun fleetSizeCaveatCard(config: FleetConfig): PreflightCheck {
        // >=3 workers is near the edge of normal individual use; surface it, do not block.
        val status = if (config.fleetSize >= 3) CheckStatus.WARN else CheckStatus.INFO
        return PreflightCheck(
            id = "fleet-size",
            title = "Fleet size vs. individual use",
            status = status,
            detail = "Running ${config.fleetSize} workers on one subscription is resource-heavy and near the edge of normal " +
                "INDIVIDUAL use. This is an interactive, human-in-the-loop tool — not an always-on or business scenario.",
        )
    }

    // --- Windows host probes (best-effort PowerShell) --------------------------------------------

    /** Parsed Hyper-V firmware requirement fields from Get-ComputerInfo. */
    private data class VirtProbe(
        val hypervisorPresent: Boolean,
        val vmMonitorModeExtensions: Boolean,
        val virtualizationFirmwareEnabled: Boolean,
        val secondLevelAddressTranslation: Boolean,
    )

    private suspend fun probeVirtualization(): VirtProbe? {
        // Single line "present|vmx|fwEnabled|slat" so parsing is trivial and locale-independent.
        val script = "\$c = Get-ComputerInfo -Property HyperVisorPresent," +
            "HyperVRequirementVMMonitorModeExtensions," +
            "HyperVRequirementVirtualizationFirmwareEnabled," +
            "HyperVRequirementSecondLevelAddressTranslation; " +
            "\"\$(\$c.HyperVisorPresent)|\$(\$c.HyperVRequirementVMMonitorModeExtensions)|" +
            "\$(\$c.HyperVRequirementVirtualizationFirmwareEnabled)|" +
            "\$(\$c.HyperVRequirementSecondLevelAddressTranslation)\""
        val out = powershell(script) ?: return null
        val parts = out.trim().split("|")
        if (parts.size < 4) return null
        return VirtProbe(
            hypervisorPresent = parts[0].toBooleanLoose(),
            vmMonitorModeExtensions = parts[1].toBooleanLoose(),
            virtualizationFirmwareEnabled = parts[2].toBooleanLoose(),
            secondLevelAddressTranslation = parts[3].toBooleanLoose(),
        )
    }

    private suspend fun probeWindowsCaption(): String? =
        powershell("(Get-CimInstance -ClassName Win32_OperatingSystem).Caption")?.trim()?.ifBlank { null }

    /**
     * Run a PowerShell one-liner via [ProcessRunner.powershell] and return stdout, or null on any
     * failure (non-zero exit, missing PowerShell, non-Windows host). Wrapped broadly because this is
     * purely best-effort diagnostics that must never break the report.
     */
    private suspend fun powershell(script: String): String? = try {
        val result = runner.powershell(script = script, source = "preflight", timeout = 20.seconds)
        if (result.ok) result.stdout else null
    } catch (_: Exception) {
        null
    }

    private fun String.toBooleanLoose(): Boolean = trim().equals("True", ignoreCase = true)

    // --- JVM-native resource probes --------------------------------------------------------------

    private fun totalPhysicalMemoryMb(): Long? = try {
        val os = ManagementFactory.getOperatingSystemMXBean() as com.sun.management.OperatingSystemMXBean
        os.totalMemorySize / (1024 * 1024)
    } catch (_: Exception) {
        null
    }

    /** Usable space in GB for the volume holding [path], walking up to the nearest existing ancestor. */
    private fun usableSpaceGb(path: Path): Long? {
        var p: Path? = path
        while (p != null && !p.exists()) p = p.parent
        if (p == null) return null
        val usable = p.toFile().usableSpace
        return if (usable <= 0L) null else usable / (1024L * 1024L * 1024L)
    }

    private companion object {
        const val HOST_RAM_HEADROOM_MB = 4096L          // leave ~4 GB for the host OS
        const val GOLDEN_DISK_GB = 60L                  // rough golden parent VHDX footprint
        const val PER_WORKER_DISK_GROWTH_GB = 20L       // expected differencing-disk growth per worker
        const val MIN_FREE_DISK_GB_HARD = 20L           // below this, fail outright
        val AGENT_SDK_CUTOVER: LocalDate = LocalDate.of(2026, 6, 15)  // claude -p switches to Agent SDK credit
    }
}
