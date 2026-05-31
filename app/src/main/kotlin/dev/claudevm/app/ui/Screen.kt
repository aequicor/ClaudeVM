package dev.claudevm.app.ui

/**
 * Top-level navigation destinations of the GUI. Order here is the order shown in the nav rail.
 * Kept free of Compose types so both the shell and individual screens can reference it; the shell
 * maps each entry to an icon.
 */
enum class Screen(val title: String) {
    ONBOARDING("Settings"),
    GOLDEN_IMAGE("Golden image"),
    DASHBOARD("Fleet"),
    TASKS("Tasks"),
    RESULTS("Results"),
    LOGS("Logs"),
}
