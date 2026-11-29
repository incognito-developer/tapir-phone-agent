// Test host for the :llm module. Not shipped; plain Views, no design.
plugins {
    alias(libs.plugins.android.application)
}

android {
    namespace = "app.tapir.agent.lab.llm"
    compileSdk = 36

    defaultConfig {
        applicationId = "app.tapir.agent.lab.llm"
        minSdk = 31
        targetSdk = 36
        versionCode = 1
        versionName = "0.1.0"
        // The test phone is arm64. LiteRT-LM also ships an x86_64 library (emulators, ~27 MB);
        // leaving it out keeps this lab APK about half the size.
        ndk { abiFilters += "arm64-v8a" }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    implementation(project(":llm"))
}
