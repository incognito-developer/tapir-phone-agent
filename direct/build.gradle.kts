plugins {
    alias(libs.plugins.android.library)
}

android {
    namespace = "app.tapir.agent.direct"
    compileSdk = 36

    defaultConfig {
        minSdk = 31
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    // First-party JetBrains; api: StateFlow and suspend functions are part of the public API.
    api("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")
    // First-party AndroidX: view-tree owners so a host ComposeView works in the overlay window
    // (api: the host panel looks them up through the view tree).
    // Same versions the app already resolves through the Compose BOM.
    api(libs.androidx.lifecycle.runtime)
    api(libs.androidx.lifecycle.viewmodel)
    api(libs.androidx.savedstate)
    testImplementation(libs.kotlin.test.junit)
}
