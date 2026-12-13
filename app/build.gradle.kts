plugins {
    id("com.android.application")
}

android {
    namespace = "com.neeraj.googleoled"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.neeraj.googleoled"
        minSdk = 31
        targetSdk = 35
        versionCode = 160
        versionName = "1.6"
    }

    signingConfigs {
        create("release") {
            val ksFile = file("release-keystore.jks")
            if (ksFile.exists()) {
                storeFile = ksFile
                storePassword = System.getenv("KEYSTORE_PASS") ?: "googleoled123"
                keyAlias = System.getenv("KEY_ALIAS") ?: "googleoled"
                keyPassword = System.getenv("KEY_PASS") ?: "googleoled123"
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            isShrinkResources = false
            signingConfig = signingConfigs.getByName("release")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    compileOnly("de.robv.android.xposed:api:82")
}
