plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.shuttlewatch.app"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.shuttlewatch.app"
        minSdk = 30
        targetSdk = 34
        versionCode = 3
        versionName = "3.0"
    }

    signingConfigs {
        getByName("debug") {
            val sharedKs = rootProject.file("shared-debug.keystore")
            if (sharedKs.exists()) {
                storeFile = sharedKs
                storePassword = "android"
                keyAlias = "shuttlewatch"
                keyPassword = "android"
            }
        }
    }

    buildTypes {
        debug {
            signingConfig = signingConfigs.getByName("debug")
        }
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
}

dependencies {
    implementation("com.google.android.gms:play-services-wearable:18.2.0")
}
