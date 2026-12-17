plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.jw.tether"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.jw.tether"
        minSdk = 26
        targetSdk = 35
        versionCode = 15
        versionName = "0.15"
    }

    // Fixed key kept in the repo, so every GitHub build has the same signature and a new
    // APK installs over the old one (a fresh random debug key would force an uninstall).
    signingConfigs {
        create("tether") {
            storeFile = file("tether.p12")
            storeType = "pkcs12"
            storePassword = "tether"
            keyAlias = "tether"
            keyPassword = "tether"
        }
    }

    buildTypes {
        debug {
            signingConfig = signingConfigs.getByName("tether")
        }
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("tether")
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
