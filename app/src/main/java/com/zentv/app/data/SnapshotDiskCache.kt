package com.zentv.app.data

import java.io.File
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicInteger

/**
 * 选台缩略图的轻量本地磁盘缓存（存原始小图字节，默认上限 2 MB / 96 份）：
 * - 全量 53 个频道存满仅约 0.8~1.2 MB，退后台或重开后 1~3 ms 读盘先出图，再后台静默刷新；
 * - 写入走同目录临时文件 + 原子重命名，避免并发读写或中途杀进程留下残缺文件；
 * - 所有方法均为阻塞 I/O，只能在后台线程调用。
 */
internal class SnapshotDiskCache(
    private val dir: File,
    private val maxBytes: Long = DEFAULT_MAX_BYTES,
    private val maxFiles: Int = DEFAULT_MAX_FILES,
    private val clockEpochMs: () -> Long = { System.currentTimeMillis() },
) {
    class Entry(
        val bytes: ByteArray,
        /** 文件距今的毫秒数；时钟倒拨时返回 [Long.MAX_VALUE] 触发后台刷新 */
        val ageMs: Long,
    )

    private class FileMeta(
        val file: File,
        val size: Long,
        val lastModified: Long,
    )

    private val pruneLock = Any()
    private val writeCount = AtomicInteger(0)
    private val tmpSeq = AtomicInteger(0)

    fun read(url: String, maxFileBytes: Int = MAX_SINGLE_FILE_BYTES): Entry? {
        val file = fileFor(url)
        if (!file.isFile) return null
        val len = file.length()
        if (len <= 0L || len > maxFileBytes.toLong()) {
            file.delete()
            return null
        }
        val bytes = runCatching { file.readBytes() }.getOrNull() ?: return null
        if (bytes.isEmpty()) return null
        val modifiedAt = file.lastModified()
        val now = clockEpochMs()
        val ageMs = if (modifiedAt in 1L..now) now - modifiedAt else Long.MAX_VALUE
        return Entry(bytes, ageMs)
    }

    fun write(url: String, bytes: ByteArray) {
        if (bytes.isEmpty() || bytes.size.toLong() > maxBytes) return
        if (!dir.exists() && !dir.mkdirs() && !dir.isDirectory) return
        val key = keyFor(url)
        val target = File(dir, "$key$IMG_SUFFIX")
        val tmp = File(dir, "$key.${tmpSeq.incrementAndGet()}$TMP_SUFFIX")
        val written = runCatching {
            tmp.writeBytes(bytes)
            tmp.setLastModified(clockEpochMs())
            if (tmp.renameTo(target)) {
                true
            } else {
                target.delete()
                tmp.renameTo(target)
            }
        }.getOrDefault(false)
        if (!written) {
            tmp.delete()
            return
        }
        val count = writeCount.incrementAndGet()
        if (count == 1 || count % PRUNE_INTERVAL == 0) {
            pruneIfNeeded()
        }
    }

    fun delete(url: String) {
        runCatching { fileFor(url).delete() }
    }

    internal fun pruneIfNeeded() {
        synchronized(pruneLock) {
            val files = dir.listFiles() ?: return
            val now = clockEpochMs()
            val imgs = ArrayList<FileMeta>(files.size)
            var totalBytes = 0L
            for (file in files) {
                if (!file.isFile) continue
                val name = file.name
                if (name.endsWith(TMP_SUFFIX)) {
                    val mtime = file.lastModified()
                    if (mtime <= 0L || now - mtime > STALE_TMP_AGE_MS) {
                        file.delete()
                    }
                    continue
                }
                if (!name.endsWith(IMG_SUFFIX)) continue
                val size = file.length().coerceAtLeast(0L)
                totalBytes += size
                imgs.add(FileMeta(file, size, file.lastModified()))
            }
            if (totalBytes <= maxBytes && imgs.size <= maxFiles) return
            imgs.sortWith(compareBy<FileMeta> { it.lastModified }.thenBy { it.file.name })
            val targetBytes = if (totalBytes > maxBytes) (maxBytes * 3L) / 4L else maxBytes
            var remaining = imgs.size
            for (meta in imgs) {
                if (totalBytes <= targetBytes && remaining <= maxFiles) break
                if (meta.file.delete()) {
                    totalBytes -= meta.size
                    remaining--
                }
            }
        }
    }

    private fun fileFor(url: String): File = File(dir, "${keyFor(url)}$IMG_SUFFIX")

    internal companion object {
        const val DEFAULT_MAX_BYTES = 2L * 1024 * 1024
        const val DEFAULT_MAX_FILES = 96
        private const val MAX_SINGLE_FILE_BYTES = 512 * 1024
        private const val PRUNE_INTERVAL = 16
        private const val STALE_TMP_AGE_MS = 5 * 60_000L
        private const val IMG_SUFFIX = ".img"
        private const val TMP_SUFFIX = ".tmp"
        private val HEX = "0123456789abcdef".toCharArray()

        internal fun keyFor(url: String): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(url.toByteArray(Charsets.UTF_8))
            val out = CharArray(32)
            for (i in 0 until 16) {
                val b = digest[i].toInt()
                out[i * 2] = HEX[(b ushr 4) and 0x0F]
                out[i * 2 + 1] = HEX[b and 0x0F]
            }
            return String(out)
        }
    }
}
