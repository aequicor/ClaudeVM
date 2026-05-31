package dev.claudevm.app.viewmodel

import dev.claudevm.app.ui.Screen
import dev.claudevm.core.backend.GuestCredentials
import dev.claudevm.core.config.ConfigStore
import dev.claudevm.core.fleet.FleetController
import dev.claudevm.core.log.LogLine
import dev.claudevm.core.model.BackendKind
import dev.claudevm.core.model.FleetConfig
import dev.claudevm.core.model.GoldenImageState
import dev.claudevm.core.model.NetworkMode
import dev.claudevm.core.model.PreflightReport
import dev.claudevm.core.model.ResourceSpec
import dev.claudevm.core.model.TaskAssignment
import dev.claudevm.core.model.TaskTarget
import dev.claudevm.core.model.WorkerId
import dev.claudevm.core.model.WorkerRuntime
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.nio.file.Path

/**
 * Editable, string-backed mirror of [FleetConfig] for the onboarding form. Text fields bind to
 * strings; [validate] produces user-facing errors; [toConfig] builds the validated domain object.
 */
data class ConfigDraft(
    val backend: BackendKind = BackendKind.HYPERV,
    val windowsIsoPath: String = "",
    val goldenVhdxPath: String = "",
    val projectRepoUrl: String = "",
    val baseBranch: String = "main",
    val branchPrefix: String = "fleet/worker-",
    val fleetSize: Int = FleetConfig.MIN_FLEET_SIZE,
    val cpuCores: Int = ResourceSpec.DEFAULT.cpuCores,
    val memoryMb: Long = ResourceSpec.DEFAULT.memoryMb,
    val diskGb: Int = ResourceSpec.DEFAULT.diskGb,
    val network: NetworkMode = NetworkMode.NAT,
    val workDir: String = defaultWorkDir(),
    val switchName: String = "ClaudeVM-NAT",
) {
    fun validate(): List<String> {
        val errs = mutableListOf<String>()
        if (projectRepoUrl.isBlank()) errs += "Project repository URL is required."
        if (goldenVhdxPath.isBlank()) errs += "Golden VHDX path is required."
        if (workDir.isBlank()) errs += "Work directory is required."
        if (fleetSize < FleetConfig.MIN_FLEET_SIZE) {
            errs += "Fleet size must be at least ${FleetConfig.MIN_FLEET_SIZE} (this is a fleet tool)."
        }
        if (fleetSize > FleetConfig.MAX_FLEET_SIZE) errs += "Fleet size must be at most ${FleetConfig.MAX_FLEET_SIZE}."
        if (cpuCores < 1) errs += "CPU cores per worker must be at least 1."
        if (memoryMb < 2048) errs += "Memory per worker must be at least 2048 MB for a usable Windows desktop."
        if (diskGb < 40) errs += "Disk per worker must be at least 40 GB."
        return errs
    }

    /** Build a [FleetConfig]. Caller should [validate] first. */
    fun toConfig(): FleetConfig = FleetConfig(
        backend = backend,
        windowsIsoPath = windowsIsoPath.ifBlank { null }?.let { Path.of(it) },
        goldenVhdxPath = Path.of(goldenVhdxPath),
        projectRepoUrl = projectRepoUrl.trim(),
        baseBranch = baseBranch.ifBlank { "main" },
        branchPrefix = branchPrefix.ifBlank { "fleet/worker-" },
        fleetSize = fleetSize.coerceIn(FleetConfig.MIN_FLEET_SIZE, FleetConfig.MAX_FLEET_SIZE),
        perWorker = ResourceSpec(cpuCores, memoryMb, diskGb),
        network = network,
        workDir = Path.of(workDir),
        switchName = switchName.ifBlank { "ClaudeVM-NAT" },
    )

    companion object {
        fun from(config: FleetConfig): ConfigDraft = ConfigDraft(
            backend = config.backend,
            windowsIsoPath = config.windowsIsoPath?.toString() ?: "",
            goldenVhdxPath = config.goldenVhdxPath.toString(),
            projectRepoUrl = config.projectRepoUrl,
            baseBranch = config.baseBranch,
            branchPrefix = config.branchPrefix,
            fleetSize = config.fleetSize,
            cpuCores = config.perWorker.cpuCores,
            memoryMb = config.perWorker.memoryMb,
            diskGb = config.perWorker.diskGb,
            network = config.network,
            workDir = config.workDir.toString(),
            switchName = config.switchName,
        )

        private fun defaultWorkDir(): String =
            Path.of(System.getProperty("user.home"), ".claude-vm").toString()
    }
}

