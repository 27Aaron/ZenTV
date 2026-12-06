package com.tencent.qqlive.tvkplayer.vinfo.ckey

import android.content.Context
import android.util.Log

/**
 * libckeygenerator.so 的 JNI 桥。
 *
 * 类名和包名不能改：native 侧按 `Java_com_tencent_qqlive_tvkplayer_vinfo_ckey_CKeyFacade_*`
 * 查找符号，改了名就 UnsatisfiedLinkError。
 */
class CKeyFacade {

    companion object {
        @JvmStatic var mAppKey = ""
        @JvmStatic var mBeaconID = ""
        @JvmStatic var mBsGuid = ""
        @JvmStatic var mContext: Context? = null
        @JvmStatic var mExtInfo = ""
        @JvmStatic var mGuid = ""
        @JvmStatic var mJarVersion = "V1.0.031"
        @JvmStatic var mOmgID = ""
        @JvmStatic var mOpenID = ""
        @JvmStatic var mPkgName = ""
        @JvmStatic var mPlatform = ""
        @JvmStatic var mSdtfrom = ""
        @JvmStatic var mSoVersion = ""
        @JvmStatic var mUin = ""
        @JvmStatic var mVsKey = ""
        @JvmStatic var mVuid = ""
        @JvmStatic var strSoName = "ckeygenerator"

        @JvmStatic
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
        ): ByteArray

        @JvmStatic
        external fun getCKeyVersion(): String

        /** native 内部把 appVer 拆成数字，"V8.26.1034.0171" → 26 */
        private fun getfd(str: String?): String {
            if (str == null || str.length <= 2) return "ffff"
            val chars = str.substring(1).toCharArray()
            for (i in chars.indices) {
                chars[i] = (chars[i].code + '1'.code + i + i).toChar()
            }
            return String(chars)
        }

        @JvmStatic
        fun getCKey(
            str: String,
            j: Long,
            str2: String,
            str3: String,
            str4: String,
            str5: String,
            iArr: IntArray,
            i: Int,
            str6: String,
        ): String {
            return try {
                mBsGuid = str
                String(
                    GenCKey(
                        j,
                        str4.toInt(),
                        str3,
                        str2,
                        getfd(str5),
                        mVsKey,
                        str,
                        mGuid,
                        iArr,
                        i,
                        str6,
                        "",
                    ),
                    Charsets.UTF_8,
                )
            } catch (t: Throwable) {
                Log.e("CKeyFacade", "getCKey failed", t)
                ""
            }
        }
    }

    external fun CkeyMoudleInit(str: String, str2: String, str3: String, context: Context)
}
