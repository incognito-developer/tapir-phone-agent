// :cloud - the "external API brain": clients for Anthropic's Claude Messages API and for any
// OpenAI-compatible Chat Completions server, behind one neutral interface (CloudClient).
// Pure Kotlin/JVM (no Android classes): raw HTTPS over java.net.HttpURLConnection, our own SSE
// parser, kotlinx-serialization's JSON tree API. Tested on the JVM against a local fake server.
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
    // First-party JetBrains. api: suspend functions and JsonObject are part of the public API.
    api("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.11.0")
    api(libs.kotlinx.serialization.json)

    testImplementation(libs.kotlin.test.junit)
    testImplementation(libs.kotlinx.coroutines.test)
}
