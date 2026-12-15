plugins {
    alias(libs.plugins.android.library)
}

android {
    namespace = "app.tapir.agent.hand"
    compileSdk = 36

    defaultConfig {
        minSdk = 31
        consumerProguardFiles("consumer-rules.pro")
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        aidl = true
    }
}

dependencies {
    // Same version the app already resolves transitively (via Compose); first-party JetBrains.
    // api: StateFlow/SharedFlow and suspend functions are part of the public API.
    api("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")
    testImplementation(libs.kotlin.test.junit)
}
