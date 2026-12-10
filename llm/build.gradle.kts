// :llm - the model layer: run a local model (LiteRT-LM first, behind LlmEngine) and manage model
// files on the phone (catalog, Hugging Face / URL / file sources, resumable downloads).
// Everything under app.tapir.agent.llm.core is plain Kotlin/Java and tested on the JVM.
plugins {
    alias(libs.plugins.android.library)
}

android {
    namespace = "app.tapir.agent.llm"
    compileSdk = 36

    defaultConfig {
        minSdk = 31
        // LiteRT-LM classes are called from JNI (callbacks, config fields read by name): keep them
        // in R8-minified consumers. The AAR ships no consumer rules of its own.
        consumerProguardFiles("consumer-rules.pro")
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    // First-party JetBrains; api: StateFlow, Flow and suspend functions are part of the public API.
    // LiteRT-LM's POM raises this to 1.11.0 at resolution time.
    api("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")
    // Owner-approved exception (see gradle/libs.versions.toml). implementation: no LiteRT-LM type
    // appears in :llm's public API, so callers never compile against it.
    implementation(libs.litertlm.android)
    testImplementation(libs.kotlin.test.junit)
}
