package com.tencent.qqlive.tvkplayer.vinfo.ckey.comm

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.util.zip.GZIPInputStream
import java.util.zip.ZipInputStream

/** 解压工具，供 [VsUtils] 调用。限制最大解压尺寸，防止恶意压缩包耗尽内存。 */
class CompressUtil {

    companion object {
        private const val MAX_DECOMPRESSED_BYTES = 2 shl 20

        @JvmStatic
        fun unGzip(bArr: ByteArray): ByteArray =
            GZIPInputStream(ByteArrayInputStream(bArr)).use { readBounded(it) }

        @JvmStatic
        fun unZip(bArr: ByteArray): ByteArray? {
            ZipInputStream(ByteArrayInputStream(bArr)).use { zis ->
                var result: ByteArray? = null
                while (zis.nextEntry != null) {
                    result = readBounded(zis)
                }
                return result
            }
        }

        @JvmStatic
        fun uncompress(i: Int, bArr: ByteArray): ByteArray? = when (i) {
            1 -> unZip(bArr)
            2 -> unGzip(bArr)
            else -> null
        }

        private fun readBounded(input: InputStream): ByteArray {
            val out = ByteArrayOutputStream(1024)
            val buf = ByteArray(4096)
            while (true) {
                val n = input.read(buf)
                if (n == -1) break
                if (out.size() + n > MAX_DECOMPRESSED_BYTES) {
                    throw IOException("decompressed payload exceeds limit")
                }
                out.write(buf, 0, n)
            }
            return out.toByteArray()
        }
    }
}
