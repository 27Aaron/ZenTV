package com.tencent.qqlive.tvkplayer.vinfo.ckey

import android.content.Context
import android.util.Log

/**
 * libckeygenerator.so 的 JNI 桥。
 *
 * 类名和包名不能改：引擎按
 * `Java_com_tencent_qqlive_tvkplayer_vinfo_ckey_CKeyFacade_*` 找符号，改名就 UnsatisfiedLinkError。
 * [CkeyMoudleInit] 必须保持为实例方法（不能加 `@JvmStatic`），与引擎侧 `jobject` 参数约定一致。
 */
object CKeyFacade {

    private const val TAG = "CKeyFacade"

    @JvmStatic
    @Suppress("FunctionName")
    external fun GenCKey(
        j: Long,
        i: Int,
        str: String,
        str2: String,
        str3: String,
        str4: String,
        str5: String,
        str6: String,
        iArr: IntArray,
        i2: Int,
        str7: String,
        str8: String,
    ): ByteArray?

    @JvmStatic
    external fun getCKeyVersion(): String?

    @Suppress("FunctionName")
    external fun CkeyMoudleInit(str: String, str2: String, str3: String, context: Context)

    /** 把 sdtfrom（如 "v5028"）去掉首字符后按位偏移成引擎需要的 fd 字段 */
    private fun getfd(str: String): String {
        if (str.length <= 2) return "ffff"
        return CharArray(str.length - 1) { i ->
            (str[i + 1].code + '1'.code + i * 2).toChar()
        }.concatToString()
    }

    fun getCKey(
        staGuid: String,
        deviceGuid: String,
        vsKey: String,
        fntick: Long,
        vid: String,
        appVer: String,
        platform: Int,
        sdtfrom: String,
        flags: IntArray,
        guard: String,
    ): String {
        return try {
            val raw = GenCKey(
                fntick,
                platform,
                appVer,
                vid,
                getfd(sdtfrom),
                vsKey,
                staGuid,
                deviceGuid,
                flags,
                flags.size,
                guard,
                "",
            ) ?: return ""
            String(raw, Charsets.UTF_8)
        } catch (t: Throwable) {
            Log.e(TAG, "getCKey failed", t)
            ""
        }
    }
}
