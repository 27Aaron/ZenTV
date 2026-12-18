package com.zentv.app.data

import android.util.Log
import com.qq.taf.jce.JceOutputStream
import com.qq.taf.jce.JceStruct
import com.tencent.videolite.android.datamodel.cctvjce.RequestCommand
import com.tencent.videolite.android.datamodel.cctvjce.RequestHead
import com.tencent.videolite.android.datamodel.cctvjce.QUA
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.util.UUID
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/**
 * JCE 报文的拼拆与投递：`jacc.ysp.cctv.cn` 的信封机制（0x13 头 + gzip(0x26 框(JCE 报文)) + 0x03 尾），
 * cmdId 参数化，主节目单（25801）和回看节目单（24897）共用。
 */
internal class JceTransport(private val guid: String) {

    companion object {
        private const val TAG = "YspProgramApi"

        /** 节目单接口，和取流接口不是一台机器 */
        internal const val HOST = "https://jacc.ysp.cctv.cn/"

        /** 业务 app id，服务端按这个认调用方，写错直接 404 */
        internal const val APP_ID = "1200013"

        /** 信封里的调用方 id，服务端只拿它记日志，写什么都收 */
        private const val ENVELOPE_APP_ID = 1001048

        private const val VERSION_CODE = 305090

        private const val PLATFORM = 1

        /** 外层 0x26 框的头部长度，JCE 报文从框的第 16 字节开始 */
        internal const val JCE_OFFSET = 16

        // 信封头的偏移，请求和应答是同一个布局（从 0x13 之后按大端数）：
        private const val OFFSET_CMD = 9 // short：cmdId
        private const val OFFSET_ERROR = 11 // short：应答里的错误码
        private const val OFFSET_EXT_LENGTH = 83 // short：gzip 段前面那段变长内容的长度
        private const val OFFSET_GZIP = 89 // 没有变长内容时，gzip 段从这里开始

        /** 解压后的报文正常只有几十 KB，超过这个数当成坏应答 */
        internal const val MAX_PLAIN_BYTES = 2 shl 20

        private const val MAX_GUNZIP_INIT_BUF = 65536
    }

    /** 把一个 JCE 请求结构体套上命令头，再整体套信封，返回可直接 POST 的字节。 */
    fun envelope(req: JceStruct, cmd: Int): ByteArray {
        val head = RequestHead()
        head.requestId = -1
        head.cmdId = cmd
        head.appId = APP_ID
        head.guid = guid
        head.qua = QUA().apply { clientKey = UUID.randomUUID().toString() }
        head.oemPlatform = 0

        val command = RequestCommand()
        command.head = head
        command.body = serialize(req, 512)
        return wrapEnvelope(serialize(command, 768), cmd)
    }

    /** 把一段原始 JCE 报文套上 0x26 框、gzip 和 0x13/0x03 信封。 */
    internal fun wrapEnvelope(jcePayload: ByteArray, cmd: Int): ByteArray {
        val inner = frame(jcePayload)
        val compressed = gzip(inner)
        val total = OFFSET_GZIP + compressed.size + 1
        val bytes = ByteArray(total)
        val buf = ByteBuffer.wrap(bytes)
        buf.put(0x13)
        buf.putInt(total)
        buf.putShort(2)
        buf.putShort(0xFF01.toShort())
        buf.putShort(cmd.toShort())
        buf.putShort(0)
        buf.putLong(-1L) // requestId
        buf.putInt(0x213) // 标志位
        buf.putInt(ENVELOPE_APP_ID)
        buf.putLong(0L)
        writeFixedAscii(buf, guid, 32)
        buf.put(PLATFORM.toByte())
        buf.putInt(VERSION_CODE)
        buf.position(buf.position() + 6) // 6 字节 0 填充
        buf.put(0)
        buf.putShort(0)
        buf.putShort(0)
        buf.putInt(inner.size) // 解压后的长度，服务端拿它校验
        buf.put(compressed)
        buf.put(0x03)
        return bytes
    }

    /** POST 到节目单服务器，带 cmdId 对应的 JceGodId 头。阻塞调用，只能在后台线程用。 */
    fun post(body: ByteArray, cmd: Int): ByteArray = Http.post(
        HOST,
        body,
        contentType = "application/octet-stream",
        headers = mapOf("JceGodId" to cmd.toString()),
    )

