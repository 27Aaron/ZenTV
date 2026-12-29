package com.tencent.qqlive.tvkplayer.vinfo.ckey.comm

import android.util.Log
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.util.zip.GZIPInputStream
import java.util.zip.ZipInputStream

/** 数据处理，供引擎按类名+方法名调用（`unzipDatas`）。类名和方法签名不能改。 */
object VsUtils {

    private const val TAG = "VsUtils"
    internal const val MAX_DECOMPRESSED_BYTES = 2 shl 20

    @JvmStatic
    fun unzipDatas(bArr: ByteArray?, i: Int): ByteArray? {
        if (bArr == null || i == -1) return bArr
        return try {
            when (i) {
                1 -> unZip(bArr)
                2 -> GZIPInputStream(ByteArrayInputStream(bArr)).use { readBounded(it, MAX_DECOMPRESSED_BYTES) }
                else -> null
            }
        } catch (t: Throwable) {
            Log.e(TAG, "unzipDatas failed type=$i", t)
            null
        }
    }

    private fun unZip(bArr: ByteArray): ByteArray? {
        ZipInputStream(ByteArrayInputStream(bArr)).use { zis ->
            var result: ByteArray? = null
            var remaining = MAX_DECOMPRESSED_BYTES
            while (zis.nextEntry != null) {
                val entry = readBounded(zis, remaining)
                remaining -= entry.size
                result = entry
            }
            return result
        }
    }

    private fun readBounded(input: InputStream, maxBytes: Int): ByteArray {
        val out = ByteArrayOutputStream(1024)
        val buf = ByteArray(4096)
        while (true) {
            val n = input.read(buf)
            if (n == -1) break
            if (out.size() + n > maxBytes) {
                throw IOException("decompressed payload exceeds limit")
            }
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }
}
