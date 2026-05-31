package dev.claudevm.app.bootstrap

import dev.claudevm.app.viewmodel.FleetViewModel
import dev.claudevm.core.backend.VmBackend
import dev.claudevm.core.backend.hyperv.HyperVBackend
import dev.claudevm.core.backend.virtualbox.VirtualBoxBackend
import dev.claudevm.core.config.ConfigStore
import dev.claudevm.core.config.TomlConfigStore
import dev.claudevm.core.fleet.FleetController
import dev.claudevm.core.fleet.FleetManager
import dev.claudevm.core.fleet.FleetWorkflows
import dev.claudevm.core.model.BackendKind
import dev.claudevm.core.model.FleetConfig
import dev.claudevm.core.workflow.DefaultWorkflowRunner
import dev.claudevm.core.workflow.WorkflowRunner
import kotlinx.coroutines.CoroutineScope
import java.nio.file.Path

/**
 * Composition root. The single place that knows about concrete implementations and wires them into a
 * [FleetViewModel]. Keeping this here means the UI and the orchestration code never reach across the
 * interface boundary directly — swap [HyperVBackend] for another [VmBackend] in one spot.
 */
object AppBootstrap {

    /** Build the app's view model with the default config store + controller factory. */
    fun createViewModel(scope: CoroutineScope): FleetViewModel {
        val configStore: ConfigStore = TomlConfigStore(defaultConfigPath())
        return FleetViewModel(
            configStore = configStore,
            controllerFactory = ::createController,
            scope = scope,
        )
    }

    /** Assemble a [FleetController] (FleetManager) for a given config: backend + workflow runner. */
    fun createController(config: FleetConfig, scope: CoroutineScope): FleetController {
        val backend: VmBackend = when (config.backend) {
            BackendKind.HYPERV -> HyperVBackend(config)
            BackendKind.VIRTUALBOX -> VirtualBoxBackend(config)
        }
        val runner: WorkflowRunner = DefaultWorkflowRunner(config.workDir)
        val workflows = FleetWorkflows(config, backend)
        return FleetManager(
            config = config,
            backend = backend,
            runner = runner,
            workflows = workflows,
            scope = scope,
        )
    }

    /** `~/.claude-vm/config.toml` — non-secret configuration (see [ConfigStore]). */
    fun defaultConfigPath(): Path =
        Path.of(System.getProperty("user.home"), ".claude-vm", "config.toml")
}
