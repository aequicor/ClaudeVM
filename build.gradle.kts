// Root build file. Declares every plugin ONCE on the build classpath with `apply false`, so the
// subprojects (:core, :app) can apply them WITHOUT repeating versions. This silences Gradle's
// "Kotlin Gradle plugin loaded multiple times in different subprojects" warning, which it raises
// when each subproject applies a versioned plugin alias independently.

plugins {
    alias(libs.plugins.kotlin.jvm) apply false
    alias(libs.plugins.kotlin.serialization) apply false
    alias(libs.plugins.compose) apply false
    alias(libs.plugins.compose.compiler) apply false
}
