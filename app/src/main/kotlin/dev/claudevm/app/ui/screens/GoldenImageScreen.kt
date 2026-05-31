package dev.claudevm.app.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import dev.claudevm.app.ui.components.ChecklistItem
import dev.claudevm.app.ui.components.LabeledTextField
import dev.claudevm.app.ui.components.NoticeCard
import dev.claudevm.app.ui.components.NoticeTone
import dev.claudevm.app.ui.components.SectionCard
import dev.claudevm.app.ui.components.StageTracker
import dev.claudevm.app.viewmodel.FleetViewModel
import dev.claudevm.core.backend.GuestCredentials
import dev.claudevm.core.model.GoldenImageStatus

/**
 * Build/update the golden parent disk and capture the (in-memory) sandbox guest credentials.
 *
 * Several steps here are MANUAL by design (Windows install/activation, Claude logins, the computer-use
 * toggle). We do not automate around them — the workflow's `isSatisfied` probes detect completion; this
 * screen just tells the human exactly what to do inside the VM.
 */
@Composable
fun GoldenImageScreen(vm: FleetViewModel) {
    val golden by vm.goldenImage.collectAsState()
    val credsSet by vm.guestCredentialsSet.collectAsState()
    val busy by vm.busy.collectAsState()

    var username by remember { mutableStateOf(GuestCredentials.DEFAULT_USERNAME) }
    var password by remember { mutableStateOf("") }
    var passwordVisible by remember { mutableStateOf(false) }

    val (statusLabel, statusColor) = when (golden.status) {
        GoldenImageStatus.ABSENT -> "Not built yet" to MaterialTheme.colorScheme.onSurfaceVariant
        GoldenImageStatus.BUILDING -> "Building..." to Color(0xFFE0A107)
        GoldenImageStatus.READY -> "Ready" to Color(0xFF3FA34D)
        GoldenImageStatus.ERROR -> "Error" to MaterialTheme.colorScheme.error
    }

    Column(
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Text("Golden image", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)

        // --- Guest credentials (in-memory sandbox account) ---
        SectionCard("Sandbox guest credentials") {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                NoticeCard(
                    "This is the VM's throwaway local-admin account used only for guest exec (PowerShell Direct). " +
                        "It is NOT a Claude or GitHub credential. It is held in memory only and never logged or saved.",
                )
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    LabeledTextField(
                        label = "Username",
                        value = username,
                        onValueChange = { username = it },
                        modifier = Modifier.weight(1f),
                    )
                    LabeledTextField(
                        label = "Password",
                        value = password,
                        onValueChange = { password = it },
                        modifier = Modifier.weight(1f),
                        visualTransformation = if (passwordVisible) {
                            VisualTransformation.None
                        } else {
                            PasswordVisualTransformation()
                        },
                        trailingIcon = {
                            IconButton(onClick = { passwordVisible = !passwordVisible }) {
                                Icon(
                                    if (passwordVisible) Icons.Filled.VisibilityOff else Icons.Filled.Visibility,
                                    contentDescription = if (passwordVisible) "Hide" else "Show",
                                )
                            }
                        },
                    )
                }
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Button(
                        onClick = { vm.setGuestCredentials(username, password) },
                        enabled = password.isNotBlank(),
                    ) { Text("Set credentials") }
                    Text(
                        if (credsSet) "Credentials set (in memory)." else "Required before provisioning or running tasks.",
                        style = MaterialTheme.typography.bodySmall,
                        color = if (credsSet) Color(0xFF3FA34D) else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }

        // --- Build + progress ---
        SectionCard(
            title = "Base image",
            trailing = {
                Text(statusLabel, color = statusColor, fontWeight = FontWeight.Medium)
            },
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Button(onClick = vm::buildGoldenImage, enabled = !busy) {
                        Text(if (golden.status == GoldenImageStatus.READY) "Update base image" else "Build base image")
                    }
                    val path = golden.vhdxPath
                    if (path != null) {
                        Text(
                            path.toString(),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                val msg = golden.message
                if (!msg.isNullOrBlank()) {
                    Text(msg, style = MaterialTheme.typography.bodyMedium, color = statusColor)
                }
                StageTracker(golden.progress)
            }
        }

        // --- Manual handoffs ---
        SectionCard("Manual steps (done by hand inside the VM)") {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    "The build pauses for these. The workflow detects completion via cheap probes; it will not " +
                        "automate around them. Connect with RDP, complete each, then re-run the build to continue.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(6.dp))
                ChecklistItem(done = false, text = "Install and activate Windows in the golden VM.")
                ChecklistItem(done = false, text = "Sign into Claude Desktop (your claude.ai subscription).")
                ChecklistItem(done = false, text = "Sign into Claude Code (claude login) in a terminal.")
                ChecklistItem(
                    done = false,
                    text = "Enable computer-use: Claude Desktop -> Settings -> General -> Desktop app.",
                )
                Spacer(Modifier.height(6.dp))
                NoticeCard(
                    "ClaudeVM never performs these logins for you and never reads the resulting tokens. " +
                        "Each worker is created from this image, so logging in once here seeds the fleet's baseline.",
                    tone = NoticeTone.WARNING,
                )
            }
        }
        Spacer(Modifier.height(24.dp))
    }
}
