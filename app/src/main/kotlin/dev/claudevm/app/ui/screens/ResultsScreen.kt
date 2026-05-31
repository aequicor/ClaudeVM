package dev.claudevm.app.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Card
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.claudevm.app.ui.components.NoticeCard
import dev.claudevm.app.viewmodel.FleetViewModel
import dev.claudevm.core.model.WorkerRuntime
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

private val Green = Color(0xFF3FA34D)
private val tsFmt: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")

private fun formatTimestamp(epochSec: Long): String =
    Instant.ofEpochSecond(epochSec).atZone(ZoneId.systemDefault()).format(tsFmt)

/**
 * Per-worker results: branch + the latest commit on it + whether it was pushed + a clickable-looking
 * compare URL the user can copy to review/merge. ClaudeVM never opens or merges PRs for the user.
 */
@Composable
fun ResultsScreen(vm: FleetViewModel) {
    val fleet by vm.fleet.collectAsState()

    Column(Modifier.fillMaxSize().padding(24.dp)) {
        Text("Results", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(16.dp))

        NoticeCard(
            "Each worker commits to its own branch. Use the compare URL to open a pull request and review/merge " +
                "yourself — ClaudeVM does not merge for you.",
        )
        Spacer(Modifier.height(16.dp))

        if (fleet.isEmpty()) {
            Text(
                "No workers yet.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            return@Column
        }

        Card(Modifier.fillMaxWidth().weight(1f)) {
            Column(Modifier.padding(16.dp)) {
                HeaderRow()
                HorizontalDivider(Modifier.padding(vertical = 8.dp))
                LazyColumn(verticalArrangement = Arrangement.spacedBy(0.dp)) {
                    items(fleet, key = { it.id.index }) { worker ->
                        ResultRow(worker)
                        HorizontalDivider(Modifier.padding(vertical = 8.dp))
                    }
                }
            }
        }
    }
}

@Composable
private fun HeaderRow() {
    Row(Modifier.fillMaxWidth()) {
        HeaderCell("Worker", 0.9f)
        HeaderCell("Branch", 1.4f)
        HeaderCell("Last commit", 2.4f)
        HeaderCell("Author", 1.1f)
        HeaderCell("Time", 1.3f)
        HeaderCell("Pushed", 0.8f)
    }
}

@Composable
private fun androidx.compose.foundation.layout.RowScope.HeaderCell(text: String, weight: Float) {
    Text(
        text,
        style = MaterialTheme.typography.labelMedium,
        fontWeight = FontWeight.SemiBold,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.weight(weight),
    )
}

@Composable
private fun ResultRow(worker: WorkerRuntime) {
    val commit = worker.lastCommit
    Column(Modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Cell(worker.vmName, 0.9f)
            Cell(worker.branch, 1.4f, monospace = true)
            if (commit != null) {
                Cell("${commit.shortHash}  ${commit.message}", 2.4f)
                Cell(commit.author, 1.1f)
                Cell(formatTimestamp(commit.timestampEpochSec), 1.3f)
                Box1(0.8f) {
                    if (commit.pushed) PushedChip(true) else PushedChip(false)
                }
            } else {
                Cell("no commits yet", 2.4f, muted = true)
                Cell("-", 1.1f, muted = true)
                Cell("-", 1.3f, muted = true)
                Cell("-", 0.8f, muted = true)
            }
        }
        // Compare URL on its own selectable line so the full link can be copied.
        val url = commit?.compareUrl
        if (!url.isNullOrBlank()) {
            Spacer(Modifier.height(4.dp))
            SelectionContainer {
                Text(
                    url,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary,
                    textDecoration = TextDecoration.Underline,
                    fontFamily = FontFamily.Monospace,
                )
            }
        }
    }
}

@Composable
private fun androidx.compose.foundation.layout.RowScope.Cell(
    text: String,
    weight: Float,
    monospace: Boolean = false,
    muted: Boolean = false,
) {
    Text(
        text,
        style = MaterialTheme.typography.bodyMedium,
        fontFamily = if (monospace) FontFamily.Monospace else FontFamily.Default,
        color = if (muted) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = Modifier.weight(weight).padding(end = 8.dp),
    )
}

@Composable
private fun androidx.compose.foundation.layout.RowScope.Box1(weight: Float, content: @Composable () -> Unit) {
    Row(Modifier.weight(weight)) { content() }
}

@Composable
private fun PushedChip(pushed: Boolean) {
    val color = if (pushed) Green else MaterialTheme.colorScheme.onSurfaceVariant
    Surface(color = color.copy(alpha = 0.16f), contentColor = color, shape = RoundedCornerShape(50)) {
        Text(
            if (pushed) "pushed" else "local",
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.Medium,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 3.dp),
        )
    }
}
