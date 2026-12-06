package com.yangshipin.player.data

import java.io.ByteArrayOutputStream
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

    /** 这几个接口正常只回几 KB，超过这个数当成坏应答 */
    private const val MAX_RESPONSE_BYTES = 1 shl 20

    /** 非 2xx 时最多只读这么点错误体，既够定位问题也不会在超大错误页上白占内存或丢失摘要 */
    private const val MAX_ERROR_BYTES = 1024
    private const val MAX_ERROR_CHARS = 200

    private const val MIN_INIT_BUF = 4096
    private const val MAX_INIT_BUF = 65536

    class HttpException(message: String) : IOException(message)

    fun get(url: String, timeoutMs: Int = TIMEOUT_MS): String =
        getBytes(url, timeoutMs).toString(Charsets.UTF_8)

    fun getBytes(
        url: String,
        timeoutMs: Int = QUICK_TIMEOUT_MS,
        maxBytes: Int = MAX_RESPONSE_BYTES,
    ): ByteArray {
        val conn = open(url, timeoutMs)
        try {
            checkResponse(conn)
            val contentLength = conn.contentLength
            if (contentLength > maxBytes) {
                throw IOException("response too large: $contentLength")
            }
            return conn.inputStream.use {
                readLimited(it, maxBytes, contentLength).toByteArray()
            }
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
        val conn = open(url, timeoutMs)
        conn.requestMethod = "POST"
        conn.doOutput = true
        conn.setFixedLengthStreamingMode(body.size)
        conn.setRequestProperty("Content-Type", contentType)
        for ((name, value) in headers) {
            conn.setRequestProperty(name, value)
        }
        try {
            conn.outputStream.use { it.write(body) }
            checkResponse(conn)
            val contentLength = conn.contentLength
            if (contentLength > MAX_RESPONSE_BYTES) {
                throw IOException("response too large: $contentLength")
            }
            return conn.inputStream.use {
                readLimited(it, MAX_RESPONSE_BYTES, contentLength).toByteArray()
            }
        } finally {
            conn.disconnect()
        }
    }

    private fun open(url: String, timeoutMs: Int): HttpURLConnection =
        (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = timeoutMs
            readTimeout = timeoutMs
            setRequestProperty("User-Agent", UA)
        }

    private fun checkResponse(conn: HttpURLConnection) {
        val code = conn.responseCode
        if (code in 200..299) return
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

    private fun readLimited(
        input: InputStream,
        maxBytes: Int,
        contentLengthHint: Int,
    ): ByteArrayOutputStream {
        val initial = if (contentLengthHint > 0) {
            contentLengthHint.coerceIn(MIN_INIT_BUF, MAX_INIT_BUF)
        } else {
            MIN_INIT_BUF
        }
        val out = ByteArrayOutputStream(initial)
        val buf = ByteArray(8192)
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            if (out.size() + n > maxBytes) throw IOException("response too large")
            out.write(buf, 0, n)
        }
        return out
    }
}
