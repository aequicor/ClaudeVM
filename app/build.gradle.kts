import org.jetbrains.compose.desktop.application.dsl.TargetFormat
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

// :app — Compose Multiplatform for Desktop GUI. The ONLY entry point of the product (no CLI).
// All business logic lives in :core; this module is presentation + wiring only.

plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.compose)
    alias(libs.plugins.compose.compiler)
}

dependencies {
    implementation(project(":core"))

    // Compose Desktop for the current OS (dev/build host). The shipped artifact targets Windows.
    implementation(compose.desktop.currentOs)
    implementation(compose.material3)
    implementation(compose.materialIconsExtended)

    implementation(libs.kotlinx.coroutines.core)
    // Dispatchers.Swing — bridges coroutines to the Compose/AWT UI thread.
    implementation(libs.kotlinx.coroutines.swing)
}

kotlin {
    compilerOptions {
        jvmTarget = JvmTarget.JVM_21
    }
}

java {
    sourceCompatibility = JavaVersion.VERSION_21
    targetCompatibility = JavaVersion.VERSION_21
}

compose.desktop {
    application {
        mainClass = "dev.claudevm.app.MainKt"

        nativeDistributions {
            // Primary platform is Windows -> .msi and .exe. Dmg/Deb kept for dev convenience.
            targetFormats(TargetFormat.Msi, TargetFormat.Exe, TargetFormat.Dmg, TargetFormat.Deb)
            packageName = "ClaudeVM"
            // Driven by the release workflow from the git tag (-Pclaudevm.packageVersion=1.2.3);
            // falls back to a stable default for local/dev builds. jpackage requires MAJOR.MINOR.PATCH.
            packageVersion = (project.findProperty("claudevm.packageVersion") as? String)
                ?.takeIf { it.isNotBlank() }
                ?: "1.0.0"
            description = "Fleet manager for isolated Claude worker VMs (Hyper-V)"
            vendor = "ClaudeVM"

            windows {
                // Stable upgrade UUID so .msi upgrades replace rather than duplicate installs.
                upgradeUuid = "8f4d2a1e-6b3c-4a9d-9e2f-1c7b5a3d8e60"
                menu = true
                shortcut = true
            }
        }
    }
}
