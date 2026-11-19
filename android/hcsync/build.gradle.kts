plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.android")
    id("maven-publish")
}

android {
    namespace = "dev.hcsync"
    compileSdk = 35
    defaultConfig { minSdk = 26 }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    kotlinOptions { jvmTarget = "17" }
    publishing { singleVariant("release") }
}

dependencies {
    api("androidx.health.connect:connect-client:1.1.0")
    implementation("androidx.work:work-runtime-ktx:2.10.0")
    implementation("androidx.lifecycle:lifecycle-process:2.8.7")
    implementation("androidx.activity:activity-ktx:1.9.3")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.lifecycle:lifecycle-viewmodel-ktx:2.8.7")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}

// Released builds are published only at https://hcsync.dev/maven.
afterEvaluate {
    publishing { publications { create<MavenPublication>("release") { from(components["release"]); groupId = System.getenv("GROUP") ?: "dev.hcsync"; artifactId = "hcsync"; version = System.getenv("VERSION") ?: "0.3.1" } }
        repositories { maven { name = "site"; url = uri(rootDir.resolve("../build/maven")) } } } // released builds are served at https://hcsync.dev/maven
}
