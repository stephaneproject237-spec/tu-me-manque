plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.transfert.app"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.transfert.app"
        minSdk = 26
        targetSdk = 35
        val build = (System.getenv("GITHUB_RUN_NUMBER") ?: "1").toInt()
        versionCode = build
        versionName = "1.$build"
    }

    // La page d'envoi iPhone (transfert/web/index.html) est la même dans l'appli (Wi-Fi / partage)
    // et sur le site (internet) : une seule source.
    sourceSets {
        getByName("main") {
            assets.srcDirs("src/main/assets", "web")
        }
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
    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.activity:activity-ktx:1.9.2")
    implementation("com.google.zxing:core:3.5.3")
}
