package com.zentv.app.player

import android.os.SystemClock

/**
 * 解析直播媒体 m3u8，按 Media3 `HlsMediaSource` 相同的直播起播规则（距末尾 `3 × TARGETDURATION`）
 * 定位 ExoPlayer 首帧会请求的那一片 `.ts` 地址，供预取阶段提前把首片拉入内存。
 */
internal object HlsPrefetchParser {

    class ParsedStart(
        val startSegmentUrl: String,
        val targetDurationSec: Int,
    )

    private class Segment(
        val uri: String,
        val startUs: Long,
    )

    fun parseStartSegment(playlistBytes: ByteArray, effectivePlaylistUri: String): ParsedStart? {
        if (playlistBytes.isEmpty()) return null
        val text = String(playlistBytes, Charsets.UTF_8)
        var targetDurationSec = 0
        var startTimeOffsetUs: Long? = null
        var pendingDurationUs = 0L
        var totalDurationUs = 0L
        val segments = ArrayList<Segment>(8)

        for (rawLine in text.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty()) continue
            if (line.startsWith("#EXT-X-STREAM-INF:")) {
                // 多码率主列表不包含分片，不做首片预拉（仍可缓存主列表本身）
                return null
            } else if (line.startsWith("#EXT-X-TARGETDURATION:")) {
                targetDurationSec = line.substringAfter(':').trim().toIntOrNull()?.coerceAtLeast(0) ?: 0
            } else if (line.startsWith("#EXT-X-START:")) {
                startTimeOffsetUs = parseStartTimeOffsetUs(line.substringAfter(':'))
            } else if (line.startsWith("#EXTINF:")) {
                val sec = line.substringAfter(':').substringBefore(',').trim().toDoubleOrNull()
                pendingDurationUs = if (sec != null && sec > 0.0) (sec * 1_000_000.0).toLong() else 0L
            } else if (!line.startsWith("#")) {
                segments.add(Segment(line, totalDurationUs))
                totalDurationUs += pendingDurationUs
                pendingDurationUs = 0L
            }
        }
        if (segments.isEmpty()) return null

        val targetStartUs = when {
            startTimeOffsetUs != null -> {
                if (startTimeOffsetUs >= 0L) {
                    startTimeOffsetUs.coerceIn(0L, totalDurationUs)
                } else {
                    (totalDurationUs + startTimeOffsetUs).coerceIn(0L, totalDurationUs)
                }
            }

            targetDurationSec > 0 -> (totalDurationUs - 3L * targetDurationSec * 1_000_000L).coerceAtLeast(0L)
            else -> 0L
        }

        // 与 HlsMediaSource.findClosestPrecedingSegment 一致：取 startUs <= targetStartUs 的最后一片
        var chosen = segments.first()
        for (segment in segments) {
            if (segment.startUs <= targetStartUs) {
                chosen = segment
            } else {
                break
            }
        }
        val absoluteUrl = CatchupPlaylistRewriter.absolutize(chosen.uri, effectivePlaylistUri)
        if (absoluteUrl.isEmpty()) return null
        return ParsedStart(absoluteUrl, targetDurationSec)
    }

    private fun parseStartTimeOffsetUs(attrs: String): Long? {
        val key = "TIME-OFFSET="
        val idx = attrs.indexOf(key)
        if (idx < 0) return null
        val raw = attrs.substring(idx + key.length).substringBefore(',').trim()
        val sec = raw.toDoubleOrNull() ?: return null
        return (sec * 1_000_000.0).toLong()
    }
}

/**
 * 单槽预取媒体内存缓存：只保留最新预取频道的 1 份直播 m3u8（≤ 32 KB，短效 2~4 秒）
 * 与 1 个起播 `.ts` 首片（≤ 3 MB，15 秒有效），均采用一次性消费（take 后即释）。
 *
 * - 不占用第二个硬解器，老旧盒子单硬解零风险；
 * - 切走、停播或低内存回调立即清空，避免滞留堆内存；
 * - 命中时保留 302 跳转后的最终 URI，保证相对分片路径与直连 CDN 完全一致。
 */
class PrefetchMediaCache(
    private val clockMs: () -> Long = { SystemClock.elapsedRealtime() },
) {
    class CachedResource(
        val requestUrl: String,
        val effectiveUri: String,
        val responseHeaders: Map<String, List<String>>,
        val bytes: ByteArray,
        val fetchedAtMs: Long,
        val maxAgeMs: Long,
    )

    private val lock = Any()
    private var playlist: CachedResource? = null
    private var segment: CachedResource? = null

    fun putPlaylist(
        requestUrl: String,
        effectiveUri: String,
        responseHeaders: Map<String, List<String>>,
        bytes: ByteArray,
        targetDurationSec: Int,
    ) {
        if (requestUrl.isEmpty() || bytes.isEmpty()) return
        val maxAgeMs = playlistMaxAgeMs(targetDurationSec)
        val entry = CachedResource(
            requestUrl = requestUrl,
            effectiveUri = effectiveUri.ifEmpty { requestUrl },
            responseHeaders = responseHeaders,
            bytes = bytes,
            fetchedAtMs = clockMs(),
            maxAgeMs = maxAgeMs,
        )
        synchronized(lock) {
            playlist = entry
            segment = null
        }
    }

    fun putSegment(
        requestUrl: String,
        effectiveUri: String,
        responseHeaders: Map<String, List<String>>,
        bytes: ByteArray,
    ) {
        if (requestUrl.isEmpty() || bytes.isEmpty()) return
        val entry = CachedResource(
            requestUrl = requestUrl,
            effectiveUri = effectiveUri.ifEmpty { requestUrl },
            responseHeaders = responseHeaders,
            bytes = bytes,
            fetchedAtMs = clockMs(),
            maxAgeMs = MAX_SEGMENT_AGE_MS,
        )
        synchronized(lock) {
            segment = entry
        }
    }

    fun hasFreshPlaylist(requestUrl: String): Boolean {
        val now = clockMs()
        synchronized(lock) {
            val current = playlist ?: return false
            if (current.requestUrl != requestUrl) return false
            val fresh = isFresh(current, now)
            if (!fresh) playlist = null
            return fresh
        }
    }

    /** 一次性取出匹配的 m3u8 或 TS 首片；过期返回 null 并自动清理 */
    fun take(requestUrl: String): CachedResource? {
        val now = clockMs()
        synchronized(lock) {
            val pl = playlist
            if (pl != null && pl.requestUrl == requestUrl) {
                playlist = null
                return if (isFresh(pl, now)) pl else null
            }
            val seg = segment
            if (seg != null && seg.requestUrl == requestUrl) {
                segment = null
                return if (isFresh(seg, now)) seg else null
            }
            return null
        }
    }

    fun clear() {
        synchronized(lock) {
            playlist = null
            segment = null
        }
    }

    private fun isFresh(entry: CachedResource, nowMs: Long): Boolean {
        val age = nowMs - entry.fetchedAtMs
        return age in 0L..entry.maxAgeMs
    }

    companion object {
        const val MIN_PLAYLIST_AGE_MS = 2_000L
        const val MAX_PLAYLIST_AGE_MS = 4_000L
        const val MAX_SEGMENT_AGE_MS = 15_000L

        internal fun playlistMaxAgeMs(targetDurationSec: Int): Long =
            if (targetDurationSec > 0) {
                (targetDurationSec * 1000L).coerceIn(MIN_PLAYLIST_AGE_MS, MAX_PLAYLIST_AGE_MS)
            } else {
                MIN_PLAYLIST_AGE_MS
            }
    }
}
