plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.serialization)
}

android {
    namespace = "com.clawmate.platform"
    compileSdk = 34
    defaultConfig { minSdk = 26 }
    buildFeatures { aidl = true }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    testOptions {
        unitTests.all { test ->
            // Live Codex bridge checks stay opt-in: without these properties the
            // CodexLiveBridgeTest cases are skipped rather than failing.
            System.getProperty("clawmate.codex.bridgeUrl")?.let { test.systemProperty("clawmate.codex.bridgeUrl", it) }
            System.getProperty("clawmate.codex.bridgeToken")?.let { test.systemProperty("clawmate.codex.bridgeToken", it) }
            System.getProperty("clawmate.codex.bridgeCaFile")?.let { test.systemProperty("clawmate.codex.bridgeCaFile", it) }
        }
    }
}

dependencies {
    implementation(project(":mika-core"))
    // Match versions already selected by the Compose host; keep both hosts on
    // one dependency graph when these engines are consumed independently.
    implementation("androidx.annotation:annotation:1.8.0")
    implementation("org.jetbrains.kotlin:kotlin-stdlib-jdk7:1.9.20")
    implementation("org.jetbrains.kotlin:kotlin-stdlib-jdk8:1.9.20")
    implementation("org.jetbrains.kotlin:kotlin-stdlib:1.9.24")
    implementation("org.jetbrains.kotlin:kotlin-stdlib-common:1.9.24")
    api(libs.kotlinx.serialization.json)
    api("com.google.zxing:core:3.5.4")
    implementation(libs.androidx.exifinterface)
    implementation(libs.okhttp)
    implementation("com.squareup.okio:okio:3.8.0")
    // Encrypted credential storage for the Codex bridge token (AES-256-GCM + Keystore).
    implementation("androidx.security:security-crypto:1.1.0-alpha06")
    implementation(libs.mlkit.text.recognition.chinese)
    // Bundled person mask; no Play-services model download or image upload.
    implementation("com.google.android.gms:play-services-auth:21.3.0")
    implementation(libs.kotlinx.coroutines.android)
    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.okhttp.mockwebserver)
    testImplementation("com.squareup.okhttp3:okhttp-tls:4.12.0")
}

