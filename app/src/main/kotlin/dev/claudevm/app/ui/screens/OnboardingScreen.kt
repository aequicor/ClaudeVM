package dev.claudevm.app.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.claudevm.app.ui.components.CheckRow
import dev.claudevm.app.ui.components.IntStepper
import dev.claudevm.app.ui.components.LabeledDropdown
import dev.claudevm.app.ui.components.LabeledTextField
import dev.claudevm.app.ui.components.NoticeCard
import dev.claudevm.app.ui.components.NoticeTone
import dev.claudevm.app.ui.components.SectionCard
import dev.claudevm.app.viewmodel.FleetViewModel
import dev.claudevm.core.model.BackendKind
import dev.claudevm.core.model.FleetConfig
import dev.claudevm.core.model.NetworkMode

/**
 * First-run configuration. Binds entirely to [FleetViewModel.draft] via `updateDraft`; nothing here
 * keeps its own copy of the config so the single source of truth stays in the view model.
 */
@Composable
fun OnboardingScreen(vm: FleetViewModel) {
    val draft by vm.draft.collectAsState()
    val errors by vm.configErrors.collectAsState()
    val preflight by vm.preflight.collectAsState()
    val preflightRunning by vm.preflightRunning.collectAsState()

    Column(
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Text("Configuration", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)

        // --- Auth / ToS reality. Plain language, surfaced before anything is built. ---
        AuthRealityPanel()

        // --- Backend & golden image ---
        SectionCard("Backend & golden image") {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                LabeledDropdown(
                    label = "Hypervisor backend",
                    selected = draft.backend,
                    items = BackendKind.entries,
                    itemLabel = { it.display },
                    onSelect = { sel -> vm.updateDraft { it.copy(backend = sel) } },
                )
                LabeledTextField(
                    label = "Windows install ISO (only needed to build the golden image)",
                    value = draft.windowsIsoPath,
                    onValueChange = { v -> vm.updateDraft { it.copy(windowsIsoPath = v) } },
                    placeholder = "C:\\iso\\Windows.iso",
                )
                LabeledTextField(
                    label = "Golden parent VHDX path",
                    value = draft.goldenVhdxPath,
                    onValueChange = { v -> vm.updateDraft { it.copy(goldenVhdxPath = v) } },
                    placeholder = "C:\\ClaudeVM\\golden\\parent.vhdx",
                    isError = errors.any { it.contains("Golden VHDX", ignoreCase = true) },
                )
            }
        }

        // --- Project & branches ---
        SectionCard("Project & branches") {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                LabeledTextField(
                    label = "Project repository URL",
                    value = draft.projectRepoUrl,
                    onValueChange = { v -> vm.updateDraft { it.copy(projectRepoUrl = v) } },
                    placeholder = "https://github.com/owner/repo.git",
                    isError = errors.any { it.contains("repository", ignoreCase = true) },
                )
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    LabeledTextField(
                        label = "Base branch",
                        value = draft.baseBranch,
                        onValueChange = { v -> vm.updateDraft { it.copy(baseBranch = v) } },
                        placeholder = "main",
                        modifier = Modifier.weight(1f),
                    )
                    LabeledTextField(
                        label = "Worker branch prefix",
                        value = draft.branchPrefix,
                        onValueChange = { v -> vm.updateDraft { it.copy(branchPrefix = v) } },
                        placeholder = "fleet/worker-",
                        supportingText = "Each worker gets ${draft.branchPrefix}<N>",
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }

        // --- Fleet size & per-worker resources ---
        SectionCard("Fleet size & resources") {
            Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
                IntStepper(
                    label = "Fleet size (workers)",
                    value = draft.fleetSize,
                    onValueChange = { n -> vm.updateDraft { it.copy(fleetSize = n) } },
                    min = FleetConfig.MIN_FLEET_SIZE,
                    max = FleetConfig.MAX_FLEET_SIZE,
                    helperText = "Minimum is ${FleetConfig.MIN_FLEET_SIZE}: ClaudeVM exists to run a fleet, not a single VM.",
                )
                if (draft.fleetSize >= FleetConfig.MIN_FLEET_SIZE) {
                    NoticeCard(
                        "Running ${draft.fleetSize} workers on one subscription is resource-heavy and near the edge " +
                            "of normal individual use. This is not an always-on or business scenario.",
                        tone = NoticeTone.WARNING,
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(24.dp)) {
                    IntStepper(
                        label = "CPU cores / worker",
                        value = draft.cpuCores,
                        onValueChange = { n -> vm.updateDraft { it.copy(cpuCores = n) } },
                        min = 1,
                        max = 16,
                    )
                    IntStepper(
                        label = "Memory / worker",
                        value = draft.memoryMb.toInt(),
                        onValueChange = { n -> vm.updateDraft { it.copy(memoryMb = n.toLong()) } },
                        min = 2048,
                        max = 65536,
                        step = 512,
                        suffix = "MB",
                    )
                    IntStepper(
                        label = "Disk / worker",
                        value = draft.diskGb,
                        onValueChange = { n -> vm.updateDraft { it.copy(diskGb = n) } },
                        min = 40,
                        max = 2048,
                        step = 10,
                        suffix = "GB",
                    )
                }
                Text(
                    "Differencing disks keep disk use low (only each worker's changes are stored), but " +
                        "${draft.fleetSize} workers still cost ${draft.fleetSize}x the RAM and CPU above.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        // --- Network & paths ---
        SectionCard("Network & paths") {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                LabeledDropdown(
                    label = "Network mode",
                    selected = draft.network,
                    items = NetworkMode.entries,
                    itemLabel = { it.display },
                    itemSubtitle = { it.description },
                    onSelect = { sel -> vm.updateDraft { it.copy(network = sel) } },
                )
                Text(
                    draft.network.description,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    LabeledTextField(
                        label = "Work directory (run-state, diffs, logs)",
                        value = draft.workDir,
                        onValueChange = { v -> vm.updateDraft { it.copy(workDir = v) } },
                        isError = errors.any { it.contains("Work directory", ignoreCase = true) },
                        modifier = Modifier.weight(1f),
                    )
                    LabeledTextField(
                        label = "Virtual switch name",
                        value = draft.switchName,
                        onValueChange = { v -> vm.updateDraft { it.copy(switchName = v) } },
                        placeholder = "ClaudeVM-NAT",
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }

        // --- Validation errors ---
        if (errors.isNotEmpty()) {
            Surface(
                color = MaterialTheme.colorScheme.errorContainer,
                contentColor = MaterialTheme.colorScheme.onErrorContainer,
                shape = RoundedCornerShape(8.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(Modifier.padding(12.dp)) {
                    Text("Fix before continuing:", fontWeight = FontWeight.SemiBold)
                    errors.forEach { Text("- $it", style = MaterialTheme.typography.bodyMedium) }
                }
            }
        }

        // --- Preflight (doctor) ---
        SectionCard(
            title = "Preflight",
            trailing = {
                OutlinedButton(onClick = vm::runPreflight, enabled = !preflightRunning) {
                    if (preflightRunning) {
                        CircularProgressIndicator(Modifier.height(16.dp).width(16.dp), strokeWidth = 2.dp)
                        Spacer(Modifier.width(8.dp))
                        Text("Running...")
                    } else {
                        Text("Run preflight")
                    }
                }
            },
        ) {
            val report = preflight
            if (report == null) {
                Text(
                    "Probe the host for backend availability, virtualization support and tooling before building.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    report.checks.forEach { c ->
                        CheckRow(title = c.title, status = c.status, detail = c.detail, remediation = c.remediation)
                    }
                    if (report.hasFailures) {
                        NoticeCard(
                            "Some checks failed. The host likely cannot run the fleet until these are resolved.",
                            tone = NoticeTone.WARNING,
                        )
                    }
                }
            }
        }

        // --- Apply ---
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
            Button(onClick = vm::applyConfig) { Text("Apply and continue") }
            Text(
                "Saves non-secret config and opens the golden-image step.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Spacer(Modifier.height(24.dp))
    }
}

/** Plain-language summary of the auth / ToS constraints the user must understand up front. */
@Composable
private fun AuthRealityPanel() {
    SectionCard("How auth works (read this first)") {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            BulletLine(
                "No API key. ClaudeVM never uses or stores an ANTHROPIC_API_KEY. Computer-use comes from " +
                    "Claude Desktop on your claude.ai subscription, not the API (it does not work via Bedrock/Vertex).",
            )
            BulletLine(
                "Manual login. You sign into Claude Desktop and Claude Code BY HAND inside each VM. " +
                    "ClaudeVM never captures, stores, or injects your subscription login tokens.",
            )
            BulletLine(
                "git uses GH_TOKEN from the environment at runtime via a credential helper. " +
                    "Tokens are never written to config or committed.",
            )
            BulletLine(
                "The guest admin password is a throwaway SANDBOX account, kept in memory only — never logged or saved.",
            )
            NoticeCard(
                "Headless tasks run `claude -p`, which currently consumes your interactive limits. " +
                    "From 2026-06-15 it draws from a separate monthly Agent SDK credit instead.",
                tone = NoticeTone.WARNING,
            )
        }
    }
}

@Composable
private fun BulletLine(text: String) {
    Row {
        Text("- ", style = MaterialTheme.typography.bodyMedium)
        Text(text, style = MaterialTheme.typography.bodyMedium)
    }
}
