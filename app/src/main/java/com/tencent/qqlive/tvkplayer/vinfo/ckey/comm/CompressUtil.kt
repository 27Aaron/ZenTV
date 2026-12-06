package com.tencent.qqlive.tvkplayer.vinfo.ckey.comm

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/** 压缩解压工具，供 [VsUtils] 调用。 */
class CompressUtil {

    companion object {
        @JvmStatic
        fun compress(i: Int, bArr: ByteArray): ByteArray? = when (i) {
            1 -> zip(bArr)
            2 -> gzip(bArr)
            else -> null
        }

        @JvmStatic
        fun gzip(bArr: ByteArray): ByteArray? {
            val bos = ByteArrayOutputStream()
            GZIPOutputStream(bos).use { it.write(bArr) }
            return bos.toByteArray()
        }

        @JvmStatic
        fun unGzip(bArr: ByteArray): ByteArray? {
            val bis = ByteArrayInputStream(bArr)
            GZIPInputStream(bis).use { gis ->
                val out = ByteArrayOutputStream()
                val buf = ByteArray(1024)
                while (true) {
                    val n = gis.read(buf)
                    if (n == -1) break
                    out.write(buf, 0, n)
                }
                return out.toByteArray()
            }
        }

        @JvmStatic
        fun unZip(bArr: ByteArray): ByteArray? {
            val bis = ByteArrayInputStream(bArr)
            ZipInputStream(bis).use { zis ->
                var result: ByteArray? = null
                while (zis.nextEntry != null) {
                    val out = ByteArrayOutputStream()
                    val buf = ByteArray(1024)
                    while (true) {
                        val n = zis.read(buf)
                        if (n == -1) break
                        out.write(buf, 0, n)
                    }
                    result = out.toByteArray()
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

        @JvmStatic
        fun zip(bArr: ByteArray): ByteArray? {
            val bos = ByteArrayOutputStream()
            ZipOutputStream(bos).use { zos ->
                val entry = ZipEntry("zip")
                entry.size = bArr.size.toLong()
                zos.putNextEntry(entry)
                zos.write(bArr)
                zos.closeEntry()
            }
            return bos.toByteArray()
        }
    }
}