/**
 * Single source of UI state. Compose screens observe its [StateFlow]s and call its action methods;
 * it forwards to a [FleetController] (created from [ConfigStore] + [controllerFactory]) and mirrors
 * the controller's reactive state. No business logic lives here — only presentation glue + wiring.
 *
 * [scope] should be a UI-tied scope (Dispatchers.Swing/Main). Long work runs inside the controller,
 * which switches to IO internally, so launching on the UI scope here is safe.
 */
class FleetViewModel(
    private val configStore: ConfigStore,
    private val controllerFactory: (FleetConfig, CoroutineScope) -> FleetController,
    private val scope: CoroutineScope,
) {
    // --- Navigation ---
    private val _screen = MutableStateFlow(Screen.ONBOARDING)
    val screen: StateFlow<Screen> = _screen.asStateFlow()

    // --- Config + onboarding draft ---
    private val _config = MutableStateFlow<FleetConfig?>(null)
    val config: StateFlow<FleetConfig?> = _config.asStateFlow()
    private val _draft = MutableStateFlow(ConfigDraft())
    val draft: StateFlow<ConfigDraft> = _draft.asStateFlow()
    private val _configErrors = MutableStateFlow<List<String>>(emptyList())
    val configErrors: StateFlow<List<String>> = _configErrors.asStateFlow()

    // --- Controller-mirrored state ---
    private val _fleet = MutableStateFlow<List<WorkerRuntime>>(emptyList())
    val fleet: StateFlow<List<WorkerRuntime>> = _fleet.asStateFlow()
    private val _goldenImage = MutableStateFlow(GoldenImageState())
    val goldenImage: StateFlow<GoldenImageState> = _goldenImage.asStateFlow()
    private val _fleetLog = MutableStateFlow<List<LogLine>>(emptyList())
    val fleetLog: StateFlow<List<LogLine>> = _fleetLog.asStateFlow()

    // --- Preflight ---
    private val _preflight = MutableStateFlow<PreflightReport?>(null)
    val preflight: StateFlow<PreflightReport?> = _preflight.asStateFlow()
    private val _preflightRunning = MutableStateFlow(false)
    val preflightRunning: StateFlow<Boolean> = _preflightRunning.asStateFlow()

    // --- Selection + task drafting ---
    private val _selectedWorker = MutableStateFlow<WorkerId?>(null)
    val selectedWorker: StateFlow<WorkerId?> = _selectedWorker.asStateFlow()
    private val _taskPrompt = MutableStateFlow("")
    val taskPrompt: StateFlow<String> = _taskPrompt.asStateFlow()
    private val _commitAndPush = MutableStateFlow(true)
    val commitAndPush: StateFlow<Boolean> = _commitAndPush.asStateFlow()

    // --- Guest credentials (in-memory only) ---
    private val _guestCredentialsSet = MutableStateFlow(false)
    val guestCredentialsSet: StateFlow<Boolean> = _guestCredentialsSet.asStateFlow()

    // --- Transient UI signals ---
    private val _busy = MutableStateFlow(false)
    val busy: StateFlow<Boolean> = _busy.asStateFlow()
    private val _message = MutableStateFlow<String?>(null)
    val message: StateFlow<String?> = _message.asStateFlow()

    private var controller: FleetController? = null
    private val mirrorJobs = mutableListOf<Job>()
    private val emptyLog = MutableStateFlow<List<LogLine>>(emptyList())

    init {
        scope.launch { loadInitialConfig() }
    }

    private suspend fun loadInitialConfig() {
        val saved = runCatching { configStore.load() }.getOrNull() ?: return
        _config.value = saved
        _draft.value = ConfigDraft.from(saved)
        attachController(saved)
        _screen.value = Screen.DASHBOARD
    }

    // ---------------- Navigation / draft ----------------

    fun navigate(screen: Screen) { _screen.value = screen }
    fun updateDraft(transform: (ConfigDraft) -> ConfigDraft) { _draft.value = transform(_draft.value) }
    fun setTaskPrompt(text: String) { _taskPrompt.value = text }
    fun setCommitAndPush(value: Boolean) { _commitAndPush.value = value }
    fun selectWorker(id: WorkerId?) { _selectedWorker.value = id }
    fun consumeMessage() { _message.value = null }

    // ---------------- Config lifecycle ----------------

    fun runPreflight() {
        if (_preflightRunning.value) return
        scope.launch {
            _preflightRunning.value = true
            try {
                val cfg = _config.value ?: runCatching { _draft.value.toConfig() }.getOrNull()
                if (cfg == null) {
                    _configErrors.value = _draft.value.validate()
                    _message.value = "Fix the configuration before running preflight."
                    return@launch
                }
                val transient = controller == null
                val ctrl = controller ?: controllerFactory(cfg, scope)
                _preflight.value = ctrl.preflight()
                if (transient) ctrl.close()
            } catch (t: Throwable) {
                _message.value = "Preflight failed: ${t.message}"
            } finally {
                _preflightRunning.value = false
            }
        }
    }

    /** Validate + persist the draft, create the controller, and move on to the golden-image screen. */
    fun applyConfig() {
        val errs = _draft.value.validate()
        _configErrors.value = errs
        if (errs.isNotEmpty()) {
            _message.value = "Fix ${errs.size} configuration issue(s)."
            return
        }
        val cfg = _draft.value.toConfig()
        scope.launch {
            runCatching { configStore.save(cfg) }
                .onFailure { _message.value = "Could not save config: ${it.message}" }
            _config.value = cfg
            attachController(cfg)
            _screen.value = Screen.GOLDEN_IMAGE
        }
    }

    private fun attachController(cfg: FleetConfig) {
        detachController()
        val ctrl = controllerFactory(cfg, scope)
        controller = ctrl
        mirrorJobs += scope.launch { ctrl.fleet.collect { _fleet.value = it } }
        mirrorJobs += scope.launch { ctrl.goldenImage.collect { _goldenImage.value = it } }
        mirrorJobs += scope.launch { ctrl.fleetLog.collect { _fleetLog.value = it } }
    }

    private fun detachController() {
        mirrorJobs.forEach { it.cancel() }
        mirrorJobs.clear()
        controller?.close()
        controller = null
        _fleet.value = emptyList()
        _goldenImage.value = GoldenImageState()
        _fleetLog.value = emptyList()
    }

    // ---------------- Guest credentials ----------------

    fun setGuestCredentials(username: String, password: String) {
        val ctrl = controller ?: run { _message.value = "Apply the configuration first."; return }
        ctrl.setGuestCredentials(
            GuestCredentials(username.ifBlank { GuestCredentials.DEFAULT_USERNAME }, password),
        )
        _guestCredentialsSet.value = password.isNotBlank()
    }

    // ---------------- Operations ----------------

    private fun withController(action: suspend (FleetController) -> Unit) {
        val ctrl = controller ?: run { _message.value = "Apply the configuration first."; return }
        scope.launch {
            _busy.value = true
            try {
                action(ctrl)
            } catch (t: Throwable) {
                _message.value = t.message ?: "Operation failed."
            } finally {
                _busy.value = false
            }
        }
    }

    fun buildGoldenImage() = withController { it.buildGoldenImage() }
    fun createFleet() = withController { it.createFleet() }
    fun scale(newSize: Int) = withController { it.scale(newSize) }

    fun startAll() = withController { it.startAll() }
    fun stopAll() = withController { it.stopAll() }
    fun destroyAll() = withController { it.destroyAll() }

    fun startWorker(id: WorkerId) = withController { it.startWorker(id) }
    fun stopWorker(id: WorkerId) = withController { it.stopWorker(id) }
    fun restartWorker(id: WorkerId) = withController { it.restartWorker(id) }
    fun destroyWorker(id: WorkerId) = withController { it.destroyWorker(id) }

    fun checkpoint(id: WorkerId, name: String) = withController { it.checkpoint(id, name) }
    fun restoreCheckpoint(id: WorkerId, name: String) = withController { it.restoreCheckpoint(id, name) }

    fun openRdp(id: WorkerId) = withController { it.openRdp(id) }
    fun refresh() = withController { it.refresh() }

    fun setClaudeReady(id: WorkerId, ready: Boolean) {
        controller?.setClaudeReady(id, ready)
    }

    // --- Tasks ---

    /** Assign the current broadcast prompt to all workers (does not run it yet). */
    fun assignBroadcast() {
        val ctrl = controller ?: run { _message.value = "Apply the configuration first."; return }
        ctrl.assignTask(TaskAssignment(TaskTarget.All, _taskPrompt.value, _commitAndPush.value))
        _message.value = "Assigned task to all workers."
    }

    fun assignToWorker(id: WorkerId, prompt: String) {
        val ctrl = controller ?: run { _message.value = "Apply the configuration first."; return }
        ctrl.assignTask(TaskAssignment(TaskTarget.Single(id), prompt, _commitAndPush.value))
    }

    fun runAll() = withController { it.runTask(TaskTarget.All) }
    fun runWorker(id: WorkerId) = withController { it.runTask(TaskTarget.Single(id)) }

    /** Live log for a worker, or an empty flow if no controller yet. */
    fun workerLog(id: WorkerId): StateFlow<List<LogLine>> =
        controller?.workerLog(id) ?: emptyLog.asStateFlow()

    /** Release resources on app shutdown. */
    fun dispose() = detachController()
}
