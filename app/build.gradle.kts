import java.io.File
import java.util.Properties

plugins {
    id("com.android.application")
}

val keystoreProps: Properties = Properties().apply {
    val file = rootProject.file("keystore.properties")
    if (file.isFile) {
        file.inputStream().use(::load)
    }
}

fun signingValue(propKey: String, envKey: String): String? =
    keystoreProps.getProperty(propKey)?.takeIf { it.isNotBlank() }
        ?: System.getenv(envKey)?.takeIf { it.isNotBlank() }

val releaseStoreFile: File? = signingValue("storeFile", "ZENTV_KEYSTORE_FILE")?.let { rootProject.file(it) }
val releaseStorePassword = signingValue("storePassword", "ZENTV_KEYSTORE_PASSWORD")
val releaseKeyAlias = signingValue("keyAlias", "ZENTV_KEY_ALIAS")
val releaseKeyPassword = signingValue("keyPassword", "ZENTV_KEY_PASSWORD")
val hasReleaseSigning = releaseStoreFile != null &&
    releaseStoreFile.isFile &&
    releaseStorePassword != null &&
    releaseKeyAlias != null &&
    releaseKeyPassword != null

android {
    namespace = "com.zentv.app"
    compileSdk = 37

    defaultConfig {
        applicationId = "com.zentv.app"
        minSdk = 21
        targetSdk = 37
        versionCode = 1
        versionName = "0.1.0"

        // 只打包这两个 ABI：cKey 相关的 .so 只有 arm64-v8a 和 armeabi-v7a 两份。
        ndk {
            abiFilters += listOf("arm64-v8a", "armeabi-v7a")
        }
    }

    signingConfigs {
        if (hasReleaseSigning) {
            create("release") {
                storeFile = releaseStoreFile
                storePassword = releaseStorePassword
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyPassword
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            if (hasReleaseSigning) {
                signingConfig = signingConfigs.getByName("release")
            }
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
        }
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
        jniLibs {
            // .so 压进 APK、安装时解压到 lib/ 目录，不直接从 APK 里映射。
            // BssIdentity 是按文件名在 /proc/self/maps 里找 libckeygenerator.so 的加载基址的：
            // 不解压的话 maps 里只有 base.apk，找不到，身份槽就改不上（cKey 不对，CDN 403）。
            // minSdk 21 时 AGP 默认就是这么打的，写明了是免得以后调 minSdk 把它带走。
            useLegacyPackaging = true
        }
    }

    testOptions {
        unitTests {
            // 被测代码顺手写的日志，在电脑上没有安卓系统来接，让它返回默认值，不抛「没有模拟」的异常
            isReturnDefaultValues = true
        }
    }
}

// 只依赖 ExoPlayer，直接拉 DLNA 通道的普通 TS 流。
dependencies {
    implementation("androidx.media3:media3-exoplayer:1.3.1")
    implementation("androidx.media3:media3-exoplayer-hls:1.3.1")

    // 只给电脑上跑的单元测试用（JCE 编解码），不进安装包
    testImplementation("junit:junit:4.13.2")
}
