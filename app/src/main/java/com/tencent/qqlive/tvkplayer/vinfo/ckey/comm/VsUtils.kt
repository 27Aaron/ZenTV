package com.tencent.qqlive.tvkplayer.vinfo.ckey.comm

import android.util.Log

/**
 * 数据处理，供引擎按类名+方法名调用（`unzipDatas`）。
 * 类名和方法签名不能改。
 */
class VsUtils {

    companion object {
        const val dataFmStr = "yyyy-MM-dd HH:mm:ss"
        const val onlyDayFmStr = "yyyy-MM-dd"

        @JvmStatic
        fun unzipDatas(bArr: ByteArray?, i: Int): ByteArray? {
            if (bArr == null || i == -1) return bArr
            return try {
                CompressUtil.uncompress(i, bArr)
            } catch (t: Throwable) {
                Log.e("VsUtils", "unzipDatas failed type=$i", t)
                null
            }
        }

        @JvmStatic
        fun zipDatas(bArr: ByteArray?, i: Int): ByteArray? {
            if (bArr == null || i == -1) return bArr
            return try {
                CompressUtil.compress(i, bArr)
            } catch (t: Throwable) {
                Log.e("VsUtils", "zipDatas failed type=$i", t)
                null
            }
        }
    }
}
