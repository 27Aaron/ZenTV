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

    /** 32 位 ARM，`splits.abi` 里的另一份 */
    const val ARM32 = "armeabi-v7a"

    /** 通用包（两个架构都带） */
    const val UNIVERSAL = "universal"

    private val KNOWN = setOf(ARM64, ARM32)

    fun detect(context: Context): String {
        val sourceDir = context.applicationInfo?.sourceDir ?: return deviceFallback()
        return runCatching {
            ZipFile(sourceDir).use { zip ->
                val entries = zip.entries().asSequence().map { it.name }.toList()
                fromLibEntries(entries)
            }
        }.getOrElse { deviceFallback() }
    }

    /** 纯函数，方便单元测试：给它 APK 里的全部条目名 */
    fun fromLibEntries(entries: List<String>): String {
        val abis = entries.mapNotNullTo(HashSet()) { abiOf(it) }
        return when {
            abis.containsAll(KNOWN) -> UNIVERSAL
            ARM64 in abis -> ARM64
            ARM32 in abis -> ARM32
            else -> deviceFallback()
        }
    }

    private fun abiOf(entry: String): String? {
        if (!entry.startsWith(LIB_PREFIX)) return null
        val rest = entry.substring(LIB_PREFIX.length)
        val slash = rest.indexOf('/')
        if (slash <= 0 || slash == rest.lastIndex) return null
        return rest.substring(0, slash).takeIf { it in KNOWN }
    }

    /** APK 读不出来时按设备架构兜底；设备两个都不认就下通用包 */
    private fun deviceFallback(): String =
        Build.SUPPORTED_ABIS.firstOrNull { it == ARM64 }
            ?: Build.SUPPORTED_ABIS.firstOrNull { it == ARM32 }
            ?: UNIVERSAL

    private const val LIB_PREFIX = "lib/"
}
