package dev.claudevm.core.config

import com.akuleshov7.ktoml.file.TomlFileReader
import com.akuleshov7.ktoml.file.TomlFileWriter
import dev.claudevm.core.model.BackendKind
import dev.claudevm.core.model.FleetConfig
import dev.claudevm.core.model.NetworkMode
import dev.claudevm.core.model.ResourceSpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.exists
import kotlin.io.path.pathString

/**
 * TOML-backed [ConfigStore] using ktoml (com.akuleshov7) — see config.toml.
 *
 * SECURITY: this store persists ONLY non-secret configuration. The guest admin password, GH_TOKEN,
 * and any Claude subscription / OAuth tokens are NEVER serialized here — they live in memory
 * ([dev.claudevm.core.backend.GuestCredentials]) or the process environment (GH_TOKEN). The DTO
 * below has no field for any secret, so nothing sensitive can reach disk even by accident.
 *
 * Path handling: [FleetConfig] uses [Path]s, but ktoml/serialization wants primitives, so the private
 * [FleetConfigDto] mirrors the config with [String] paths and enums as their `name`. Paths are stored
 * VERBATIM (platform string form) so a Windows path like "C:\\ClaudeVM\\golden.vhdx" round-trips
 * exactly and is never rewritten by the dev host's OS. Nested [ResourceSpec] is flattened.
 */
class TomlConfigStore(private val file: Path) : ConfigStore {

    /**
     * Private serialization DTO mirroring the NON-secret fields of [FleetConfig]. Kept private so it
     * never leaks into the public API; the only contract is [FleetConfig]. Defaults mirror
     * [FleetConfig]'s own defaults so a hand-edited file may omit optional keys.
     */
    @Serializable
    private data class FleetConfigDto(
        val backend: String = BackendKind.HYPERV.name,
        // Empty string == "no ISO" (TOML has no null literal; avoids ktoml null-handling quirks).
        val windowsIsoPath: String = "",
        val goldenVhdxPath: String,
        val projectRepoUrl: String,
        val baseBranch: String = "main",
        val branchPrefix: String = "fleet/worker-",
        val fleetSize: Int,
        // Flattened ResourceSpec.
        val cpuCores: Int = ResourceSpec.DEFAULT.cpuCores,
        val memoryMb: Long = ResourceSpec.DEFAULT.memoryMb,
        val diskGb: Int = ResourceSpec.DEFAULT.diskGb,
        val network: String = NetworkMode.NAT.name,
        val workDir: String,
        val vmNamePrefix: String = "claude-fleet-w",
        val switchName: String = "ClaudeVM-NAT",
    )

    override fun path(): Path = file

    override suspend fun load(): FleetConfig? = withContext(Dispatchers.IO) {
        // Return null when the file is missing or unreadable rather than throwing: a fresh install
        // simply has no config yet (-> onboarding), and a corrupt/locked file should degrade to "use
        // defaults" instead of crashing the app on startup.
        if (!file.exists()) return@withContext null
        try {
            TomlFileReader()
                .decodeFromFile(FleetConfigDto.serializer(), file.pathString)
                .toConfig()
        } catch (_: Exception) {
            null
        }
    }

    override suspend fun save(config: FleetConfig): Unit = withContext(Dispatchers.IO) {
        // Create parent directories so the very first save into a brand-new workDir succeeds.
        file.parent?.let { Files.createDirectories(it) }
        TomlFileWriter().encodeToFile(FleetConfigDto.serializer(), config.toDto(), file.pathString)
    }

    private fun FleetConfigDto.toConfig(): FleetConfig = FleetConfig(
        // Enums may be absent/garbage in a hand-edited file; fall back to sane defaults.
        backend = runCatching { BackendKind.valueOf(backend) }.getOrDefault(BackendKind.HYPERV),
        windowsIsoPath = windowsIsoPath.ifBlank { null }?.let { Path.of(it) },
        goldenVhdxPath = Path.of(goldenVhdxPath),
        projectRepoUrl = projectRepoUrl,
        baseBranch = baseBranch,
        branchPrefix = branchPrefix,
        fleetSize = fleetSize,
        perWorker = ResourceSpec(cpuCores = cpuCores, memoryMb = memoryMb, diskGb = diskGb),
        network = runCatching { NetworkMode.valueOf(network) }.getOrDefault(NetworkMode.NAT),
        workDir = Path.of(workDir),
        vmNamePrefix = vmNamePrefix,
        switchName = switchName,
    )

    private fun FleetConfig.toDto(): FleetConfigDto = FleetConfigDto(
        backend = backend.name,
        windowsIsoPath = windowsIsoPath?.pathString ?: "",
        goldenVhdxPath = goldenVhdxPath.pathString,
        projectRepoUrl = projectRepoUrl,
        baseBranch = baseBranch,
        branchPrefix = branchPrefix,
        fleetSize = fleetSize,
        cpuCores = perWorker.cpuCores,
        memoryMb = perWorker.memoryMb,
        diskGb = perWorker.diskGb,
        network = network.name,
        workDir = workDir.pathString,
        vmNamePrefix = vmNamePrefix,
        switchName = switchName,
    )
}
