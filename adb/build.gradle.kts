plugins {
    alias(libs.plugins.android.library)
}

android {
    namespace = "app.tapir.agent.adb"
    compileSdk = 36

    defaultConfig {
        minSdk = 31
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    testOptions {
        unitTests.all {
            // Opt-in interop tests against the real host `adb` binary (see AdbInteropTest).
            it.systemProperty("tapir.interop", System.getProperty("tapir.interop") ?: "")
            it.systemProperty("tapir.adbPath", System.getProperty("tapir.adbPath") ?: "")
        }
    }
}

dependencies {
    // Same version that the app already resolves transitively (via androidx.lifecycle).
    // First-party JetBrains artifact, allowed by the dependency policy. `api` because the public
    // API exposes suspend functions, Flow and StateFlow.
    api("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")

    testImplementation(libs.kotlin.test.junit)
}
