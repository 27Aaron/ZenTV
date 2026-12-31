import org.jetbrains.kotlin.gradle.tasks.KotlinJvmCompile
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

// 应用内更新的检查地址。正式包用 GitHub 的 latest release 接口；
// 本地联调可以用 -PzentvUpdateLatestUrl=http://<宿主机地址>:8765/releases/latest 指到假服务端。
val updateLatestUrl: String = providers.gradleProperty("zentvUpdateLatestUrl")
    .getOrElse("https://api.github.com/repos/27Aaron/ZenTV/releases/latest")

android {
    namespace = "com.zentv.app"
    compileSdk = 37

    buildFeatures {
        // 更新检查地址按构建类型写进 BuildConfig，页面里不用自己拼仓库名
        buildConfig = true
    }

    defaultConfig {
        applicationId = "com.zentv.app"
        minSdk = 21
        targetSdk = 37
        versionCode = 23
        versionName = "0.9.1"

        buildConfigField(
            "String",
            "UPDATE_LATEST_URL",
            "\"${updateLatestUrl.replace("\"", "\\\"")}\"",
        )

        // 只打包这两个 ABI：cKey 相关的 .so 只有 arm64-v8a 和 armeabi-v7a 两份。
        // 这两个名字是 AOSP 里的平台 ABI 名（arm64-v8a 是 64 位 ARM，armeabi-v7a 是 32 位 ARM），
        // 装到设备上时安装器按这个名字认，原样就能对上。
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
            vcsInfo.include = false
            if (hasReleaseSigning) {
                signingConfig = signingConfigs.getByName("release")
            }
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
        }
    }

    // 拆成三份发布：两个架构各一份，再加一份两个都带的通用包。
    // 通用包 1.7 MB，单独一份 1.2 MB 左右；省下的不多，主要是为了让不知道自己是 32 位还是 64 位的人直接拿通用包。
    splits {
        abi {
            isEnable = true
            reset()
            include("arm64-v8a", "armeabi-v7a")
            isUniversalApk = true
        }
    }

    androidResources {
        // 防御性锁定中文资源，避免依赖升级时把多语言资源带进包里
        localeFilters += listOf("zh")
    }

    dependenciesInfo {
        includeInApk = false
        includeInBundle = false
    }

    packaging {
        resources {
            // 仅排除无用编译元数据；绝不碰 /META-INF/*.RSA、*.SF、MANIFEST.MF
            // （libckeygenerator.so 硬编码校验 v1 签名证书）
            excludes += setOf(
                "/META-INF/{AL2.0,LGPL2.1}",
                "/META-INF/*.version",
                "/META-INF/kotlin-tooling-metadata.json",
                "/META-INF/version-control-info.textproto",
                "/kotlin/**",
                "DebugProbesKt.bin",
            )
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
    // 电脑上的单元测试没有手机里的 org.json，更新信息解析的测试要靠它
    testImplementation("org.json:json:20240303")
}

// 仅对 Release 编译关闭 Kotlin 非空参数/调用断言桩，Debug 与单元测试保留完整校验
tasks.withType<KotlinJvmCompile>().configureEach {
    if (name.contains("Release")) {
        compilerOptions {
            freeCompilerArgs.addAll(
                "-Xno-param-assertions",
                "-Xno-call-assertions",
                "-Xno-receiver-assertions",
            )
        }
    }
}
