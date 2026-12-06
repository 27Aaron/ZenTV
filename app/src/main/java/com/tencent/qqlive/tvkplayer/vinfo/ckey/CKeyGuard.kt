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

        /** 加载状态：0 未试，1 成功，-1 永久失败（避免每次换台重复调 System.loadLibrary） */
        @Volatile
        private var loadState = 0

        /** 引擎那条路的 guard 长度缓存；-1 表示还没算过 */
        @Volatile
        private var nativeLen = -1

        val INSTANCE = CKeyGuard()

        /** 加载 libckguard；失败只影响引擎那条路，纯 Kotlin 的 guard 不受影响 */
        fun ensureLoaded(): Boolean {
            val state = loadState
            if (state != 0) return state > 0
            return synchronized(this) {
                if (loadState != 0) return@synchronized loadState > 0
                try {
                    System.loadLibrary("ckguard")
                    loadState = 1
                    true
                } catch (t: LinkageError) {
                    Log.e(TAG, "load libckguard failed", t)
                    loadState = -1
                    false
                } catch (t: Throwable) {
                    Log.e(TAG, "load libckguard failed", t)
                    false
                }
            }
        }

        /** 初始化引擎的 guard 上下文（只为让那条路可用，不影响主流程） */
        fun init(context: Context, versionName: String) {
            if (!ensureLoaded()) return
            try {
                INSTANCE.sGuardInit(context.applicationContext, "ffff", versionName)
                Log.i(TAG, "sGuardInit ok, version=" + (INSTANCE.sVersion() ?: ""))
            } catch (t: Throwable) {
                Log.e(TAG, "sGuardInit failed", t)
            }
            if (Log.isLoggable(TAG, Log.DEBUG)) {
                nativeGuardLength(context, System.currentTimeMillis() / 1000, androidId(context), versionName)
            }
        }

        /** 生成 guard。[ts] 是 Unix 秒，跟取流参数里的 fntick 用同一个值 */
        fun genGuard(ts: Long, originPkg: String): String {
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
                INSTANCE.sGuard(context.applicationContext, ts, androidId, appVer)?.size ?: 0
            } catch (_: Throwable) {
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
        fun registerEst(versionName: String, gzip: ByteArray, estPath: String): Int {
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
    ): ByteArray?

    private external fun sGuardInit(context: Context, androidId: String, extra: String)

    private external fun sRevoi(context: Context, code: String): String?

    private external fun sVersion(): String?
}
