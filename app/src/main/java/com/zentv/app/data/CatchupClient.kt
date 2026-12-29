package com.zentv.app.data

import android.os.SystemClock
import android.util.Log
import com.tencent.videolite.android.datamodel.cctvjce.TVTimeShiftProgramRequest
import com.tencent.videolite.android.datamodel.cctvjce.TVTimeShiftProgramResponse
import java.util.Locale

/** 回看节目单里的一档节目。[startAt]/[durationSec] 都是服务器时间（秒）。 */
data class CatchupProgram(
    val title: String,
    val startAt: Long,
    val durationSec: Long,

    /** 该档节目允不允许回看（节目级 timeShiftFlag） */
    val playable: Boolean,
) {
    /** 时刻 [t]（服务器时间，秒）落不落在这档节目里 */
    fun covers(t: Long): Boolean = t >= startAt && t - startAt < durationSec
}

/** 单频道的回看节目单（cmdId 24897），带频道级开关。 */
class CatchupGuide(
    /** 按 [CatchupProgram.startAt] 升序 */
    val programs: List<CatchupProgram>,

    /** 频道级 timeShiftFlag，false = 整个频道不支持回看 */
    val channelPlayable: Boolean,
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
     * 拉取某频道的最新回看节目单并写入缓存；
     * 取失败抛异常，空结果也当成失败（不顶掉旧数据）。调用方想要兜底就先 [peek]。
     */
    fun load(pid: String): CatchupGuide =
        fetch(pid).also { putCache(pid, it) }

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
        val req = TVTimeShiftProgramRequest().apply { this.pid = pid }
        val raw = transport.post(transport.envelope(req, CMD), CMD)
        // unpackFrame 返回完整 0x26 框（16 字节框头 + JCE 报文 + 0x28 尾），按区间直接解码免整份拷贝
        val plain = transport.unpackFrame(raw, CMD)
        val offset = JceTransport.JCE_OFFSET
        val length = plain.size - 1 - offset
        return try {
            parse(plain, offset, length).also {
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
        offset: Int = 0,
        length: Int = bytes.size - offset,
    ): CatchupGuide {
        val response = JceTransport.decodeResponse(bytes, offset, length, allowBare = true) {
            TVTimeShiftProgramResponse()
        }
        if (response.errcode != 0) {
            throw IllegalStateException("回看节目单出错 errcode=${response.errcode} ${response.errmsg}")
        }
        val programs = ArrayList<CatchupProgram>(response.programs.size)
        for (item in response.programs) {
            val name = item.name?.trim().orEmpty()
            val durationSec = item.duration.toLong()
            if (name.isEmpty() || item.startTimestamp <= 0 || durationSec <= 0) continue
            if (item.startTimestamp > Long.MAX_VALUE - durationSec) continue
            programs.add(
                CatchupProgram(
                    title = name,
                    startAt = item.startTimestamp,
                    durationSec = durationSec,
                    playable = item.timeShiftFlag == 1,
                )
            )
        }
        // 空结果当成失败：不然会把上一份正确的节目单顶掉，还当成有效缓存不再重取
        if (programs.isEmpty()) {
            throw IllegalStateException("回看节目单为空")
        }
        programs.sortBy { it.startAt }
        return CatchupGuide(programs, response.timeShiftFlag == 1)
    }
}
