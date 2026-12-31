package com.zentv.app.data

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * 取流和节目单共用的 HTTP：超时、UA、错误信息、响应体上限都只在这里定一次。
 *
 * 都是阻塞调用，只能在后台线程用。响应体读到底再 `disconnect()`，
 * 连接会还回系统的 keep-alive 池，下次同一个域名不用重新握手。
 */
internal object Http {

    /** 服务端按这个认客户端 */
    const val UA = "qqlive"

    /** 取流和节目单的超时（连接、读各算一次） */
    const val TIMEOUT_MS = 8000

    /** checktime 是可选步骤，超时单独设短，它慢了不该拖住换台 */
    const val QUICK_TIMEOUT_MS = 5000

    /** 下载应用更新包用：安装包 1~2 MB，慢网络上比取流多给一点时间 */
    const val DOWNLOAD_TIMEOUT_MS = 30000

    /** 这几个接口正常只回几 KB，超过这个数当成坏应答 */
    private const val MAX_RESPONSE_BYTES = 1 shl 20

    /** 更新包最大只收这么大；正常通用包 1.8 MB，给足余量，也不让坏地址把磁盘写满 */
    private const val MAX_DOWNLOAD_BYTES = 20L shl 20

    /** 下载进度每前进这么多报一次，别让主线程被进度回调淹了 */
    private const val PROGRESS_STEP_BYTES = 64L * 1024

    /** 非 2xx 时最多只读这么点错误体：够定位问题，又不在超大错误页上白占内存或丢掉摘要 */
    private const val MAX_ERROR_BYTES = 1024
    private const val MAX_ERROR_CHARS = 200

    private const val MIN_INIT_BUF = 4096
    private const val MAX_INIT_BUF = 65536

    class HttpException(message: String) : IOException(message)

    /** 已知准确长度时直接交出底层数组，消除 `ByteArrayOutputStream.toByteArray()` 的二次分配与拷贝 */
    internal class ExactBaos(size: Int) : ByteArrayOutputStream(size) {
        fun takeBytes(): ByteArray = if (count == buf.size) buf else toByteArray()
        fun toUtf8(): String = String(buf, 0, count, Charsets.UTF_8)
    }

    /** 判断字符串是否为明文/加密 HTTP(S) 地址 */
    fun isHttpUrl(url: String): Boolean =
        url.startsWith("http://") || url.startsWith("https://")

    fun get(
        url: String,
        timeoutMs: Int = TIMEOUT_MS,
        headers: Map<String, String> = emptyMap(),
        maxBytes: Int = MAX_RESPONSE_BYTES,
        requireHttps: Boolean = false,
    ): String {
        val conn = open(url, timeoutMs, headers)
        return try {
            readResponse(conn, maxBytes, requireHttps).toUtf8()
        } finally {
            conn.disconnect()
        }
    }

    fun getBytes(
        url: String,
        timeoutMs: Int = QUICK_TIMEOUT_MS,
        maxBytes: Int = MAX_RESPONSE_BYTES,
        headers: Map<String, String> = emptyMap(),
        requireHttps: Boolean = false,
    ): ByteArray {
        val conn = open(url, timeoutMs, headers)
        return try {
            readResponse(conn, maxBytes, requireHttps).takeBytes()
        } finally {
            conn.disconnect()
        }
    }

