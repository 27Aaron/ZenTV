package com.zentv.app.player

import android.util.Log
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone

/**
 * 把回看 CDN 的「直播形态」m3u8 改写成从回看点开始、一路放到直播头附近的 VOD 播放列表。
 *
 * liveinfo 带 playbacktime 铸出来的地址，列表是直播形态（MEDIA-SEQUENCE、EXT-X-PROGRAM-DATE-TIME），
 * 但窗口不在直播头，而是**服务端按回看起点铸的**：第一片落在回看点后十几秒，
 * 整份列表只盖住回看点之后的几十秒。好在 CDN 按分片序号直接伺服这段录像的**全部**历史分片
 * （往前往后都实测 200 + 合法 TS），序号与时间一一对应，所以：
 *
 * 1. 抓一遍上游列表，锚定「序号 ↔ 节目日期时间」的对应（EXT-X-PROGRAM-DATE-TIME）；
 * 2. 起点取服务器的锚（窗口第一片，正好在回看点附近），往前多退 1 片兜住取整误差；
 *    同时按回看起点自己推算一份，取更早的那个——万一服务端哪天改回「从直播头铸窗口」，
 *    也能落对位置；
 * 3. 终点朝直播头方向外推：铸列表时刻之前 [LIVE_TRAIL_SEC] 秒所在的序号（留 40 秒不追到头，
 *    免得估计误差越过真正编码到的位置）；
 * 4. 改写分片 URL 里的序号，从起点一路排到终点，输出带 `EXT-X-ENDLIST` 的 VOD 列表：
 *    media3 从头播、不刷列表，播到头就是「追上了直播」，
 *    页面收到 [NativePlayer.Listener.onCatchupWindowEnded] 后重新取流转普通直播。
 *
 * 历史分片的真实时长拿不到（上游列表只有回看点附近那几片），用观测到的平均值占位；
 * 分片时长有 ±25% 的抖动，序号↔时间的推算在几小时外误差是几十秒，起播位置偏一点无妨
 * （节目边界都在几十分钟量级）。列表分片数设了上限，回看 7 天前的节目也不会拼出超大列表。
 */
