plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.statuthd.app"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.statuthd.app"
        minSdk = 28
        targetSdk = 35
        val build = (System.getenv("GITHUB_RUN_NUMBER") ?: "1").toInt()
        versionCode = build
        versionName = "1.$build"
        // FFmpeg (x264) est lourd : uniquement pour les téléphones 64 bits récents (Fold, Galaxy…).
        ndk { abiFilters += "arm64-v8a" }
    }

    buildTypes {
        getByName("debug") { isDebuggable = false }
    }

    signingConfigs {
        getByName("debug") {
            storeFile = file("../app/debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    packaging {
        jniLibs { useLegacyPackaging = true }
    }
    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.activity:activity-ktx:1.9.2")
    implementation("androidx.media3:media3-transformer:1.5.1")
    implementation("androidx.media3:media3-effect:1.5.1")
    implementation("androidx.media3:media3-common:1.5.1")
    // Moteur « Pure » : FFmpeg avec x264 (même encodeur que la vidéo de référence)
    implementation("com.antonkarpenko:ffmpeg-kit-full-gpl:3.0.0-beta01")
}
