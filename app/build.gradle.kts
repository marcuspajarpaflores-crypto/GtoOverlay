import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.jetbrains.kotlin.plugin.serialization")
}

val localProps = Properties().apply {
    val f = rootProject.file("local.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}
fun cfg(key: String, default: String) = localProps.getProperty(key) ?: default

android {
    namespace = "com.example.gtooverlay"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.example.gtooverlay"
        minSdk = 26
        targetSdk = 35
        versionCode = 1
        versionName = "1.0"

        // v1beta root; LlmClient appends /models/<id>:generateContent.
        buildConfigField("String", "LLM_BASE_URL",     "\"${cfg("LLM_BASE_URL", "https://generativelanguage.googleapis.com/v1beta")}\"")
        // No API key is compiled in. The user enters their own in Settings; it is
        // stored in SharedPreferences (gemini_prefs / api_key) and read per request.
        // Model ID verified against https://ai.google.dev/gemini-api/docs/models
        // (Gemini 3.5 Flash-Lite, official API id "gemini-3.5-flash-lite", no version suffix).
        buildConfigField("String", "LLM_VISION_MODEL", "\"${cfg("LLM_VISION_MODEL", "gemini-3.5-flash-lite")}\"")
        buildConfigField("String", "LLM_TEXT_MODEL",   "\"${cfg("LLM_TEXT_MODEL", "gemini-3.5-flash-lite")}\"")
    }

    buildFeatures { compose = true; buildConfig = true }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }
}

dependencies {
    implementation(platform("androidx.compose:compose-bom:2024.12.01"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.ui:ui-tooling-preview")
    debugImplementation("androidx.compose.ui:ui-tooling")

    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")

    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")

    // Back-camera capture source. CameraX 1.4.1 is the last line that supports
    // minSdk 26 without extra desugaring.
    val camerax = "1.4.1"
    implementation("androidx.camera:camera-core:$camerax")
    implementation("androidx.camera:camera-camera2:$camerax")
    implementation("androidx.camera:camera-lifecycle:$camerax")

    testImplementation("junit:junit:4.13.2")
}
