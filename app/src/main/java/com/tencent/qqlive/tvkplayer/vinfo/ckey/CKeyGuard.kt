package com.tencent.qqlive.tvkplayer.vinfo.ckey

import android.content.Context
import android.util.Log

/**
 * libckguard.so 的 JNI 桥 + guard 生成。
 *
 * 类名/包名不能改（native 按 `Java_com_tencent_qqlive_tvkplayer_vinfo_ckey_CKeyGuard_*` 找符号）。
 * native 侧还会查找 `com/tencent/qqlive/tvkplayer/vinfo/ckey/comm/` 下的 Java 类，
 * 见同目录 [comm] 包。
 *
 * guard 有两条路：native 的 `sGuard` 要校验 APK 签名，用不了；
 * 这里走纯 Kotlin 的 [GuardCodec]，native 的结果只留作对照。
 */
class CKeyGuard {

    companion object {
        private const val TAG = "CKeyGuard"

        @Volatile
        var isInit = false

        /** native guard 的长度缓存；-1 表示还没算过 */
        @Volatile
        private var nativeLen = -1

        @Volatile
        var bLoadSucc = true

        @Volatile
        var mSoVersion = ""

        var strSoName = "ckguard"

        val INSTANCE = CKeyGuard()

        /** 加载 libckguard；失败只影响 native 那条路，纯 Kotlin guard 不受影响 */
        fun ensureLoaded(): Boolean {
            return try {
                System.loadLibrary("ckguard")
                bLoadSucc = true
                true
            } catch (t: Throwable) {
                Log.e(TAG, "load libckguard failed", t)
                bLoadSucc = false
                false
            }
        }

        /** 初始化 native guard 上下文（只为让 native 那条路可用，不影响主流程） */
        fun init(context: Context, versionName: String) {
            if (!ensureLoaded()) return
            try {
                INSTANCE.sGuardInit(context.applicationContext, "ffff", versionName)
                isInit = true
                Log.i(TAG, "sGuardInit ok, version=" + INSTANCE.sVersion())
            } catch (t: Throwable) {
                Log.e(TAG, "sGuardInit failed", t)
            }
        }

        /**
         * 生成 guard。
         *
         * [originPkg] 传服务方登记的包名，用作 guard 的 key。
         */
        fun genGuard(context: Context, appVer: String, originPkg: String): String {
            val ts = System.currentTimeMillis() / 1000
            val androidId = androidId(context)
            // native 那条路只留作对照，算一次就够
            nativeGuardLength(context, ts, androidId, appVer)
            return try {
                val out = GuardCodec.encode(ts, "", originPkg, originPkg, "1100", kotlin.random.Random.Default)
                Log.i(TAG, "genGuard mode=synth outLen=${out.length} head=${out.take(6)}")
                out
            } catch (t: Throwable) {
                Log.e(TAG, "genGuard failed", t)
                ""
            }
        }

        /** native guard 的长度，只在第一次调用时真算一遍，用来跟 Kotlin 版做对照 */
        private fun nativeGuardLength(context: Context, ts: Long, androidId: String, appVer: String): Int {
            val cached = nativeLen
            if (cached >= 0) return cached
            val len = try {
                INSTANCE.sGuard(context.applicationContext, ts, androidId, appVer).size
            } catch (t: Throwable) {
                0
            }
            nativeLen = len
            Log.i(TAG, "native guard length=$len (仅对照，实际用的是 Kotlin 版)")
            return len
        }

        /** native 的 revoi 换算，换台请求要带 */
        fun revoi(context: Context, code: String): String {
            if (code.isEmpty()) return "-100"
            return try {
                INSTANCE.sRevoi(context.applicationContext, code) ?: ""
            } catch (t: Throwable) {
                Log.e(TAG, "getRevoi failed", t)
                ""
            }
        }

        /** 注册设备指纹，产出 estid */
        fun registerEst(context: Context, versionName: String, gzip: ByteArray, estPath: String): Int {
            return try {
                INSTANCE.registerEstId(versionName, "", gzip, estPath)
            } catch (t: Throwable) {
                Log.e(TAG, "registerEstId failed", t)
                -1
            }
        }

        private fun androidId(context: Context): String =
            android.provider.Settings.Secure.getString(context.contentResolver, "android_id") ?: ""
    }

    private external fun registerEstId(
        versionName: String,
        deviceId: String,
        gzip: ByteArray,
        estPath: String,
    ): Int

    private external fun sGuard(
        context: Context,
        timeSec: Long,
        androidId: String,
        appVer: String,
    ): ByteArray

    private external fun sGuardInit(context: Context, androidId: String, extra: String)

    private external fun sRevoi(context: Context, code: String): String

    private external fun sVersion(): String
}
