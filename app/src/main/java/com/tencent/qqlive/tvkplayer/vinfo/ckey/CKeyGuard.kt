package com.tencent.qqlive.tvkplayer.vinfo.ckey

import android.content.Context
import android.util.Log

/**
 * libckguard.so 的 JNI 桥 + guard 生成。
 *
 * 类名/包名不能改（引擎按 `Java_com_tencent_qqlive_tvkplayer_vinfo_ckey_CKeyGuard_*` 找符号）。
 * 引擎侧还会查找 `com/tencent/qqlive/tvkplayer/vinfo/ckey/comm/` 下的 Java 类，
 * 见同目录 [comm] 包。
 *
 * guard 有两条路：引擎里的 `sGuard` 要校验 APK 签名，用不了；
 * 这里走纯 Kotlin 的 [GuardCodec]，引擎的结果只留作对照。
 */
class CKeyGuard {

    companion object {
        private const val TAG = "CKeyGuard"

        @Volatile
        var isInit = false

        /** 引擎那条路的 guard 长度缓存；-1 表示还没算过 */
        @Volatile
        private var nativeLen = -1

        @Volatile
        var bLoadSucc = true

        @Volatile
        var mSoVersion = ""

        var strSoName = "ckguard"

        val INSTANCE = CKeyGuard()

        /** 加载 libckguard；失败只影响引擎那条路，纯 Kotlin 的 guard 不受影响 */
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

        /** 初始化引擎的 guard 上下文（只为让那条路可用，不影响主流程） */
        fun init(context: Context, versionName: String) {
            if (!ensureLoaded()) return
            try {
                INSTANCE.sGuardInit(context.applicationContext, "ffff", versionName)
                isInit = true
                Log.i(TAG, "sGuardInit ok, version=" + INSTANCE.sVersion())
            } catch (t: Throwable) {
                Log.e(TAG, "sGuardInit failed", t)
            }
            // 引擎那条路的结果只留作对照：平时不算，开了调试日志（adb shell setprop log.tag.CKeyGuard DEBUG）才算一次
            if (Log.isLoggable(TAG, Log.DEBUG)) {
                nativeGuardLength(context, System.currentTimeMillis() / 1000, androidId(context), versionName)
            }
        }

        /**
         * 生成 guard，时间戳取手机本地时间。
         *
         * [originPkg] 传服务方登记的包名，用作 guard 的 key。
         * 取流不要走这个重载：老盒子开机后系统时间常常是错的，要用带服务器时间的那个 [genGuard]。
         */
        fun genGuard(context: Context, appVer: String, originPkg: String): String =
            genGuard(System.currentTimeMillis() / 1000, appVer, originPkg)

        /** 生成 guard。[ts] 是 Unix 秒，跟取流参数里的 fntick 用同一个值 */
        fun genGuard(ts: Long, appVer: String, originPkg: String): String {
            return try {
                GuardCodec.encode(ts, "", originPkg, originPkg, "1100", kotlin.random.Random.Default)
            } catch (t: Throwable) {
                Log.e(TAG, "genGuard failed", t)
                ""
            }
        }

        /** 引擎那条路的 guard 长度，只在第一次调用时真算一遍，用来跟 Kotlin 版做对照 */
        private fun nativeGuardLength(context: Context, ts: Long, androidId: String, appVer: String): Int {
            val cached = nativeLen
            if (cached >= 0) return cached
            val len = try {
                INSTANCE.sGuard(context.applicationContext, ts, androidId, appVer).size
            } catch (t: Throwable) {
                0
            }
            nativeLen = len
            Log.d(TAG, "native guard length=$len (仅对照，实际用的是 Kotlin 版)")
            return len
        }

        /** revoi 换算，换台请求要带。引擎不可用就回空串，调用方不带这个参数 */
        fun revoi(context: Context, code: String): String {
            if (code.isEmpty() || !ensureLoaded()) return ""
            return try {
                INSTANCE.sRevoi(context.applicationContext, code) ?: ""
            } catch (t: Throwable) {
                Log.e(TAG, "getRevoi failed", t)
                ""
            }
        }

        /**
         * 注册设备指纹，产出 estid。返回引擎的错误码，负数是没调起来。
         *
         * 引擎在调用线程上直接连服务器，连接本身没有超时，别在主线程上调。
         */
        fun registerEst(context: Context, versionName: String, gzip: ByteArray, estPath: String): Int {
            if (!ensureLoaded()) return -1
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
