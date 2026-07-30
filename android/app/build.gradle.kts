plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "dev.hfps.lyrebird"
    compileSdk = 36

    defaultConfig {
        applicationId = "dev.hfps.lyrebird"
        // 26 (Oreo): TYPE_APPLICATION_OVERLAY, the modern overlay-window
        // type the floating bubble needs, requires it.
        minSdk = 26
        targetSdk = 36
        versionCode = 1
        versionName = "0.1"

        ndk {
            // Only arm64-v8a's .so files are vendored (real phones, not
            // emulators) — keeps the APK from ballooning with three other
            // architectures nobody's device actually uses.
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

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        compose = true
    }
}

dependencies {
    implementation(platform("androidx.compose:compose-bom:2024.09.00"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.activity:activity-compose:1.9.2")
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.6")

    // Model download only (progress-friendly HTTP) — sherpa-onnx itself is
    // vendored native .so + Kotlin source under com.k2fsa.sherpa.onnx, not
    // a Gradle dependency (no Maven Central artifact exists for it).
    implementation("com.squareup.okhttp3:okhttp:4.12.0")

    // The model ships as .tar.bz2; java.util.zip has no bzip2 support, so
    // this is what actually extracts it (pure Java, no native code).
    implementation("org.apache.commons:commons-compress:1.26.1")
}
