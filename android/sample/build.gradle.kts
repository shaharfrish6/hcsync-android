import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// Release signing is optional: android/keystore.properties (git-ignored; storeFile, storePassword, keyAlias, keyPassword).
// Without it, debug builds work as before and assembleRelease produces an unsigned APK.
val keystore = rootProject.file("keystore.properties").takeIf { it.exists() }?.let { f -> Properties().apply { f.inputStream().use { load(it) } } }

android {
    namespace = "dev.hcsync.sample"
    compileSdk = 35
    defaultConfig { applicationId = "dev.hcsync.sample"; minSdk = 26; targetSdk = 35; versionCode = 2; versionName = "0.3.1" }
    if (keystore != null) {
        signingConfigs { create("release") { storeFile = file(keystore.getProperty("storeFile")); storePassword = keystore.getProperty("storePassword"); keyAlias = keystore.getProperty("keyAlias"); keyPassword = keystore.getProperty("keyPassword") } }
        buildTypes { getByName("release") { signingConfig = signingConfigs.getByName("release") } }
    }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    kotlinOptions { jvmTarget = "17" }
}

dependencies {
    implementation(project(":hcsync"))
    implementation("androidx.activity:activity-ktx:1.9.3")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
}

// connect-client 1.1.0 needs compileSdk 36 + AGP 8.9.1, which this toolchain lacks; the sample pins the last release that builds with 35.
configurations.configureEach { resolutionStrategy.force("androidx.health.connect:connect-client:1.1.0-alpha10") }
