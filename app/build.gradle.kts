plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "ai.agycode"
    compileSdk = 34

    defaultConfig {
        applicationId = "ai.agycode"
        minSdk = 21
        targetSdk = 28
        versionCode = 1
        versionName = "1.0"
    }

    signingConfigs {
        create("rel") {
            storeFile = file("agy-release.jks")
            storePassword = "agymobile"
            keyAlias = "agy"
            keyPassword = "agymobile"
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.getByName("rel")
        }
        debug {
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
    // targetSdk stays at 28 on purpose: Android 10+ refuses to exec binaries
    // from the app's data dir for apps targeting 29+. This app is sideloaded,
    // so the Play Store target-API rule does not apply.
    lint {
        disable += "ExpiredTargetSdkVersion"
    }

    dependenciesInfo {
        includeInApk = false
        includeInBundle = false
    }
}

dependencies {
    // Intentionally none: no AndroidX, no Compose, no image libs.
}
