package com.yangshipin.player.data

import android.util.Log
import com.qq.taf.jce.JceInputStream
import com.qq.taf.jce.JceOutputStream
import com.qq.taf.jce.JceStruct
import com.tencent.videolite.android.datamodel.cctvjce.QUA
import com.tencent.videolite.android.datamodel.cctvjce.RequestCommand
import com.tencent.videolite.android.datamodel.cctvjce.RequestHead
import com.tencent.videolite.android.datamodel.cctvjce.ResponseCommand
import com.tencent.videolite.android.datamodel.cctvjce.TVProgramInfo
import com.tencent.videolite.android.datamodel.cctvjce.TVProgramRecentListRequest
import com.tencent.videolite.android.datamodel.cctvjce.TVProgramRecentListResponse
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/** 一档节目。[startAt] 是服务器时间（秒），[durationSec] 是时长（秒） */
data class Program(
    val title: String,
    val startAt: Long,
    val durationSec: Long,
)

/**
 * 节目单：央视频的 JCE 接口，一次拿回所有频道「正在播出 + 后面两档」。
 *
 * 报文是 TAF/JCE 二进制，外面套一层自己的信封：
 * 信封 = 0x13 头 + gzip(0x26 框(JCE 报文)) + 0x03 尾。
 * 一次请求覆盖全部频道，不占换台的关键路径。
 */
class ProgramClient(private val guid: String) {

    companion object {
        private const val TAG = "YspProgram"

        /** 节目单接口，和取流接口不是一台机器 */
        private const val HOST = "https://jacc.ysp.cctv.cn/"

        /** TVProgramRecentList */
        private const val CMD = 25801

        /** 业务 app id，服务端按这个认调用方，写错直接 404 */
        private const val APP_ID = "1200013"

        /** 信封里的调用方 id，服务端只拿它记日志，写什么都收 */
        private const val ENVELOPE_APP_ID = 1001048

        /** 协议版本号 */
        private const val VERSION_CODE = 305090

        /** 平台标记 */
        private const val PLATFORM = 1

        /** 外层 0x26 框的头部长度，JCE 报文从框的第 16 字节开始 */
        private const val JCE_OFFSET = 16

        /** 应答里 gzip 段的固定起点（前面还有个长度字段，按它往后挪） */
        private const val PAYLOAD_OFFSET = 89
    }

    /** 取回「频道 pid → 节目列表」，按开始时间从早到晚排 */
    fun fetch(pids: List<String>): Map<String, List<Program>> {
        val raw = post(buildEnvelope(pids))
        val jce = unpack(raw)
        return parsePrograms(jce)
    }

    // ---- 请求 ----

