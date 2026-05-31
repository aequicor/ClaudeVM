package dev.claudevm.app.ui.components
import androidx.compose.foundation.layout.*

import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Error
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.RadioButtonUnchecked
import androidx.compose.material.icons.filled.Remove
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.Warning
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import dev.claudevm.core.log.LogLevel
import dev.claudevm.core.log.LogLine
import dev.claudevm.core.model.CheckStatus
import dev.claudevm.core.model.VmStatus
import dev.claudevm.core.workflow.StepProgress
import dev.claudevm.core.workflow.StepStatus
import dev.claudevm.core.workflow.WorkflowProgress
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

// ---------------------------------------------------------------------------
// Shared semantic colors (kept out of the theme: these mean the same thing in
// light and dark, so a fixed hue reads more clearly than a tonal mapping).
// ---------------------------------------------------------------------------

private val Green = Color(0xFF3FA34D)
private val Amber = Color(0xFFE0A107)
private val Blue = Color(0xFF3B82F6)

private val clockFmt: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm:ss")

private fun formatClock(epochMs: Long): String =
    Instant.ofEpochMilli(epochMs).atZone(ZoneId.systemDefault()).format(clockFmt)

// ---------------------------------------------------------------------------
// SectionCard
// ---------------------------------------------------------------------------

/** A titled card used as the basic layout block on every screen. */
@Composable
fun SectionCard(
    title: String,
    modifier: Modifier = Modifier,
    trailing: (@Composable () -> Unit)? = null,
    content: @Composable () -> Unit,
) {
    Card(modifier = modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    title,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f),
                )
                if (trailing != null) trailing()
            }
            Spacer(Modifier.height(12.dp))
            content()
        }
    }
}

// ---------------------------------------------------------------------------
// LabeledTextField
// ---------------------------------------------------------------------------

@Composable
fun LabeledTextField(
    label: String,
    value: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    placeholder: String? = null,
    singleLine: Boolean = true,
    isError: Boolean = false,
    supportingText: String? = null,
    visualTransformation: androidx.compose.ui.text.input.VisualTransformation =
        androidx.compose.ui.text.input.VisualTransformation.None,
    trailingIcon: (@Composable () -> Unit)? = null,
) {
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        label = { Text(label) },
        placeholder = placeholder?.let { p -> { Text(p) } },
        singleLine = singleLine,
        isError = isError,
        visualTransformation = visualTransformation,
        trailingIcon = trailingIcon,
        supportingText = supportingText?.let { s -> { Text(s) } },
        modifier = modifier.fillMaxWidth(),
    )
}

// ---------------------------------------------------------------------------
// LabeledDropdown — anchored DropdownMenu (avoids the experimental
// ExposedDropdownMenuBox so this stays on stable Material3 API).
// ---------------------------------------------------------------------------

