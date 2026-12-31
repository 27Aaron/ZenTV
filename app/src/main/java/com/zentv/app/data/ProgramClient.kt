package com.zentv.app.data

import android.util.Log
import com.tencent.videolite.android.datamodel.cctvjce.TVProgramRecentListRequest
import com.tencent.videolite.android.datamodel.cctvjce.TVProgramRecentListResponse

/** 一档节目。[startAt] 是服务器时间（秒），[durationSec] 是时长（秒），[snapshotUrl] 是实时快照或节目封面地址 */
data class Program(
    val title: String,
    val startAt: Long,
    val durationSec: Long,
    val snapshotUrl: String = "",
) {
    /** 节目结束时刻（饱和加法，防逼近 Long.MAX_VALUE 回绕） */
    val endAt: Long
        get() = safeAdd(startAt, durationSec)

    /** 时刻 [t]（服务器时间，秒）落不落在这档节目里 */
    fun covers(t: Long): Boolean = t >= startAt && t < endAt
}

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

        internal fun isValidTimeRange(title: String, startAt: Long, durationSec: Long): Boolean =
            title.isNotEmpty() &&
                startAt > 0L &&
                durationSec > 0L &&
                startAt <= Long.MAX_VALUE - durationSec

        internal fun validProgram(
            title: String,
            startAt: Long,
            durationSec: Long,
            snapshotUrl: String = "",
        ): Program? {
            val cleanTitle = title.trim()
            if (!isValidTimeRange(cleanTitle, startAt, durationSec)) return null
            val cleanUrl = snapshotUrl.trim()
            val safeUrl = if (SnapshotLoader.isSafeImageUrl(cleanUrl)) cleanUrl else ""
            return Program(cleanTitle, startAt, durationSec, safeUrl)
        }
    }

    private val t = JceTransport(guid)

    /** 取回「频道 pid → 节目列表」和服务端建议的刷新间隔 */
    fun fetch(pids: List<String>): Guide =
        t.execute(
            req = TVProgramRecentListRequest().apply { tvpids = pids },
            cmd = CMD,
            parse = ::parsePrograms,
        )

    internal fun parsePrograms(jce: ByteArray, offset: Int = 0, length: Int = jce.size): Guide {
        val response = JceTransport.decodeResponse(jce, offset, length, allowBare = false) {
            TVProgramRecentListResponse()
        }
        if (response.errCode != 0) {
            throw IllegalStateException("节目单出错 errCode=${response.errCode} ${response.errMsg}")
        }

        val result = HashMap<String, List<Program>>(response.programInfos.size * 2)
        for ((pid, list) in response.programInfos) {
            if (list.isEmpty()) continue
            val programs = ArrayList<Program>(list.size)
            for (item in list) {
                val name = item.programTitle?.takeIf { it.isNotBlank() } ?: item.title.orEmpty()
                validProgram(name, item.startTimestamp, item.duration, item.imageUrl.orEmpty())
                    ?.let { programs.add(it) }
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
}