    private fun buildEnvelope(pids: List<String>): ByteArray {
        val req = TVProgramRecentListRequest()
        req.tvpids = pids

        val head = RequestHead()
        head.requestId = -1
        head.cmdId = CMD
        head.appId = APP_ID
        head.guid = guid
        head.qua = QUA().apply { clientKey = UUID.randomUUID().toString() }
        head.token = emptyList()
        head.extentAccountList = emptyList()
        head.oemPlatform = 0

        val command = RequestCommand()
        command.head = head
        command.body = serialize(req)

        val inner = frame(serialize(command))
        val compressed = gzip(inner)

        val out = ByteArrayOutputStream(compressed.size + 96)
        val dos = DataOutputStream(out)
        dos.writeByte(0x13)
        dos.writeInt(0) // 报文总长，最后回填
        dos.writeShort(2)
        dos.writeShort(0xFF01)
        dos.writeShort(CMD)
        dos.writeShort(0)
        dos.writeLong(-1L) // requestId
        dos.writeInt(0x213) // 标志位
        dos.writeInt(ENVELOPE_APP_ID)
        dos.writeLong(0L)
        writeFixed(dos, guid, 32)
        dos.writeByte(PLATFORM)
        dos.writeInt(VERSION_CODE)
        writeFixed(dos, null, 6)
        dos.writeByte(0)
        dos.writeShort(0)
        dos.writeShort(0)
        dos.writeInt(inner.size) // 解压后的长度，服务端拿它校验
        dos.write(compressed)
        dos.writeByte(0x03)
        dos.flush()

        val bytes = out.toByteArray()
        putInt(bytes, 1, bytes.size)
        return bytes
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

    private fun serialize(struct: JceStruct): ByteArray {
        val os = JceOutputStream()
        os.serverEncoding = "UTF-8"
        struct.writeTo(os)
        return os.toByteArray()
    }

    private fun writeFixed(os: DataOutputStream, text: String?, size: Int) {
        val bytes = text?.toByteArray(Charsets.UTF_8) ?: ByteArray(0)
        val len = minOf(bytes.size, size)
        os.write(bytes, 0, len)
        repeat(size - len) { os.write(0) }
    }

    // ---- 应答 ----

    /** 拆信封：校验 → 取 gzip 段 → 解压 → 剥掉外层 0x26 框 */
    private fun unpack(resp: ByteArray): ByteArray {
        if (resp.size < 96 || resp[0] != 0x13.toByte()) {
            throw IllegalStateException("不是 JCE 应答")
        }
        val total = getInt(resp, 1)
        if (total != resp.size) {
            throw IllegalStateException("应答长度对不上：$total / ${resp.size}")
        }
        val cmdEcho = getShort(resp, 9)
        if (cmdEcho != CMD) {
            throw IllegalStateException("cmdId 对不上：$cmdEcho")
        }
        val err = getShort(resp, 11)
        if (err != 0) {
            throw IllegalStateException("服务端返回错误码 $err")
        }
        if (resp[resp.size - 1] != 0x03.toByte()) {
            throw IllegalStateException("应答结尾不对")
        }
        // gzip 段前面有个长度字段，按它往后挪
        val start = PAYLOAD_OFFSET + getShort(resp, 83)
        val compressed = resp.copyOfRange(start, resp.size - 1)
        val plain = gunzip(compressed)
        if (plain[0] != 0x26.toByte() || plain[plain.size - 1] != 0x28.toByte()) {
            throw IllegalStateException("外层框不对")
        }
        return plain.copyOfRange(JCE_OFFSET, plain.size - 1)
    }

    private fun parsePrograms(jce: ByteArray): Map<String, List<Program>> {
        val command = ResponseCommand()
        val input = JceInputStream(jce)
        input.serverEncoding = "UTF-8"
        command.readFrom(input)

        val head = command.head
        if (head == null || head.errCode != 0) {
            throw IllegalStateException("应答头出错 errCode=${head?.errCode}")
        }
        val body = command.body ?: return emptyMap()
        val response = TVProgramRecentListResponse()
        val bodyInput = JceInputStream(body)
        bodyInput.serverEncoding = "UTF-8"
        response.readFrom(bodyInput)
        if (response.errCode != 0) {
            throw IllegalStateException("节目单出错 errCode=${response.errCode} ${response.errMsg}")
        }

        val result = HashMap<String, List<Program>>()
        response.programInfos.forEach { (pid, list) ->
            val programs = list.mapNotNull { it.toProgram() }.sortedBy { it.startAt }
            if (programs.isNotEmpty()) result[pid] = programs
        }
        Log.i(TAG, "拿到 ${result.size} 个频道的节目单")
        return result
    }

    private fun TVProgramInfo.toProgram(): Program? {
        val name = (programTitle?.takeIf { it.isNotBlank() } ?: title)?.trim().orEmpty()
        if (name.isBlank() || duration <= 0) return null
        return Program(name, startTimestamp, duration)
    }

    // ---- 网络 ----

    private fun post(body: ByteArray): ByteArray {
        val conn = URL(HOST).openConnection() as HttpURLConnection
        conn.requestMethod = "POST"
        conn.doOutput = true
        conn.connectTimeout = 8000
        conn.readTimeout = 8000
        conn.setRequestProperty("Content-Type", "application/octet-stream")
        conn.setRequestProperty("User-Agent", "qqlive")
        conn.setRequestProperty("JceGodId", CMD.toString())
        try {
            conn.outputStream.use { it.write(body) }
            val code = conn.responseCode
            if (code !in 200..299) {
                throw IllegalStateException("HTTP $code")
            }
            return conn.inputStream.use { it.readBytes() }
        } finally {
            conn.disconnect()
        }
    }

    // ---- 字节工具 ----

    private fun gzip(raw: ByteArray): ByteArray {
        val baos = ByteArrayOutputStream(raw.size / 2 + 64)
        GZIPOutputStream(baos).use { it.write(raw) }
        return baos.toByteArray()
    }

    private fun gunzip(raw: ByteArray): ByteArray {
        GZIPInputStream(raw.inputStream()).use { gz ->
            val baos = ByteArrayOutputStream(raw.size * 4)
            val buf = ByteArray(8192)
            while (true) {
                val n = gz.read(buf)
                if (n <= 0) break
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