    /**
     * 把响应体流式写到 [dest]，边写边报进度。
     *
     * [onProgress] 返回 false 表示调用方不要了（用户取消），这里抛 [HttpException]("cancelled")，
     * 已经写了一半的文件由调用方清理。[requireHttps] 用在跳转之后：GitHub 的资产地址会 302 到另一个域名，
     * 正式包里不允许中途掉到明文。
     */
    fun download(
        url: String,
        dest: File,
        headers: Map<String, String> = emptyMap(),
        timeoutMs: Int = DOWNLOAD_TIMEOUT_MS,
        maxBytes: Long = MAX_DOWNLOAD_BYTES,
        requireHttps: Boolean = false,
        onProgress: (done: Long, total: Long) -> Boolean = { _, _ -> true },
    ): Long {
        val conn = open(url, timeoutMs, headers)
        try {
            checkResponse(conn, requireHttps)
            val total = conn.contentLength.toLong().coerceAtLeast(0)
            if (total > maxBytes) throw IOException("download too large: $total")
            var done = 0L
            var lastReport = 0L
            FileOutputStream(dest).use { out ->
                conn.inputStream.use { input ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        done += read
                        if (done > maxBytes) throw IOException("download too large")
                        out.write(buffer, 0, read)
                        if (done - lastReport >= PROGRESS_STEP_BYTES) {
                            lastReport = done
                            if (!onProgress(done, total)) throw HttpException("cancelled")
                        }
                    }
                }
            }
            if (!onProgress(done, total)) throw HttpException("cancelled")
            if (total > 0 && done != total) throw IOException("truncated: $done/$total")
            return done
        } finally {
            conn.disconnect()
        }
    }

    fun post(
        url: String,
        body: ByteArray,
        contentType: String,
        headers: Map<String, String> = emptyMap(),
        timeoutMs: Int = TIMEOUT_MS,
    ): ByteArray {
        val conn = open(url, timeoutMs, headers)
        conn.requestMethod = "POST"
        conn.doOutput = true
        conn.setFixedLengthStreamingMode(body.size)
        conn.setRequestProperty("Content-Type", contentType)
        return try {
            conn.outputStream.use { it.write(body) }
            readResponse(conn, MAX_RESPONSE_BYTES).takeBytes()
        } finally {
            conn.disconnect()
        }
    }

    private fun readResponse(
        conn: HttpURLConnection,
        maxBytes: Int,
        requireHttps: Boolean = false,
    ): ExactBaos {
        checkResponse(conn, requireHttps)
        val contentLength = conn.contentLength
        if (contentLength > maxBytes) {
            throw IOException("response too large: $contentLength")
        }
        return conn.inputStream.use { readLimited(it, maxBytes, contentLength) }
    }

    private fun open(
        url: String,
        timeoutMs: Int,
        headers: Map<String, String> = emptyMap(),
    ): HttpURLConnection =
        (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = timeoutMs
            readTimeout = timeoutMs
            setRequestProperty("User-Agent", UA)
            for ((name, value) in headers) {
                setRequestProperty(name, value)
            }
        }

    private fun checkResponse(conn: HttpURLConnection, requireHttps: Boolean = false) {
        val code = conn.responseCode
        if (code in 200..299) {
            if (requireHttps && !conn.url.protocol.equals("https", ignoreCase = true)) {
                throw HttpException("insecure redirect: ${conn.url}")
            }
            return
        }
        val error = try {
            conn.errorStream?.use { readSnippet(it, MAX_ERROR_BYTES) }
        } catch (e: IOException) {
            null
        }
        val brief = error.orEmpty().trim().take(MAX_ERROR_CHARS)
        throw HttpException("HTTP $code" + if (brief.isEmpty()) "" else " $brief")
    }

    private fun readSnippet(input: InputStream, limit: Int): String {
        val buf = ByteArray(limit)
        var total = 0
        while (total < limit) {
            val n = input.read(buf, total, limit - total)
            if (n < 0) break
            total += n
        }
        return String(buf, 0, total, Charsets.UTF_8)
    }

    internal fun readLimited(
        input: InputStream,
        maxBytes: Int,
        contentLengthHint: Int,
        onOverflow: () -> Nothing = { throw IOException("response too large") },
    ): ExactBaos {
        val initial = if (contentLengthHint > 0) {
            minOf(contentLengthHint, MAX_INIT_BUF)
        } else {
            MIN_INIT_BUF
        }
        val out = ExactBaos(initial)
        val buf = ByteArray(8192)
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            if (out.size() + n > maxBytes) onOverflow()
            out.write(buf, 0, n)
        }
        return out
    }
}
