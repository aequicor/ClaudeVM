package dev.claudevm.app.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Article
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.CompareArrows
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.ViewModule
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import dev.claudevm.app.ui.screens.DashboardScreen
import dev.claudevm.app.ui.screens.GoldenImageScreen
import dev.claudevm.app.ui.screens.LogsScreen
import dev.claudevm.app.ui.screens.OnboardingScreen
import dev.claudevm.app.ui.screens.ResultsScreen
import dev.claudevm.app.ui.screens.TasksScreen
import dev.claudevm.app.viewmodel.FleetViewModel

/**
 * App shell: a [NavigationRail] of every [Screen] beside the active screen's content. A global busy
 * bar and a snackbar (fed by [FleetViewModel.message]) live here so every screen shares them.
 */
@Composable
fun AppRoot(vm: FleetViewModel) {
    val screen by vm.screen.collectAsState()
    val busy by vm.busy.collectAsState()
    val message by vm.message.collectAsState()

    val snackbarHostState = remember { SnackbarHostState() }

    // Surface one-shot messages, then clear them so the same text can show again later.
    LaunchedEffect(message) {
        val m = message
        if (m != null) {
            snackbarHostState.showSnackbar(m)
            vm.consumeMessage()
        }
    }

    Scaffold(snackbarHost = { SnackbarHost(snackbarHostState) }) { padding ->
        Row(Modifier.fillMaxSize().padding(padding)) {
            NavigationRail {
                Screen.entries.forEach { s ->
                    NavigationRailItem(
                        selected = screen == s,
                        onClick = { vm.navigate(s) },
                        icon = { Icon(iconFor(s), contentDescription = s.title) },
                        label = { Text(s.title) },
                    )
                }
            }

            Box(Modifier.weight(1f).fillMaxSize()) {
                when (screen) {
                    Screen.ONBOARDING -> OnboardingScreen(vm)
                    Screen.GOLDEN_IMAGE -> GoldenImageScreen(vm)
                    Screen.DASHBOARD -> DashboardScreen(vm)
                    Screen.TASKS -> TasksScreen(vm)
                    Screen.RESULTS -> ResultsScreen(vm)
                    Screen.LOGS -> LogsScreen(vm)
                }
                // Global indeterminate busy bar pinned to the top of the content area.
                if (busy) {
                    LinearProgressIndicator(Modifier.fillMaxWidth().align(Alignment.TopCenter))
                }
            }
        }
    }
}

private fun iconFor(screen: Screen): ImageVector = when (screen) {
    Screen.ONBOARDING -> Icons.Filled.Settings
    Screen.GOLDEN_IMAGE -> Icons.Filled.Build
    Screen.DASHBOARD -> Icons.Filled.ViewModule
    Screen.TASKS -> Icons.Filled.PlayArrow
    Screen.RESULTS -> Icons.Filled.CompareArrows
    Screen.LOGS -> Icons.Filled.Article
}