@Composable
fun <T> LabeledDropdown(
    label: String,
    selected: T,
    items: List<T>,
    itemLabel: (T) -> String,
    onSelect: (T) -> Unit,
    modifier: Modifier = Modifier,
    itemSubtitle: ((T) -> String?)? = null,
) {
    var expanded by remember { mutableStateOf(false) }
    Column(modifier) {
        Text(label, style = MaterialTheme.typography.labelMedium)
        Spacer(Modifier.height(4.dp))
        Box {
            OutlinedButton(onClick = { expanded = true }, modifier = Modifier.fillMaxWidth()) {
                Text(itemLabel(selected), modifier = Modifier.weight(1f), textAlign = TextAlign.Start)
                Icon(Icons.Filled.ArrowDropDown, contentDescription = "Open")
            }
            DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                items.forEach { item ->
                    DropdownMenuItem(
                        text = {
                            Column {
                                Text(itemLabel(item))
                                val sub = itemSubtitle?.invoke(item)
                                if (!sub.isNullOrBlank()) {
                                    Text(
                                        sub,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                        },
                        onClick = { onSelect(item); expanded = false },
                    )
                }
            }
        }
    }
}

// ---------------------------------------------------------------------------
// IntStepper — +/- control with hard min/max. Decrement disables at [min] and
// surfaces [helperText] (used to explain the fleet MIN_FLEET_SIZE floor).
// ---------------------------------------------------------------------------

@Composable
fun IntStepper(
    label: String,
    value: Int,
    onValueChange: (Int) -> Unit,
    min: Int,
    max: Int,
    step: Int = 1,
    helperText: String? = null,
    modifier: Modifier = Modifier,
    suffix: String? = null,
) {
    val atMin = value <= min
    val atMax = value >= max
    Column(modifier) {
        Text(label, style = MaterialTheme.typography.labelMedium)
        Spacer(Modifier.height(4.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = { onValueChange((value - step).coerceAtLeast(min)) }, enabled = !atMin) {
                Icon(Icons.Filled.Remove, contentDescription = "Decrease")
            }
            Text(
                if (suffix != null) "$value $suffix" else value.toString(),
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.widthIn(min = 72.dp),
                textAlign = TextAlign.Center,
            )
            IconButton(onClick = { onValueChange((value + step).coerceAtMost(max)) }, enabled = !atMax) {
                Icon(Icons.Filled.Add, contentDescription = "Increase")
            }
        }
        if (helperText != null && atMin) {
            Text(
                helperText,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

private fun Modifier.widthIn(min: androidx.compose.ui.unit.Dp): Modifier =
    this.then(androidx.compose.ui.Modifier.widthIn(min = min))

// ---------------------------------------------------------------------------
// StatusBadge
// ---------------------------------------------------------------------------

@Composable
fun StatusBadge(status: VmStatus, modifier: Modifier = Modifier) {
    val (color, label) = when (status) {
        VmStatus.ABSENT -> MaterialTheme.colorScheme.onSurfaceVariant to "Absent"
        VmStatus.CREATING -> Amber to "Creating"
        VmStatus.OFF -> MaterialTheme.colorScheme.onSurfaceVariant to "Off"
        VmStatus.BOOTING -> Amber to "Booting"
        VmStatus.PROVISIONING -> Blue to "Provisioning"
        VmStatus.RUNNING -> Green to "Running"
        VmStatus.STOPPING -> Amber to "Stopping"
        VmStatus.ERROR -> MaterialTheme.colorScheme.error to "Error"
        VmStatus.UNKNOWN -> MaterialTheme.colorScheme.onSurfaceVariant to "Unknown"
    }
    Surface(
        color = color.copy(alpha = 0.16f),
        contentColor = color,
        shape = RoundedCornerShape(50),
        modifier = modifier,
    ) {
        Text(
            label,
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.Medium,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
        )
    }
}

// ---------------------------------------------------------------------------
// StageTracker — renders a workflow's steps + overall progress.
// ---------------------------------------------------------------------------

@Composable
fun StageTracker(progress: WorkflowProgress?, modifier: Modifier = Modifier) {
    if (progress == null) {
        Text(
            "No workflow run yet.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = modifier,
        )
        return
    }
    Column(modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                progress.title,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.weight(1f),
            )
            Text(
                "${progress.completedCount}/${progress.total}",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Spacer(Modifier.height(6.dp))
        // progress is a () -> Float lambda in current Material3.
        LinearProgressIndicator(
            progress = { progress.fraction },
            modifier = Modifier.fillMaxWidth(),
        )
        Spacer(Modifier.height(8.dp))
        progress.steps.forEach { step -> StepRow(step) }
    }
}

@Composable
private fun StepRow(step: StepProgress) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.fillMaxWidth().padding(vertical = 3.dp),
    ) {
        Box(Modifier.size(18.dp), contentAlignment = Alignment.Center) {
            when (step.status) {
                StepStatus.PENDING ->
                    Icon(
                        Icons.Filled.RadioButtonUnchecked,
                        contentDescription = "Pending",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(16.dp),
                    )
                StepStatus.RUNNING ->
                    CircularProgressIndicator(
                        modifier = Modifier.size(16.dp),
                        strokeWidth = 2.dp,
                    )
                StepStatus.SKIPPED ->
                    Icon(
                        Icons.Filled.SkipNext,
                        contentDescription = "Skipped",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(16.dp),
                    )
                StepStatus.DONE ->
                    Icon(
                        Icons.Filled.CheckCircle,
                        contentDescription = "Done",
                        tint = Green,
                        modifier = Modifier.size(16.dp),
                    )
                StepStatus.FAILED ->
                    Icon(
                        Icons.Filled.Error,
                        contentDescription = "Failed",
                        tint = MaterialTheme.colorScheme.error,
                        modifier = Modifier.size(16.dp),
                    )
            }
        }
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Text(step.description, style = MaterialTheme.typography.bodyMedium)
            val msg = step.message
            if (!msg.isNullOrBlank()) {
                Text(
                    msg,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (step.status == StepStatus.FAILED) {
                        MaterialTheme.colorScheme.error
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                )
            }
        }
        if (step.attempts > 1) {
            Text(
                "x${step.attempts}",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

// ---------------------------------------------------------------------------
// LogPane — monospace, scrollable, auto-scrolls to the newest line.
// ---------------------------------------------------------------------------

@Composable
fun LogPane(lines: List<LogLine>, modifier: Modifier = Modifier) {
    val listState = rememberLazyListState()
    // Follow the tail as new lines arrive (the common "console" behavior).
    LaunchedEffect(lines.size) {
        if (lines.isNotEmpty()) listState.scrollToItem(lines.lastIndex)
    }
    Surface(
        color = MaterialTheme.colorScheme.surfaceVariant,
        shape = RoundedCornerShape(8.dp),
        modifier = modifier.fillMaxWidth(),
    ) {
        if (lines.isEmpty()) {
            Text(
                "No log output yet.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(12.dp),
            )
        } else {
            SelectionContainer {
                LazyColumn(state = listState, modifier = Modifier.padding(8.dp)) {
                    items(lines) { line -> LogRow(line) }
                }
            }
        }
    }
}

@Composable
private fun LogRow(line: LogLine) {
    val levelColor = when (line.level) {
        LogLevel.DEBUG -> MaterialTheme.colorScheme.onSurfaceVariant
        LogLevel.INFO -> MaterialTheme.colorScheme.onSurface
        LogLevel.WARN -> Amber
        LogLevel.ERROR -> MaterialTheme.colorScheme.error
    }
    Row(Modifier.fillMaxWidth().padding(vertical = 1.dp)) {
        Text(
            formatClock(line.timestampEpochMs),
            fontFamily = FontFamily.Monospace,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.width(8.dp))
        Text(
            "[${line.source}]",
            fontFamily = FontFamily.Monospace,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.width(8.dp))
        Text(
            line.message,
            fontFamily = FontFamily.Monospace,
            style = MaterialTheme.typography.bodySmall,
            color = levelColor,
            modifier = Modifier.weight(1f),
        )
    }
}

// ---------------------------------------------------------------------------
// ConfirmDialog — used to gate every destructive action.
// ---------------------------------------------------------------------------

@Composable
fun ConfirmDialog(
    title: String,
    text: String,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
    confirmLabel: String = "Confirm",
    dismissLabel: String = "Cancel",
    destructive: Boolean = true,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = { Text(text) },
        confirmButton = {
            TextButton(onClick = { onConfirm(); onDismiss() }) {
                Text(
                    confirmLabel,
                    color = if (destructive) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                )
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(dismissLabel) } },
    )
}

// ---------------------------------------------------------------------------
// Notice cards — used heavily to surface the auth/ToS reality and warnings.
// ---------------------------------------------------------------------------

enum class NoticeTone { INFO, WARNING }

@Composable
fun NoticeCard(text: String, tone: NoticeTone = NoticeTone.INFO, modifier: Modifier = Modifier) {
    val color = if (tone == NoticeTone.WARNING) Amber else Blue
    Surface(
        color = color.copy(alpha = 0.12f),
        contentColor = MaterialTheme.colorScheme.onSurface,
        shape = RoundedCornerShape(8.dp),
        modifier = modifier.fillMaxWidth(),
    ) {
        Row(Modifier.padding(12.dp)) {
            Icon(
                if (tone == NoticeTone.WARNING) Icons.Filled.Warning else Icons.Filled.Info,
                contentDescription = null,
                tint = color,
                modifier = Modifier.size(20.dp),
            )
            Spacer(Modifier.width(10.dp))
            Text(text, style = MaterialTheme.typography.bodyMedium)
        }
    }
}

/** A single check result (preflight) rendered with its [CheckStatus] color. */
@Composable
fun CheckRow(
    title: String,
    status: CheckStatus,
    detail: String,
    remediation: String?,
    modifier: Modifier = Modifier,
) {
    val color = when (status) {
        CheckStatus.PASS -> Green
        CheckStatus.WARN -> Amber
        CheckStatus.FAIL -> MaterialTheme.colorScheme.error
        CheckStatus.INFO -> Blue
    }
    Surface(
        color = color.copy(alpha = 0.10f),
        shape = RoundedCornerShape(8.dp),
        modifier = modifier.fillMaxWidth(),
    ) {
        Row(Modifier.padding(12.dp), verticalAlignment = Alignment.Top) {
            Surface(color = color, shape = RoundedCornerShape(50)) {
                Text(
                    status.name,
                    color = Color.White,
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                )
            }
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (!remediation.isNullOrBlank()) {
                    Spacer(Modifier.height(2.dp))
                    Text(
                        "Fix: $remediation",
                        style = MaterialTheme.typography.bodySmall,
                        color = color,
                    )
                }
            }
        }
    }
}

/** A simple checklist line with a leading check/empty icon — for manual handoff steps. */
@Composable
fun ChecklistItem(done: Boolean, text: String, modifier: Modifier = Modifier) {
    Row(modifier.fillMaxWidth().padding(vertical = 3.dp), verticalAlignment = Alignment.Top) {
        Icon(
            if (done) Icons.Filled.CheckCircle else Icons.Filled.RadioButtonUnchecked,
            contentDescription = null,
            tint = if (done) Green else MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(18.dp),
        )
        Spacer(Modifier.width(10.dp))
        Text(text, style = MaterialTheme.typography.bodyMedium)
    }
}

/** Reserved spacer for log-heavy panes so they get a sane minimum height. */
@Composable
fun MinHeightBox(content: @Composable () -> Unit) {
    Box(Modifier.heightIn(min = 160.dp)) { content() }
}
