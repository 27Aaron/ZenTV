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

        // 只打包这两个 ABI：cKey 相关的 .so 只有 arm64-v8a 和 armeabi-v7a 两份。
        ndk {
            abiFilters += listOf("arm64-v8a", "armeabi-v7a")
        }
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
