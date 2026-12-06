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
import java.util.UUID
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/** 一档节目。[startAt] 是服务器时间（秒），[durationSec] 是时长（秒） */
data class Program(
    val title: String,
    val startAt: Long,
    val durationSec: Long,
)

/** 节目单接口的一次应答 */
class Guide(
    /** 频道 pid → 节目列表，按开始时间从早到晚排 */
    val programs: Map<String, List<Program>>,
    /** 服务端建议的刷新间隔（秒） */
    val intervalSec: Long,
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
        private const val TAG = "YspProgramApi"

        /** 节目单接口，和取流接口不是一台机器 */
        private const val HOST = "https://jacc.ysp.cctv.cn/"

        /** TVProgramRecentList */
        private const val CMD = 25801

        /** 业务 app id，服务端按这个认调用方，写错直接 404 */
        private const val APP_ID = "1200013"

        /** 信封里的调用方 id，服务端只拿它记日志，写什么都收 */
        private const val ENVELOPE_APP_ID = 1001048

        private const val VERSION_CODE = 305090

        private const val PLATFORM = 1

        /** 外层 0x26 框的头部长度，JCE 报文从框的第 16 字节开始 */
        private const val JCE_OFFSET = 16

        // 信封头的偏移，请求和应答是同一个布局（从 0x13 之后按大端数）：
        private const val OFFSET_CMD = 9 // short：cmdId
        private const val OFFSET_ERROR = 11 // short：应答里的错误码
        private const val OFFSET_EXT_LENGTH = 83 // short：gzip 段前面那段变长内容的长度
        private const val OFFSET_GZIP = 89 // 没有变长内容时，gzip 段从这里开始

        /** 解压后的节目单正常只有几十 KB，超过这个数当成坏应答 */
        private const val MAX_PLAIN_BYTES = 2 shl 20
    }

    /** 取回「频道 pid → 节目列表」和服务端建议的刷新间隔 */
    fun fetch(pids: List<String>): Guide {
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
        if (resp.size <= OFFSET_GZIP || resp[0] != 0x13.toByte()) {
            throw IllegalStateException("不是 JCE 应答")
        }
        val total = getInt(resp, 1)
        if (total != resp.size) {
            throw IllegalStateException("应答长度对不上：$total / ${resp.size}")
        }
        val cmdEcho = getShort(resp, OFFSET_CMD)
        if (cmdEcho != CMD) {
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
        if (start >= resp.size - 1) {
            throw IllegalStateException("gzip 段起点越界：$start / ${resp.size}")
        }
        val plain = gunzip(resp.copyOfRange(start, resp.size - 1))
        if (plain.size <= JCE_OFFSET || plain[0] != 0x26.toByte() || plain[plain.size - 1] != 0x28.toByte()) {
            throw IllegalStateException("外层框不对（${plain.size} 字节）")
        }
        return plain.copyOfRange(JCE_OFFSET, plain.size - 1)
    }

    private fun parsePrograms(jce: ByteArray): Guide {
        // 两层结构体都是不带结束标记的直接编码，字段按 tag 读，缺的可选字段取默认值
        val command = ResponseCommand()
        JceInputStream(jce).let { command.readFrom(it) }
        val head = command.head
        if (head == null || head.errCode != 0) {
            throw IllegalStateException("应答头出错 errCode=${head?.errCode}")
        }
        val body = command.body ?: throw IllegalStateException("应答没有 body")
        val response = TVProgramRecentListResponse()
        JceInputStream(body).let { response.readFrom(it) }
        if (response.errCode != 0) {
            throw IllegalStateException("节目单出错 errCode=${response.errCode} ${response.errMsg}")
        }

        val result = HashMap<String, List<Program>>()
        for ((pid, list) in response.programInfos) {
            val programs = list.mapNotNull { it.toProgram() }.sortedBy { it.startAt }
            if (programs.isNotEmpty()) result[pid] = programs
        }
        // 空结果当成失败：不然会把上一份正确的节目单顶掉，还当成有效缓存不再重取
        if (result.isEmpty()) {
            throw IllegalStateException("节目单为空")
        }
        Log.i(TAG, "拿到 ${result.size} 个频道的节目单，刷新间隔 ${response.intervalSec} 秒")
        return Guide(result, response.intervalSec)
    }

    private fun TVProgramInfo.toProgram(): Program? {
        val name = (programTitle?.takeIf { it.isNotBlank() } ?: title)?.trim().orEmpty()
        if (name.isBlank() || startTimestamp <= 0 || duration <= 0) return null
        return Program(name, startTimestamp, duration)
    }

    // ---- 网络 ----

    private fun post(body: ByteArray): ByteArray = Http.post(
        HOST,
        body,
        contentType = "application/octet-stream",
        headers = mapOf("JceGodId" to CMD.toString()),
    )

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
                if (n == -1) break
                if (baos.size() + n > MAX_PLAIN_BYTES) {
                    throw IllegalStateException("解压后的节目单过大")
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
