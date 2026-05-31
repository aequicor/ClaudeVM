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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.claudevm.app.ui.components.NoticeCard
import dev.claudevm.app.ui.components.NoticeTone
import dev.claudevm.app.ui.components.SectionCard
import dev.claudevm.app.ui.components.StageTracker
import dev.claudevm.app.ui.components.StatusBadge
import dev.claudevm.app.viewmodel.FleetViewModel
import dev.claudevm.core.model.WorkerRuntime

/**
 * Headless task control. A broadcast prompt fans out to all workers; per-worker rows allow targeting
 * one worker. Both ultimately run `claude -p` inside the guest on the user's subscription.
 */
@Composable
fun TasksScreen(vm: FleetViewModel) {
    val prompt by vm.taskPrompt.collectAsState()
    val commitAndPush by vm.commitAndPush.collectAsState()
    val fleet by vm.fleet.collectAsState()
    val busy by vm.busy.collectAsState()

    // Per-worker prompt drafts, keyed by worker index. Falls back to the worker's assigned task.
    val perWorkerDrafts = remember { mutableStateMapOf<Int, String>() }

    Column(Modifier.fillMaxSize().padding(24.dp)) {
        Text("Tasks", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(16.dp))

        NoticeCard(
            "Tasks run via `claude -p` inside each worker on your subscription. It currently consumes your " +
                "interactive limits; from 2026-06-15 it draws from a separate monthly Agent SDK credit. " +
                "Workers must be signed in (Claude ready) for runs to succeed.",
            tone = NoticeTone.WARNING,
        )
        Spacer(Modifier.height(16.dp))

        // --- Broadcast ---
        SectionCard("Broadcast to all workers") {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedTextField(
                    value = prompt,
                    onValueChange = vm::setTaskPrompt,
                    label = { Text("Task prompt") },
                    placeholder = { Text("e.g. Add unit tests for the auth module and fix any failures.") },
                    singleLine = false,
                    modifier = Modifier.fillMaxWidth().height(120.dp),
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Switch(checked = commitAndPush, onCheckedChange = vm::setCommitAndPush)
                    Spacer(Modifier.width(8.dp))
                    Text(
                        "Commit and push each worker's branch after a successful run.",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    OutlinedButton(onClick = vm::assignBroadcast) { Text("Assign to all") }
                    Button(onClick = vm::runAll, enabled = !busy) { Text("Run all") }
                }
            }
        }
        Spacer(Modifier.height(16.dp))

        Text("Per-worker", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
        Spacer(Modifier.height(8.dp))

        if (fleet.isEmpty()) {
            Text(
                "No workers yet. Create the fleet from the Fleet screen first.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else {
            LazyColumn(
                verticalArrangement = Arrangement.spacedBy(12.dp),
                modifier = Modifier.fillMaxSize(),
            ) {
                items(fleet, key = { it.id.index }) { worker ->
                    val draft = perWorkerDrafts[worker.id.index] ?: (worker.assignedTask ?: "")
                    WorkerTaskRow(
                        worker = worker,
                        draft = draft,
                        busy = busy,
                        onDraftChange = { perWorkerDrafts[worker.id.index] = it },
                        onAssign = { vm.assignToWorker(worker.id, draft) },
                        onRun = { vm.runWorker(worker.id) },
                    )
                }
            }
        }
    }
}

@Composable
private fun WorkerTaskRow(
    worker: WorkerRuntime,
    draft: String,
    busy: Boolean,
    onDraftChange: (String) -> Unit,
    onAssign: () -> Unit,
    onRun: () -> Unit,
) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(worker.vmName, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.width(12.dp))
                StatusBadge(worker.status)
                Spacer(Modifier.weight(1f))
                if (worker.taskRunning) {
                    CircularProgressIndicator(Modifier.height(16.dp).width(16.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.width(8.dp))
                    Text("running", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                }
            }
            OutlinedTextField(
                value = draft,
                onValueChange = onDraftChange,
                label = { Text("Task for ${worker.id}") },
                singleLine = false,
                modifier = Modifier.fillMaxWidth(),
            )
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedButton(onClick = onAssign, enabled = draft.isNotBlank()) { Text("Assign") }
                Button(onClick = onRun, enabled = !busy && !worker.taskRunning) { Text("Run") }
            }
            StageTracker(worker.workflow)
        }
    }
}
