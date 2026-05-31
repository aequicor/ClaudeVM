import org.jetbrains.kotlin.gradle.dsl.JvmTarget

// :core — pure-JVM Kotlin library. Contains ALL orchestration logic so the UI stays thin:
// VmBackend (Hyper-V), FleetManager, WorkflowRunner, provisioning, config. No Compose here.

plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
}

dependencies {
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.ktoml.core)
    implementation(libs.ktoml.file)

    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
}

kotlin {
    // Target JVM 21 bytecode using whatever JDK runs Gradle (no forced toolchain download).
    compilerOptions {
        jvmTarget = JvmTarget.JVM_21
    }
}

java {
    sourceCompatibility = JavaVersion.VERSION_21
    targetCompatibility = JavaVersion.VERSION_21
}

tasks.named<Test>("test") {
    useJUnitPlatform()
}
