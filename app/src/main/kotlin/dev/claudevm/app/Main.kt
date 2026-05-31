package dev.claudevm.app

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import dev.claudevm.app.bootstrap.AppBootstrap
import dev.claudevm.app.theme.ClaudeVmTheme
import dev.claudevm.app.ui.AppRoot
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.swing.Swing

/**
 * Desktop entry point. ClaudeVM is GUI-only (no CLI): this single [application] window IS the product.
 */
fun main() = application {
    Window(
        onCloseRequest = ::exitApplication,
        title = "ClaudeVM",
        state = rememberWindowState(width = 1280.dp, height = 860.dp),
    ) {
        App()
    }
}

@Composable
fun App() {
    // App-lifetime scope on the Swing/AWT UI thread (Compose Desktop runs there). SupervisorJob so one
    // failed operation does not tear down the whole UI scope.
    val scope = remember { CoroutineScope(SupervisorJob() + Dispatchers.Swing) }
    val vm = remember { AppBootstrap.createViewModel(scope) }

    ClaudeVmTheme {
        AppRoot(vm)
    }

    // Release controller/background resources and cancel the scope when the window goes away.
    DisposableEffect(Unit) {
        onDispose {
            vm.dispose()
            scope.cancel()
        }
    }
}
