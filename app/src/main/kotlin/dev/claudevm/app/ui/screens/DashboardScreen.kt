package dev.claudevm.app.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Article
import androidx.compose.material.icons.filled.Computer
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.PhotoCamera
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.RestartAlt
import androidx.compose.material.icons.filled.Restore
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.claudevm.app.ui.Screen
import dev.claudevm.app.ui.components.ConfirmDialog
import dev.claudevm.app.ui.components.IntStepper
import dev.claudevm.app.ui.components.SectionCard
import dev.claudevm.app.ui.components.StageTracker
import dev.claudevm.app.ui.components.StatusBadge
import dev.claudevm.app.viewmodel.FleetViewModel
import dev.claudevm.core.model.FleetConfig
import dev.claudevm.core.model.VmStatus
import dev.claudevm.core.model.WorkerId
import dev.claudevm.core.model.WorkerRuntime

/**
 * Fleet dashboard: bulk lifecycle controls + one card per worker, all driven reactively off
 * [FleetViewModel.fleet]. Destructive actions are gated behind [ConfirmDialog].
 */
@Composable
fun DashboardScreen(vm: FleetViewModel) {
    val fleet by vm.fleet.collectAsState()
    val config by vm.config.collectAsState()
    val busy by vm.busy.collectAsState()

    val configSize = config?.fleetSize ?: FleetConfig.MIN_FLEET_SIZE
    // Reset the scale draft whenever the persisted fleet size changes (e.g. after a scale completes).
    var scaleValue by remember(configSize) { mutableStateOf(configSize) }

    var destroyAllOpen by remember { mutableStateOf(false) }
    var destroyTarget by remember { mutableStateOf<WorkerId?>(null) }
    var checkpointTarget by remember { mutableStateOf<WorkerId?>(null) }
    var restoreTarget by remember { mutableStateOf<WorkerId?>(null) }

    Column(Modifier.fillMaxSize().padding(24.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Fleet", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
            Spacer(Modifier.weight(1f))
            OutlinedButton(onClick = vm::refresh, enabled = !busy) {
                Icon(Icons.Filled.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text("Refresh")
            }
        }
        Spacer(Modifier.height(16.dp))

        // --- Fleet-wide actions + scale ---
        SectionCard("Fleet actions") {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Button(onClick = vm::createFleet, enabled = !busy) { Text("Create fleet") }
                    OutlinedButton(onClick = vm::startAll, enabled = !busy) { Text("Start all") }
                    OutlinedButton(onClick = vm::stopAll, enabled = !busy) { Text("Stop all") }
                    OutlinedButton(onClick = { destroyAllOpen = true }, enabled = !busy) {
                        Text("Destroy all", color = MaterialTheme.colorScheme.error)
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                    IntStepper(
                        label = "Scale to",
                        value = scaleValue,
                        onValueChange = { scaleValue = it },
                        min = FleetConfig.MIN_FLEET_SIZE,
                        max = FleetConfig.MAX_FLEET_SIZE,
                        helperText = "Minimum is ${FleetConfig.MIN_FLEET_SIZE} workers.",
                    )
                    Button(onClick = { vm.scale(scaleValue) }, enabled = !busy && scaleValue != configSize) {
                        Text("Apply scale")
                    }
                    Text(
                        "Current: $configSize worker(s).",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
        Spacer(Modifier.height(16.dp))

        // --- Worker grid ---
        if (fleet.isEmpty()) {
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(24.dp)) {
                    Text("No workers yet.", style = MaterialTheme.typography.titleMedium)
                    Spacer(Modifier.height(4.dp))
                    Text(
                        "Build the golden image, then \"Create fleet\" to spin up ${configSize} isolated worker VMs.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        } else {
            LazyVerticalGrid(
                columns = GridCells.Adaptive(minSize = 460.dp),
                horizontalArrangement = Arrangement.spacedBy(16.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
                modifier = Modifier.fillMaxSize(),
            ) {
                items(fleet, key = { it.id.index }) { worker ->
                    WorkerCard(
                        worker = worker,
                        busy = busy,
                        onOpenRdp = { vm.openRdp(worker.id) },
                        onLogs = {
                            vm.selectWorker(worker.id)
                            vm.navigate(Screen.LOGS)
                        },
                        onStart = { vm.startWorker(worker.id) },
                        onStop = { vm.stopWorker(worker.id) },
                        onRestart = { vm.restartWorker(worker.id) },
                        onCheckpoint = { checkpointTarget = worker.id },
                        onRestore = { restoreTarget = worker.id },
                        onDestroy = { destroyTarget = worker.id },
                        onClaudeReady = { ready -> vm.setClaudeReady(worker.id, ready) },
                    )
                }
            }
        }
    }

    // --- Dialogs ---
    if (destroyAllOpen) {
        ConfirmDialog(
            title = "Destroy all workers?",
            text = "This deletes every worker VM and its differencing disk. The golden parent image is untouched. " +
                "Unpushed work on worker branches will be lost.",
            confirmLabel = "Destroy all",
            onConfirm = vm::destroyAll,
            onDismiss = { destroyAllOpen = false },
        )
    }
    destroyTarget?.let { id ->
        ConfirmDialog(
            title = "Destroy $id?",
            text = "Deletes this worker's VM and differencing disk. Unpushed work on its branch will be lost.",
            confirmLabel = "Destroy",
            onConfirm = { vm.destroyWorker(id) },
            onDismiss = { destroyTarget = null },
        )
    }
    checkpointTarget?.let { id ->
        NameDialog(
            title = "Checkpoint $id",
            label = "Checkpoint name",
            initial = "manual-${System.currentTimeMillis() / 1000}",
            confirmLabel = "Create",
            onConfirm = { name -> vm.checkpoint(id, name) },
            onDismiss = { checkpointTarget = null },
        )
    }
    restoreTarget?.let { id ->
        NameDialog(
            title = "Restore $id",
            label = "Checkpoint name to restore",
            initial = "",
            confirmLabel = "Restore",
            destructive = true,
            onConfirm = { name -> vm.restoreCheckpoint(id, name) },
            onDismiss = { restoreTarget = null },
        )
    }
}

@Composable
private fun WorkerCard(
    worker: WorkerRuntime,
    busy: Boolean,
    onOpenRdp: () -> Unit,
    onLogs: () -> Unit,
    onStart: () -> Unit,
    onStop: () -> Unit,
    onRestart: () -> Unit,
    onCheckpoint: () -> Unit,
    onRestore: () -> Unit,
    onDestroy: () -> Unit,
    onClaudeReady: (Boolean) -> Unit,
) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(worker.vmName, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.weight(1f))
                StatusBadge(worker.status)
            }
            Text(
                "branch: ${worker.branch}",
                style = MaterialTheme.typography.bodySmall,
                fontFamily = FontFamily.Monospace,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                "task: " + (worker.assignedTask?.takeIf { it.isNotBlank() } ?: "none") +
                    (if (worker.taskRunning) "  (running)" else ""),
                style = MaterialTheme.typography.bodySmall,
                color = if (worker.taskRunning) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
            )
            val commit = worker.lastCommit
            Text(
                "last commit: " + (if (commit != null) "${commit.shortHash} ${commit.message}" else "none"),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
            )
            worker.error?.let {
                Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            }

            Spacer(Modifier.height(4.dp))
            StageTracker(worker.workflow)

            // Claude-ready (manual handoff) confirmation.
            Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(checked = worker.claudeReady, onCheckedChange = onClaudeReady)
                Text(
                    "Claude ready (signed in + computer-use enabled)",
                    style = MaterialTheme.typography.bodySmall,
                )
            }

            // Actions, in two rows so they fit narrow cards without experimental FlowRow.
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                CompactAction(Icons.Filled.Computer, "RDP", onOpenRdp, enabled = true)
                CompactAction(Icons.Filled.Article, "Logs", onLogs, enabled = true)
                if (worker.status == VmStatus.RUNNING) {
                    CompactAction(Icons.Filled.Stop, "Stop", onStop, enabled = !busy)
                } else {
                    CompactAction(Icons.Filled.PlayArrow, "Start", onStart, enabled = !busy)
                }
                CompactAction(Icons.Filled.RestartAlt, "Restart", onRestart, enabled = !busy)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                CompactAction(Icons.Filled.PhotoCamera, "Checkpoint", onCheckpoint, enabled = !busy)
                CompactAction(Icons.Filled.Restore, "Restore", onRestore, enabled = !busy)
                CompactAction(Icons.Filled.Delete, "Destroy", onDestroy, enabled = !busy, destructive = true)
            }
        }
    }
}

@Composable
private fun CompactAction(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    onClick: () -> Unit,
    enabled: Boolean,
    destructive: Boolean = false,
) {
    TextButton(onClick = onClick, enabled = enabled) {
        Icon(
            icon,
            contentDescription = null,
            modifier = Modifier.size(18.dp),
            tint = if (destructive) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
        )
        Spacer(Modifier.width(4.dp))
        Text(
            label,
            style = MaterialTheme.typography.labelMedium,
            color = if (destructive) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
        )
    }
}

/** Small modal that collects a single name (used for checkpoint create/restore). */
@Composable
private fun NameDialog(
    title: String,
    label: String,
    initial: String,
    confirmLabel: String,
    onConfirm: (String) -> Unit,
    onDismiss: () -> Unit,
    destructive: Boolean = false,
) {
    var name by remember { mutableStateOf(initial) }
    androidx.compose.material3.AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            OutlinedTextField(
                value = name,
                onValueChange = { name = it },
                label = { Text(label) },
                singleLine = true,
            )
        },
        confirmButton = {
            TextButton(
                onClick = { onConfirm(name.trim()); onDismiss() },
                enabled = name.isNotBlank(),
            ) {
                Text(
                    confirmLabel,
                    color = if (destructive) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                )
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}
