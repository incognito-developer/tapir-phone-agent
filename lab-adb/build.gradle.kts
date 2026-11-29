// Test host for the :adb module. Not shipped; plain Views, no design.
plugins {
    alias(libs.plugins.android.application)
}

android {
    namespace = "app.tapir.agent.lab.adb"
    compileSdk = 36

    defaultConfig {
        applicationId = "app.tapir.agent.lab.adb"
        minSdk = 31
        targetSdk = 36
        versionCode = 1
        versionName = "0.1.0"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    // kotlinx-coroutines comes through :adb's `api` dependency.
    implementation(project(":adb"))
}
