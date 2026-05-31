// Settings file — entry point of the Gradle build. Declares plugin/dependency repositories
// and the subprojects that make up ClaudeVM.
//
// Module layout (per spec — NO :cli module):
//   :core  — orchestration: VmBackend (Hyper-V), FleetManager, WorkflowRunner, provisioning, config
//   :app   — Compose Multiplatform for Desktop GUI (the ONLY entry point)

pluginManagement {
    repositories {
        gradlePluginPortal()
        mavenCentral()
        google()
        // JetBrains Space repo hosts the Compose Multiplatform Gradle plugin / dev builds.
        maven("https://maven.pkg.jetbrains.space/public/p/compose/dev")
    }
}

dependencyResolutionManagement {
    @Suppress("UnstableApiUsage")
    repositories {
        mavenCentral()
        google() // some Compose desktop transitive artifacts (skiko, etc.) resolve here
        maven("https://maven.pkg.jetbrains.space/public/p/compose/dev")
    }
}

plugins {
    // Foojay resolver lets Gradle auto-provision JDK toolchains if a module requests one.
    // We intentionally do NOT pin a toolchain (see module build files) to avoid forcing a
    // network download in restricted environments — but the plugin is harmless to keep.
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}

rootProject.name = "ClaudeVM"

include(":core")
include(":app")
