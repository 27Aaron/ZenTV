package com.zentv.app.data

import android.util.Log
import com.qq.taf.jce.JceInputStream
import com.tencent.videolite.android.datamodel.cctvjce.ResponseCommand
import com.tencent.videolite.android.datamodel.cctvjce.TVProgramInfo
import com.tencent.videolite.android.datamodel.cctvjce.TVProgramRecentListRequest
import com.tencent.videolite.android.datamodel.cctvjce.TVProgramRecentListResponse

/** 一档节目。[startAt] 是服务器时间（秒），[durationSec] 是时长（秒），[snapshotUrl] 是实时快照或节目封面地址 */
data class Program(
    val title: String,
    val startAt: Long,
    val durationSec: Long,
    val snapshotUrl: String = "",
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
 * 报文是 TAF/JCE 二进制，信封拼拆在 [JceTransport]（信封 = 0x13 头 + gzip(0x26 框) + 0x03 尾）。
 * 一次请求覆盖全部频道，不占换台的关键路径。
 */
class ProgramClient(guid: String) {

    companion object {
        private const val TAG = "YspProgramApi"

        /** TVProgramRecentList */
        internal const val CMD = 25801

        internal const val MAX_PLAIN_BYTES = JceTransport.MAX_PLAIN_BYTES
    }

    private val t = JceTransport(guid)

    /** 取回「频道 pid → 节目列表」和服务端建议的刷新间隔 */
    fun fetch(pids: List<String>): Guide {
        val raw = t.post(buildEnvelope(pids), CMD)
        val plain = t.unpackFrame(raw, CMD)
        return parsePrograms(plain, JceTransport.JCE_OFFSET, plain.size - JceTransport.JCE_OFFSET - 1)
    }

    // ---- 请求 ----

    internal fun buildEnvelope(pids: List<String>): ByteArray {
        val req = TVProgramRecentListRequest()
        req.tvpids = pids
        return t.envelope(req, CMD)
    }

    /** 把一段原始 JCE 报文套上 0x26 框、gzip 和 0x13/0x03 信封。 */
    internal fun wrapEnvelope(jcePayload: ByteArray): ByteArray = t.wrapEnvelope(jcePayload, CMD)

    // ---- 应答 ----

    internal fun unpackFrame(resp: ByteArray): ByteArray = t.unpackFrame(resp, CMD)

    internal fun unpack(resp: ByteArray): ByteArray {
        val plain = unpackFrame(resp)
        return plain.copyOfRange(JceTransport.JCE_OFFSET, plain.size - 1)
    }

    internal fun parsePrograms(jce: ByteArray, offset: Int = 0, length: Int = jce.size): Guide {
        // 两层结构体都是不带结束标记的直接编码，字段按 tag 读，缺的可选字段取默认值
        val command = ResponseCommand()
        command.readFrom(JceInputStream(jce, offset, length))
        val head = command.head
        if (head == null || head.errCode != 0) {
            throw IllegalStateException("应答头出错 errCode=${head?.errCode}")
        }
        val body = command.body ?: throw IllegalStateException("应答没有 body")
        val response = TVProgramRecentListResponse()
        response.readFrom(JceInputStream(body))
        if (response.errCode != 0) {
            throw IllegalStateException("节目单出错 errCode=${response.errCode} ${response.errMsg}")
        }

        val result = HashMap<String, List<Program>>(response.programInfos.size * 2)
        for ((pid, list) in response.programInfos) {
            if (list.isEmpty()) continue
            val programs = ArrayList<Program>(list.size)
            for (item in list) {
                item.toProgram()?.let { programs.add(it) }
            }
            if (programs.isNotEmpty()) {
                programs.sortBy { it.startAt }
                result[pid] = programs
            }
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
        if (startTimestamp > Long.MAX_VALUE - duration) return null
        val rawUrl = imageUrl?.trim().orEmpty()
        val safeUrl = if (SnapshotLoader.isSafeImageUrl(rawUrl)) rawUrl else ""
        return Program(name, startTimestamp, duration, safeUrl)
    }
}
