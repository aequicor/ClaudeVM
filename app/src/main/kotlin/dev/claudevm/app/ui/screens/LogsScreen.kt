package dev.claudevm.app.ui.screens

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.claudevm.app.ui.components.LabeledDropdown
import dev.claudevm.app.ui.components.LogPane
import dev.claudevm.app.viewmodel.FleetViewModel
import dev.claudevm.core.model.WorkerId

/**
 * Live log viewer. The selector defaults to [FleetViewModel.selectedWorker] (set when the user clicks
 * "Logs" on a worker card) and offers an "All workers" view backed by the aggregated fleet log.
 */
@Composable
fun LogsScreen(vm: FleetViewModel) {
    val fleet by vm.fleet.collectAsState()
    val fleetLog by vm.fleetLog.collectAsState()
    val selectedFromVm by vm.selectedWorker.collectAsState()

    // Re-seed local selection whenever the view model's selection changes (e.g. cross-screen nav).
    // `null` represents the aggregated "All workers" view.
    var selected by remember(selectedFromVm) { mutableStateOf<WorkerId?>(selectedFromVm) }

    val options: List<WorkerId?> = listOf<WorkerId?>(null) + fleet.map { it.id }

    Column(Modifier.fillMaxSize().padding(24.dp)) {
        Text("Logs", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(16.dp))

        LabeledDropdown<WorkerId?>(
            label = "View",
            selected = selected,
            items = options,
            itemLabel = { it?.toString() ?: "All workers" },
            onSelect = { sel ->
                selected = sel
                vm.selectWorker(sel)
            },
            modifier = Modifier.fillMaxWidth(),
        )
        Spacer(Modifier.height(12.dp))

        val current = selected
        if (current == null) {
            LogPane(fleetLog, Modifier.weight(1f).fillMaxWidth())
        } else {
            // Cache the per-worker flow so we only re-subscribe when the selection changes.
            val logFlow = remember(current) { vm.workerLog(current) }
            val log by logFlow.collectAsState()
            LogPane(log, Modifier.weight(1f).fillMaxWidth())
        }
    }
}
