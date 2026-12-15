// :pilot - the model-driven step loop (the harness): each step asks the Brain for the next action(s)
// on the agent screen, checks them against the user's app levels and the confirmation gate, runs
// them through the Device and observes the result with a fresh screenshot.
// Pure Kotlin/JVM (no Android classes): every collaborator is a port (Brain, Device, TaskUi,
// AppPolicy, TaskStore, Clock) that the app adapts. Tested on the JVM with fakes.
plugins {
    // Kotlin Gradle plugin is already on the build classpath (AGP built-in Kotlin, pinned to
    // libs.versions.kotlin by the Compose compiler plugin), so no version is given here.
    id("org.jetbrains.kotlin.jvm")
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
        allWarningsAsErrors.set(true)
    }
}

dependencies {
    // First-party JetBrains. api: suspend functions, StateFlow and JsonObject are part of the
    // public API. Only the JSON tree API is used (no serialization compiler plugin).
    api("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.11.0")
    api(libs.kotlinx.serialization.json)

    testImplementation(libs.kotlin.test.junit)
    testImplementation(libs.kotlinx.coroutines.test)
}
