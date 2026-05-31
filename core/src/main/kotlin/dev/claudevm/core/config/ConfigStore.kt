package dev.claudevm.core.config

import dev.claudevm.core.model.FleetConfig
import java.nio.file.Path

/**
 * Persists the [FleetConfig] the user builds in onboarding. The concrete store (TOML via ktoml, with
 * JSON as a fallback) lives in the implementation; the GUI only sees this interface.
 *
 * SECURITY: this persists NON-secret configuration only (paths, repo URL, sizes). Tokens/passwords
 * (GH_TOKEN, guest admin password, Claude logins) are NEVER written here — they come from the
 * environment or masked runtime input. See README "Secrets".
 */
interface ConfigStore {
    /** Load the saved config, or null if none exists yet (first run -> onboarding). */
    suspend fun load(): FleetConfig?

    suspend fun save(config: FleetConfig)

    /** Where the config file lives (shown in the UI). */
    fun path(): Path
}