class CatchupPlaylistRewriter(
    /** 回看起点，服务器时间（秒）。起点序号推算的依据，正常情况和服务器铸的窗口锚一致 */
    private val startAtSec: Long,
    /** 服务器时间时钟（秒），注入便于测试与对时 */
    private val nowSec: () -> Long,
) {

    /** 一次改写的结果，给日志和测试用 */
    class Result(
        val bytes: ByteArray,
        /** 改写后列表第一片的序号；原样透传时是上游的值 */
        val firstSequence: Long,
        /** 改写后列表的分片数；原样透传时是上游的值 */
        val segmentCount: Int,
        /** 回看点已经追平直播头（没有历史内容可回），上游原样透传 */
        val atLiveEdge: Boolean,
    )

    private var anchorSeq = 0L
    private var anchorPdtMs = 0L
    private var avgSegmentMs = 0L
    private var observedDurations = HashMap<Long, Double>()

    fun rewrite(upstream: ByteArray, playlistUri: String): Result {
        val parsed = parse(String(upstream, Charsets.UTF_8)) ?: return passthrough(upstream)
        val anchor = parsed.segments.firstOrNull { it.pdtMs != null }
        if (parsed.mediaSequence < 0 || anchor == null || parsed.segments.isEmpty()) {
            return passthrough(upstream)
        }
        anchorSeq = anchor.sequence
        anchorPdtMs = anchor.pdtMs ?: return passthrough(upstream)
        observedDurations = HashMap<Long, Double>(parsed.segments.size * 2)
        val observedUris = HashMap<Long, String>(parsed.segments.size * 2)
        var durationSum = 0.0
        for (segment in parsed.segments) {
            observedDurations[segment.sequence] = segment.durationSec
            observedUris[segment.sequence] = segment.uri
            durationSum += segment.durationSec
        }
        avgSegmentMs = if (parsed.segments.isEmpty()) {
            FALLBACK_SEGMENT_MS
        } else {
            (durationSum / parsed.segments.size * 1000).toLong().coerceAtLeast(500L)
        }

        // 起点：服务器把窗口铸在回看点附近，锚点就是最准的位置；按回看点自推一份取更早的，双保险
        val seqStart = minOf(
            sequenceForTime(startAtSec * 1000) - START_SEQ_SAFETY,
            anchorSeq - START_SEQ_SAFETY,
        )
        // 终点：朝直播头外推，铸列表时刻之前 40 秒；那段录像肯定已经编码到位
        var seqEnd = sequenceForTime((nowSec() - LIVE_TRAIL_SEC) * 1000)
        if (seqStart > seqEnd) {
            // 回看起点已经追平（或越过）直播头：没有历史内容，按普通直播放
            return passthrough(upstream)
        }
        val requestedCount = seqEnd - seqStart + 1L
        if (requestedCount > MAX_PLAYLIST_SEGMENTS.toLong()) {
            // 回看起点太远（极端如 7 天前）：保住起点，终点封顶，播到头照样走「追上直播」换直播
            Log.w(TAG, "catchup window capped: $requestedCount -> $MAX_PLAYLIST_SEGMENTS segments")
            seqEnd = seqStart + MAX_PLAYLIST_SEGMENTS - 1
        }
        return Result(
            bytes = synthesize(parsed, observedUris, seqStart, seqEnd, playlistUri).toByteArray(Charsets.UTF_8),
            firstSequence = seqStart,
            segmentCount = (seqEnd - seqStart + 1).toInt(),
            atLiveEdge = false,
        )
    }

    /** 推算时刻 [timeMs]（epoch 毫秒）落在哪一片：锚点序号 + 时间差 / 平均片长 */
    internal fun sequenceForTime(timeMs: Long): Long {
        val delta = timeMs - anchorPdtMs
        if (delta >= 0) return anchorSeq + delta / avgSegmentMs
        // 往前的方向也走整除，负数时 Kotlin 的 / 是向零取整，手动向下取整
        return anchorSeq - (-delta + avgSegmentMs - 1) / avgSegmentMs
    }

    private fun passthrough(upstream: ByteArray) = Result(upstream, -1L, 0, atLiveEdge = true)

    private fun synthesize(
        parsed: Parsed,
        observedUris: Map<Long, String>,
        seqStart: Long,
        seqEnd: Long,
        playlistUri: String,
    ): String {
        val template = parsed.segments.first().uri
        val targetDuration = maxOf(
            parsed.targetDurationSec,
            ((avgSegmentMs + 999) / 1000).toInt(),
        ).coerceAtLeast(1)
        val sb = StringBuilder((seqEnd - seqStart).toInt() * 160 + 256)
        sb.append("#EXTM3U\n")
            .append("#EXT-X-VERSION:3\n")
            .append("#EXT-X-TARGETDURATION:").append(targetDuration).append('\n')
            .append("#EXT-X-MEDIA-SEQUENCE:").append(seqStart).append('\n')
        var sequence = seqStart
        while (sequence <= seqEnd) {
            val duration = observedDurations[sequence] ?: (avgSegmentMs / 1000.0)
            // 上游窗口里的分片用原样 URL；窗口外的按第一片的 URL 模板改序号
            val uri = observedUris[sequence] ?: rewriteSequence(template, sequence)
            sb.append("#EXTINF:").append(String.format(Locale.US, "%.3f", duration)).append(",\n")
                .append(absolutize(uri, playlistUri)).append('\n')
            sequence++
        }
        sb.append("#EXT-X-ENDLIST\n")
        return sb.toString()
    }

    private fun parse(text: String): Parsed? {
        var mediaSequence = -1L
        var targetDuration = 0
        var ended = false
        var pendingPdtMs: Long? = null
        var pendingDuration = Double.NaN
        val segments = ArrayList<ParsedSegment>(8)
        for (rawLine in text.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty()) continue
            if (line.startsWith("#EXT-X-MEDIA-SEQUENCE:")) {
                mediaSequence = line.substringAfter(':').trim().toLongOrNull() ?: -1L
            } else if (line.startsWith("#EXT-X-TARGETDURATION:")) {
                targetDuration = line.substringAfter(':').trim().toIntOrNull() ?: 0
            } else if (line.startsWith("#EXT-X-ENDLIST")) {
                ended = true
            } else if (line.startsWith("#EXT-X-PROGRAM-DATE-TIME:")) {
                pendingPdtMs = parseProgramDateTime(line.substringAfter(':').trim())
            } else if (line.startsWith("#EXTINF:")) {
                pendingDuration = line.substringAfter(':').substringBefore(',').trim().toDoubleOrNull() ?: Double.NaN
            } else if (!line.startsWith("#")) {
                val sequence = if (mediaSequence >= 0) mediaSequence + segments.size else -1L
                val pdt = pendingPdtMs
                segments.add(
                    ParsedSegment(
                        sequence = sequence,
                        durationSec = if (pendingDuration.isNaN()) 0.0 else pendingDuration,
                        pdtMs = pdt,
                        uri = line,
                    )
                )
                pendingPdtMs = null
                pendingDuration = Double.NaN
            }
        }
        if (segments.isEmpty()) return null
        return Parsed(mediaSequence, targetDuration, ended, segments)
    }

    private class Parsed(
        val mediaSequence: Long,
        val targetDurationSec: Int,
        val ended: Boolean,
        val segments: List<ParsedSegment>,
    )

    private class ParsedSegment(
        val sequence: Long,
        val durationSec: Double,
        val pdtMs: Long?,
        val uri: String,
    )

    companion object {
        private const val TAG = "YspCatchup"

        /** 拿不到平均片长时的兜底值（毫秒）。现网观测 1080P 单片 6.2 ~ 6.9 秒 */
        internal const val FALLBACK_SEGMENT_MS = 6000L

        /** 推算序号的保险量：往前多退几片，宁可在上一档节目尾部起播，不错过片头 */
        internal const val START_SEQ_SAFETY = 1L

        /** 终点离直播头留这么远：序号↔时间的推算有误差，别越过真正编码到的位置 */
        internal const val LIVE_TRAIL_SEC = 40L

        /**
         * 合成列表的分片数上限（约 16384 片 × 6.5 秒 ≈ 30 小时，列表 ~2.6 MB）。
         * 回看 7 天前的节目理论上要拼 9 万多片，列表十几 MB，老设备吃不消；
         * 封顶后播到头照样走「追上直播」换直播。
         */
        internal const val MAX_PLAYLIST_SEGMENTS = 16384

        private val SEQ_PATTERN = Regex("-\\d+\\.ts")

        /** 把分片 URL 里的序号换成 [sequence]（模板是同一片源的路径，只有序号在变） */
        internal fun rewriteSequence(template: String, sequence: Long): String =
            template.replaceFirst(SEQ_PATTERN, "-$sequence.ts")

        /** 相对分片地址按播放列表地址补全成绝对地址，查询串原样保留 */
        internal fun absolutize(uri: String, playlistUri: String): String {
            if (uri.startsWith("http://") || uri.startsWith("https://")) return uri
            if (uri.startsWith("/")) {
                val originEnd = playlistUri.indexOf('/', playlistUri.indexOf("//") + 2)
                return if (originEnd < 0) playlistUri + uri else playlistUri.substring(0, originEnd) + uri
            }
            val dirEnd = playlistUri.lastIndexOf('/')
            return if (dirEnd < 0) uri else playlistUri.substring(0, dirEnd + 1) + uri
        }

        /**
         * 解析 EXT-X-PROGRAM-DATE-TIME（ISO 8601）成 epoch 毫秒。
         * minSdk 21 没有 java.time，手拆固定格式：`yyyy-MM-dd'T'HH:mm:ss[.fff][Z|±HH:MM]`。
         */
        internal fun parseProgramDateTime(text: String): Long? {
            val m = PDT_PATTERN.matchEntire(text) ?: return null
            val (year, month, day, hour, minute, second, frac, zone) = m.destructured
            val base = Calendar.getInstance(TimeZone.getTimeZone("UTC"), Locale.US).apply {
                clear()
                set(year.toInt(), month.toInt() - 1, day.toInt(), hour.toInt(), minute.toInt(), second.toInt())
            }.timeInMillis
            val fracMs = ((frac.ifEmpty { "0" }.padEnd(3, '0')).toInt()).coerceAtMost(999)
            val offsetSec = when (zone) {
                "", "Z" -> 0L
                else -> {
                    val sign = if (zone[0] == '-') -1L else 1L
                    val h = zone.substring(1, 3).toIntOrNull() ?: return null
                    val min = zone.substring(4, 6).toIntOrNull() ?: return null
                    sign * (h * 3600L + min * 60L)
                }
            }
            return base + fracMs - offsetSec * 1000
        }

        private val PDT_PATTERN = Regex(
            "(\\d{4})-(\\d{2})-(\\d{2})T(\\d{2}):(\\d{2}):(\\d{2})(?:\\.(\\d{1,3}))?(Z|[+-]\\d{2}:\\d{2})?",
        )
    }
}
