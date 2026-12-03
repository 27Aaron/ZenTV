plugins {
    id("com.android.application")
}

android {
    namespace = "com.yangshipin.player"
    compileSdk = 37

    defaultConfig {
        applicationId = "com.yangshipin.player"
        minSdk = 21
        targetSdk = 37
        versionCode = 1
        versionName = "0.1.0"
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
        }
    }
}