    /** 拆信封：校验 → 取 gzip 段 → 解压 → 校验外层 0x26 框，返回解压后的完整帧（避免再次拷贝） */
    internal fun unpackFrame(resp: ByteArray, cmd: Int): ByteArray {
        if (resp.size <= OFFSET_GZIP || resp[0] != 0x13.toByte()) {
            throw IllegalStateException("不是 JCE 应答")
        }
        val total = getInt(resp, 1)
        if (total != resp.size) {
            throw IllegalStateException("应答长度对不上：$total / ${resp.size}")
        }
        val cmdEcho = getShort(resp, OFFSET_CMD)
        if (cmdEcho != cmd) {
            throw IllegalStateException("cmdId 对不上：$cmdEcho")
        }
        val err = getShort(resp, OFFSET_ERROR)
        if (err != 0) {
            throw IllegalStateException("服务端返回错误码 $err")
        }
        if (resp[resp.size - 1] != 0x03.toByte()) {
            throw IllegalStateException("应答结尾不对")
        }
        val start = OFFSET_GZIP + getShort(resp, OFFSET_EXT_LENGTH)
        val compressedLen = resp.size - 1 - start
        if (compressedLen <= 0) {
            throw IllegalStateException("gzip 段起点越界：$start / ${resp.size}")
        }
        val plain = gunzip(resp, start, compressedLen)
        if (plain.size <= JCE_OFFSET + 1 ||
            plain[0] != 0x26.toByte() ||
            plain[plain.size - 1] != 0x28.toByte() ||
            getInt(plain, 1) != plain.size
        ) {
            throw IllegalStateException("外层框不对（${plain.size} 字节）")
        }
        return plain
    }

    /** 0x26 框：JCE 报文前后各加一段固定的头尾 */
    private fun frame(raw: ByteArray): ByteArray {
        val out = ByteArray(raw.size + 17)
        out[0] = 0x26
        putInt(out, 1, out.size)
        out[5] = 1
        System.arraycopy(raw, 0, out, JCE_OFFSET, raw.size)
        out[out.size - 1] = 0x28
        return out
    }

    private fun serialize(struct: JceStruct, capacity: Int): ByteArray {
        val os = JceOutputStream(capacity)
        struct.writeTo(os)
        return os.toByteArray()
    }

    private fun writeFixedAscii(buf: ByteBuffer, text: String, size: Int) {
        val start = buf.position()
        val bytes = text.toByteArray(Charsets.UTF_8)
        val len = minOf(bytes.size, size)
        buf.put(bytes, 0, len)
        buf.position(start + size)
    }

    private fun gzip(raw: ByteArray): ByteArray {
        val baos = ByteArrayOutputStream(raw.size / 2 + 64)
        GZIPOutputStream(baos).use { it.write(raw) }
        return baos.toByteArray()
    }

    private fun gunzip(raw: ByteArray, offset: Int, length: Int): ByteArray {
        GZIPInputStream(ByteArrayInputStream(raw, offset, length)).use { gz ->
            val initCap = (length.toLong() * 4L).coerceIn(1024L, MAX_GUNZIP_INIT_BUF.toLong()).toInt()
            val baos = ByteArrayOutputStream(initCap)
            val buf = ByteArray(8192)
            while (true) {
                val n = gz.read(buf)
                if (n == -1) break
                if (baos.size() + n > MAX_PLAIN_BYTES) {
                    throw IllegalStateException("解压后的报文过大")
                }
                baos.write(buf, 0, n)
            }
            return baos.toByteArray()
        }
    }

    private fun putInt(buf: ByteArray, offset: Int, value: Int) {
        buf[offset] = (value ushr 24).toByte()
        buf[offset + 1] = (value ushr 16).toByte()
        buf[offset + 2] = (value ushr 8).toByte()
        buf[offset + 3] = value.toByte()
    }

    private fun getInt(buf: ByteArray, offset: Int): Int =
        ((buf[offset].toInt() and 0xFF) shl 24) or
            ((buf[offset + 1].toInt() and 0xFF) shl 16) or
            ((buf[offset + 2].toInt() and 0xFF) shl 8) or
            (buf[offset + 3].toInt() and 0xFF)

    private fun getShort(buf: ByteArray, offset: Int): Int =
        ((buf[offset].toInt() and 0xFF) shl 8) or (buf[offset + 1].toInt() and 0xFF)
}
