package com.tencent.qqlive.tvkplayer.vinfo.ckey.comm

import android.content.Context
import android.util.Log

/**
 * 上报，供引擎按类名+方法名调用（`reportChallenge` / `reportRevoi`）。
 * 类名和方法签名不能改。上报内容只写日志，不联网。
 */
class VsReporter {

    companion object {
        private const val TAG = "VsReporter"

        @JvmStatic
        fun reportChallenge(
            context: Context?,
            str: String?,
            str2: String?,
            str3: String?,
            str4: String?,
            str5: String?,
        ) {
            Log.d(TAG, "reportChallenge sLog=$str sResult=$str2 sType=$str5")
        }

        @JvmStatic
        fun reportRevoi(
            context: Context?,
            str: String?,
            str2: String?,
            str3: String?,
            str4: String?,
            str5: String?,
        ) {
            Log.d(TAG, "reportRevoi sLog=$str sResult=$str2 sType=$str5")
        }

        @JvmStatic
        fun reportRegisterEst(context: Context?, num: Int?, str: String?, str2: String?) {
            Log.d(TAG, "reportRegisterEst code=$num")
        }
    }
}
