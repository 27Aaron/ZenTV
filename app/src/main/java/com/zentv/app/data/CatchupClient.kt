package com.zentv.app.data

import android.os.SystemClock
import android.util.Log
import com.qq.taf.jce.JceInputStream
import com.tencent.videolite.android.datamodel.cctvjce.ResponseCommand
import com.tencent.videolite.android.datamodel.cctvjce.TVTimeShiftProgramRequest
import com.tencent.videolite.android.datamodel.cctvjce.TVTimeShiftProgramResponse
import java.util.Locale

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
class CatchupClient(
    guid: String,
    private val clockMs: () -> Long = { SystemClock.elapsedRealtime() },
) {

    companion object {
        private const val TAG = "YspCatchupApi"

        /** TVTimeShiftProgram */
        internal const val CMD = 24897

        /** 缓存新鲜期：30 分钟内直接用，不再发请求 */
        internal const val CACHE_TTL_MS = 30 * 60_000L

        /** 兜底可见期：超过 30 分钟但在 12 小时内仍留给界面即时渲染与失败兜底（stale-while-revalidate） */
        internal const val STALE_FALLBACK_MS = 12 * 60 * 60_000L

        /** 最多保留这么多频道的 7 天节目单，防止长驻电视会话堆内存无限增长 */
        internal const val MAX_CACHE_ENTRIES = 12
    }

    private val transport = JceTransport(guid)

    private val cache = object : LinkedHashMap<String, CacheEntry>(MAX_CACHE_ENTRIES + 4, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CacheEntry>?): Boolean =
            size > MAX_CACHE_ENTRIES
    }

    private class CacheEntry(val guide: CatchupGuide, val fetchedAtMs: Long)

    /**
     * 取某频道的回看节目单，缓存新鲜就直接用。
     * 取失败抛异常；调用方想要兜底就先 [peek]。空结果也当成失败（不顶掉旧数据）。
     */
    fun load(pid: String, forceRefresh: Boolean = false): CatchupGuide {
        if (!forceRefresh && isFresh(pid)) {
            peek(pid)?.let { return it }
        }
        val guide = fetch(pid)
        putCache(pid, guide)
        return guide
    }

    /** 缓存是否还在新鲜期（[CACHE_TTL_MS] 内，无需后台重拉） */
    fun isFresh(pid: String): Boolean {
        val now = clockMs()
        synchronized(cache) {
            val entry = cache[pid] ?: return false
            val age = now - entry.fetchedAtMs
            return age in 0L..CACHE_TTL_MS
        }
    }

    /** 缓存里的节目单（含过期但仍在兜底期内的旧数据），没有或超过 [STALE_FALLBACK_MS] 返回 null */
    fun peek(pid: String): CatchupGuide? {
        val now = clockMs()
        synchronized(cache) {
            val entry = cache[pid] ?: return null
            val age = now - entry.fetchedAtMs
            if (age !in 0L..STALE_FALLBACK_MS) {
                cache.remove(pid)
                return null
            }
            return entry.guide
        }
    }

    /** 内存吃紧时释放全部已缓存的 7 天回看节目单 */
    fun trim() {
        synchronized(cache) {
            cache.clear()
        }
    }

    internal fun putCache(pid: String, guide: CatchupGuide) {
        synchronized(cache) { cache[pid] = CacheEntry(guide, clockMs()) }
    }

    private fun fetch(pid: String): CatchupGuide {
        val req = TVTimeShiftProgramRequest()
        req.pid = pid
        val raw = transport.post(transport.envelope(req, CMD), CMD)
        // unpackFrame 返回完整 0x26 框（16 字节框头 + JCE 报文 + 0x28 尾），按区间直接解码免整份拷贝
        val plain = transport.unpackFrame(raw, CMD)
        val offset = JceTransport.JCE_OFFSET
        val length = plain.size - 1 - offset
        return try {
            parse(plain, pid, offset, length).also {
                Log.i(TAG, "回看节目单 pid=$pid：${it.programs.size} 档，频道开关=${it.channelPlayable}")
            }
        } catch (t: Throwable) {
            val headLen = minOf(8, length.coerceAtLeast(0))
            val head = (0 until headLen).joinToString(" ") {
                String.format(Locale.US, "%02x", plain[offset + it])
            }
            Log.w(TAG, "回看节目单解析失败（$length 字节，头 $head）")
            throw t
        }
    }

    internal fun parse(
        bytes: ByteArray,
        pid: String,
        offset: Int = 0,
        length: Int = bytes.size - offset,
    ): CatchupGuide {
        val response = readResponse(bytes, offset, length)
        if (response.errcode != 0) {
            throw IllegalStateException("回看节目单出错 errcode=${response.errcode} ${response.errmsg}")
        }
        val programs = ArrayList<CatchupProgram>(response.programs.size)
        for (item in response.programs) {
            val name = item.name?.trim().orEmpty()
            val durationSec = item.duration.toLong()
            if (name.isEmpty() || item.startTimestamp <= 0 || durationSec <= 0) continue
            if (item.startTimestamp > Long.MAX_VALUE - durationSec) continue
            val rawUrl = item.image?.trim().orEmpty()
            val safeUrl = if (SnapshotLoader.isSafeImageUrl(rawUrl)) rawUrl else ""
            programs.add(
                CatchupProgram(
                    id = item.id?.trim().orEmpty(),
                    title = name,
                    startAt = item.startTimestamp,
                    durationSec = durationSec,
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
    private fun readResponse(bytes: ByteArray, offset: Int, length: Int): TVTimeShiftProgramResponse {
        if (length <= 0 || offset < 0 || offset + length > bytes.size) {
            throw IllegalStateException("回看节目单应答为空")
        }
        val first = bytes[offset].toInt() and 0xFF
        if (first != 0x0a) {
            return TVTimeShiftProgramResponse().also { it.readFrom(JceInputStream(bytes, offset, length)) }
        }
        val command = ResponseCommand()
        command.readFrom(JceInputStream(bytes, offset, length))
        val head = command.head
        if (head == null || head.errCode != 0) {
            throw IllegalStateException("应答头出错 errCode=${head?.errCode}")
        }
        val body = command.body ?: throw IllegalStateException("应答没有 body")
        return TVTimeShiftProgramResponse().also { it.readFrom(JceInputStream(body)) }
    }
}
