package com.zentv.app.data

import android.util.Log
import com.qq.taf.jce.JceInputStream
import com.tencent.videolite.android.datamodel.cctvjce.ResponseCommand
import com.tencent.videolite.android.datamodel.cctvjce.TVTimeShiftProgramRequest
import com.tencent.videolite.android.datamodel.cctvjce.TVTimeShiftProgramResponse

/** 回看节目单里的一档节目。[startAt]/[durationSec] 都是服务器时间（秒）。 */
data class CatchupProgram(
    val id: String,
    val title: String,
    val startAt: Long,
    val durationSec: Long,

    /** 该档节目允不允许回看（节目级 timeShiftFlag） */
    val playable: Boolean,
    val imageUrl: String,
) {
    /** 时刻 [t]（服务器时间，秒）落不落在这档节目里 */
    fun covers(t: Long): Boolean = startAt <= t && t < startAt + durationSec
}

/** 单频道的回看节目单（cmdId 24897），带频道级开关和服务端时间。 */
class CatchupGuide(
    val pid: String,
    /** 按 [CatchupProgram.startAt] 升序 */
    val programs: List<CatchupProgram>,

    /** 频道级 timeShiftFlag，false = 整个频道不支持回看 */
    val channelPlayable: Boolean,
    val serverTimeSec: Long,
)

/**
 * 回看节目单：央视频 JCE 接口 `TVTimeShiftProgram`，一次一个频道，只填 pid。
 * 信封拼拆与主节目单共用 [JceTransport]。阻塞调用，只能在后台线程用。
 */
class CatchupClient(guid: String) {

    companion object {
        private const val TAG = "YspCatchupApi"

        /** TVTimeShiftProgram */
        internal const val CMD = 24897

        /** 缓存有效期：原版播放器侧每小时刷一次，这里放宽到 30 分钟（打开节目单页才取，不做轮询） */
        private const val CACHE_TTL_MS = 30 * 60_000L
    }

    private val transport = JceTransport(guid)

    private val cache = HashMap<String, CacheEntry>()

    private class CacheEntry(val guide: CatchupGuide, val fetchedAtMs: Long)

    /**
     * 取某频道的回看节目单，缓存新鲜就直接用。
     * 取失败抛异常；调用方想要兜底就先 [peek]。空结果也当成失败（不顶掉旧数据）。
     */
    fun load(pid: String, forceRefresh: Boolean = false): CatchupGuide {
        if (!forceRefresh) {
            peek(pid)?.let { return it }
        }
        val guide = fetch(pid)
        synchronized(cache) { cache[pid] = CacheEntry(guide, System.currentTimeMillis()) }
        return guide
    }

    /** 缓存里的旧数据，没有就是 null。取新数据失败时给界面兜底。 */
    fun peek(pid: String): CatchupGuide? {
        synchronized(cache) {
            val entry = cache[pid] ?: return null
            if (System.currentTimeMillis() - entry.fetchedAtMs > CACHE_TTL_MS) return null
            return entry.guide
        }
    }

    private fun fetch(pid: String): CatchupGuide {
        val req = TVTimeShiftProgramRequest()
        req.pid = pid
        val raw = transport.post(transport.envelope(req, CMD), CMD)
        // unpackFrame 返回完整 0x26 框（16 字节框头 + JCE 报文 + 0x03 尾），切出纯 JCE 报文再解
        val plain = transport.unpackFrame(raw, CMD)
        val jce = plain.copyOfRange(JceTransport.JCE_OFFSET, plain.size - 1)
        return try {
            parse(jce, pid).also {
                Log.i(TAG, "回看节目单 pid=$pid：${it.programs.size} 档，频道开关=${it.channelPlayable}")
            }
        } catch (t: Throwable) {
            val head = jce.take(8).joinToString(" ") { String.format("%02x", it) }
            Log.w(TAG, "回看节目单解析失败（${jce.size} 字节，头 $head）")
            throw t
        }
    }

    internal fun parse(jce: ByteArray, pid: String): CatchupGuide {
        val response = readResponse(jce)
        if (response.errcode != 0) {
            throw IllegalStateException("回看节目单出错 errcode=${response.errcode} ${response.errmsg}")
        }
        val programs = ArrayList<CatchupProgram>(response.programs.size)
        for (item in response.programs) {
            val name = item.name?.trim().orEmpty()
            if (name.isEmpty() || item.startTimestamp <= 0 || item.duration <= 0) continue
            val rawUrl = item.image?.trim().orEmpty()
            val safeUrl = if (SnapshotLoader.isSafeImageUrl(rawUrl)) rawUrl else ""
            programs.add(
                CatchupProgram(
                    id = item.id?.trim().orEmpty(),
                    title = name,
                    startAt = item.startTimestamp,
                    durationSec = item.duration.toLong(),
                    playable = item.timeShiftFlag == 1,
                    imageUrl = safeUrl,
                )
            )
        }
        // 空结果当成失败：不然会把上一份正确的节目单顶掉，还当成有效缓存不再重取
        if (programs.isEmpty()) {
            throw IllegalStateException("回看节目单为空")
        }
        programs.sortBy { it.startAt }
        return CatchupGuide(pid, programs, response.timeShiftFlag == 1, response.currentServerTime)
    }

    /**
     * 业务结构体有两种摆放，按第一个字段的类型区分：
     * 头字节 0x0a = tag 0 是个结构体，外面包了一层 [ResponseCommand]（25801 就是这种）；
     * 其余 = 业务结构体直接在顶层。
     */
    private fun readResponse(jce: ByteArray): TVTimeShiftProgramResponse {
        val first = jce[0].toInt() and 0xFF
        if (first != 0x0a) {
            return TVTimeShiftProgramResponse().also { it.readFrom(JceInputStream(jce)) }
        }
        val command = ResponseCommand()
        command.readFrom(JceInputStream(jce))
        val head = command.head
        if (head == null || head.errCode != 0) {
            throw IllegalStateException("应答头出错 errCode=${head?.errCode}")
        }
        val body = command.body ?: throw IllegalStateException("应答没有 body")
        return TVTimeShiftProgramResponse().also { it.readFrom(JceInputStream(body)) }
    }
}
