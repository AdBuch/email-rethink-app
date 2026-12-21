plugins {
    id("com.android.application")
    kotlin("android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "ch.emailrethink.android"
    // Compose UI 1.13 verlangt API 37.1 (Unterversion); nur das Kompilierziel.
    compileSdk {
        version = release(37) {
            minorApiLevel = 1
        }
    }
    defaultConfig {
        applicationId = "ch.emailrethink.android"
        minSdk = 29
        targetSdk = 35
        versionCode = 1
        versionName = "0.1.0"
        // Nur die ABIs, für die der Rust-Kern gebaut wird.
        ndk { abiFilters += listOf("arm64-v8a", "x86_64") }
    }
    buildFeatures { compose = true }
    sourceSets["debug"].java.srcDir(rootProject.file("shared/core-classify/src/demoMain/kotlin"))
    packaging {
        // JNA und SQLCipher bringen ihre nativen Bibliotheken unkomprimiert mit.
        jniLibs { useLegacyPackaging = false }
    }
}

dependencies {
    implementation(project(":shared:core-store"))
    implementation(project(":shared:core-transport"))
    implementation(project(":shared:core-classify"))
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")
    implementation("androidx.activity:activity-compose:1.13.1")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.11.1")
    implementation("androidx.compose.material3:material3:1.5.0")
    implementation("androidx.compose.ui:ui:1.13.1")
    implementation("androidx.core:core-ktx:1.20.0")
    implementation("androidx.work:work-runtime-ktx:2.12.0")
}
