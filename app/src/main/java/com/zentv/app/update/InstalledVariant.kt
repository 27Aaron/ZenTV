package com.zentv.app.update

import android.content.Context
import android.os.Build
import java.util.zip.ZipFile

/**
 * 本机装的是哪一份 APK：读已安装 APK 里的 `lib/<abi>/` 目录。
 *
 * 按 ABI 拆出来的两份各自只带一个架构的 `.so`，通用包两个都带。
 * 不能只按设备的 ABI 猜：用户也可能在 64 位设备上装的是通用包，
 * 那样再给他下单独的架构包虽然能装，却违背了「装什么就更新什么」。
 */
internal object InstalledVariant {

    /** 64 位 ARM，`splits.abi` 里的一份 */
    const val ARM64 = "arm64-v8a"

    /** 32 位 ARM，`splits.abi` 里的一份 */
    const val ARM32 = "armeabi-v7a"

    /** 通用包（两个架构都带） */
    const val UNIVERSAL = "universal"

    private const val LIB_PREFIX = "lib/"

    /** 进程存活期内已安装 APK 的架构变体不变，查一次缓存即可 */
    @Volatile
    private var cached: String? = null

    fun detect(context: Context): String {
        cached?.let { return it }
        val sourceDir = context.applicationInfo?.sourceDir ?: return deviceFallback()
        return runCatching {
            ZipFile(sourceDir).use { zip ->
                fromLibEntries(zip.entries().asSequence().map { it.name }.asIterable())
            }
        }.getOrElse { deviceFallback() }.also { cached = it }
    }

    /** 纯函数，方便单元测试：给它 APK 里的条目名序列（找齐两个架构即短路） */
    fun fromLibEntries(entries: Iterable<String>): String {
        var hasArm64 = false
        var hasArm32 = false
        for (entry in entries) {
            when (abiOf(entry)) {
                ARM64 -> hasArm64 = true
                ARM32 -> hasArm32 = true
            }
            if (hasArm64 && hasArm32) return UNIVERSAL
        }
        return when {
            hasArm64 -> ARM64
            hasArm32 -> ARM32
            else -> deviceFallback()
        }
    }

    private fun abiOf(entry: String): String? {
        if (!entry.startsWith(LIB_PREFIX)) return null
        val slash = entry.indexOf('/', LIB_PREFIX.length)
        if (slash <= LIB_PREFIX.length || slash == entry.lastIndex) return null
        val len = slash - LIB_PREFIX.length
        return when {
            len == ARM64.length && entry.regionMatches(LIB_PREFIX.length, ARM64, 0, len) -> ARM64
            len == ARM32.length && entry.regionMatches(LIB_PREFIX.length, ARM32, 0, len) -> ARM32
            else -> null
        }
    }

    /** APK 读不出来时按设备首选 ABI 兜底；设备两个都不认就下通用包 */
    private fun deviceFallback(): String =
        Build.SUPPORTED_ABIS.firstOrNull { it == ARM64 || it == ARM32 } ?: UNIVERSAL
}
