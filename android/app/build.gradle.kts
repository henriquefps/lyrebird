plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "dev.hfps.lyrebird"
    compileSdk { version = release(37) }

    defaultConfig {
        applicationId = "dev.hfps.lyrebird"
        // 26 (Oreo): TYPE_APPLICATION_OVERLAY, the overlay-window type the floating bubble needs.
        minSdk = 26
        targetSdk = 36
        versionCode = 6
        versionName = "0.6"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        ndk {
            // Only arm64-v8a's .so files are vendored (real phones); keeps the APK small.
            abiFilters += "arm64-v8a"
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
    }
}

dependencies {
    implementation(project(":core:designsystem"))
    implementation(platform("androidx.compose:compose-bom:2026.09.00"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("androidx.core:core-ktx:1.19.1")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.11.0")

    // Model download and the Gemini API (HTTP + the live transcription WebSocket). sherpa-onnx itself is
    // vendored native .so + Kotlin source under com.k2fsa.sherpa.onnx (no Maven Central artifact exists).
    implementation("com.squareup.okhttp3:okhttp:4.12.0")

    // The model ships as .tar.bz2; java.util.zip has no bzip2 support (pure Java, no native code).
    implementation("org.apache.commons:commons-compress:1.26.1")

    testImplementation("junit:junit:4.13.2")
    androidTestImplementation("androidx.test:runner:1.7.0")
    androidTestImplementation("junit:junit:4.13.2")
}
