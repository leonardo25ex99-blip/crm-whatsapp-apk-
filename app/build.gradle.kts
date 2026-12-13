plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "mx.leonardo.crmwa"
    compileSdk = 34

    defaultConfig {
        applicationId = "mx.leonardo.crmwa"
        minSdk = 26
        targetSdk = 34
        versionCode = 1
        versionName = "1.0"
    }

    signingConfigs {
        create("crm") {
            storeFile = file("crm.keystore")
            storePassword = "crmwhatsapp"
            keyAlias = "crm"
            keyPassword = "crmwhatsapp"
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("crm")
        }
        debug {
            signingConfig = signingConfigs.getByName("crm")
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
