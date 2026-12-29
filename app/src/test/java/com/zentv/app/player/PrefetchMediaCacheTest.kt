package com.zentv.app.player

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicLong

class PrefetchMediaCacheTest {

    @Test
    fun hlsPrefetchParserMatchesExoPlayerLiveStartSegmentRule() {
        // 6 片 × 6s = 36s，3 × TARGETDURATION(6s) = 18s → startUs = 18s → 第 4 片（index 3）
        val sixSegs = """
            #EXTM3U
            #EXT-X-VERSION:3
            #EXT-X-TARGETDURATION:6
            #EXT-X-MEDIA-SEQUENCE:100
            #EXTINF:6.000,
            0-47-100.ts
            #EXTINF:6.000,
            0-47-101.ts
            #EXTINF:6.000,
            0-47-102.ts
            #EXTINF:6.000,
            0-47-103.ts
            #EXTINF:6.000,
            0-47-104.ts
            #EXTINF:6.000,
            0-47-105.ts
        """.trimIndent().toByteArray(Charsets.UTF_8)

        val parsed6 = HlsPrefetchParser.parseStartSegment(
            sixSegs,
            "http://edge.cdn.test/live/ch1/index.m3u8?vkey=abc",
        )
        assertNotNull(parsed6)
        assertEquals(6, parsed6?.targetDurationSec)
        assertEquals("http://edge.cdn.test/live/ch1/0-47-103.ts", parsed6?.startSegmentUrl)

        // 3 片 × 6s = 18s，总时长 <= 3 × TARGETDURATION → 落到第 1 片（index 0）
        val threeSegs = """
            #EXTM3U
            #EXT-X-TARGETDURATION:6
            #EXTINF:6.0,
            /abs/seg-1.ts?tok=1
            #EXTINF:6.0,
            /abs/seg-2.ts?tok=1
            #EXTINF:6.0,
            /abs/seg-3.ts?tok=1
        """.trimIndent().toByteArray(Charsets.UTF_8)

        val parsed3 = HlsPrefetchParser.parseStartSegment(
            threeSegs,
            "http://edge.cdn.test/live/ch1/index.m3u8",
        )
        assertEquals("http://edge.cdn.test/abs/seg-1.ts?tok=1", parsed3?.startSegmentUrl)
    }

    @Test
    fun hlsPrefetchParserHandlesExtXStartAndSkipsMasterPlaylists() {
        val withStart = """
            #EXTM3U
            #EXT-X-TARGETDURATION:4
            #EXT-X-START:TIME-OFFSET=-8.0
            #EXTINF:4.0,
            seg0.ts
            #EXTINF:4.0,
            seg1.ts
            #EXTINF:4.0,
            seg2.ts
            #EXTINF:4.0,
            seg3.ts
        """.trimIndent().toByteArray(Charsets.UTF_8)
        val parsed = HlsPrefetchParser.parseStartSegment(withStart, "https://cdn.test/a/b.m3u8")
        // 总长 16s，TIME-OFFSET=-8s → 目标 8s → seg2.ts
        assertEquals("https://cdn.test/a/seg2.ts", parsed?.startSegmentUrl)

        val master = """
            #EXTM3U
            #EXT-X-STREAM-INF:BANDWIDTH=4000000
            fhd.m3u8
        """.trimIndent().toByteArray(Charsets.UTF_8)
        assertNull(HlsPrefetchParser.parseStartSegment(master, "https://cdn.test/master.m3u8"))
    }

    @Test
    fun prefetchMediaCacheServesOneShotWithinTtlAndClearsStaleSegmentOnOverwrite() {
        val nowMs = AtomicLong(10_000L)
        val cache = PrefetchMediaCache { nowMs.get() }
        val plBytes = "#EXTM3U\n".toByteArray(Charsets.UTF_8)
        val tsBytes = byteArrayOf(0x47, 0x40, 0x00, 0x10)

        cache.putPlaylist(
            requestUrl = "http://origin/live.m3u8",
            effectiveUri = "http://edge/live.m3u8",
            responseHeaders = mapOf("Content-Type" to listOf("application/vnd.apple.mpegurl")),
            bytes = plBytes,
            targetDurationSec = 6,
        )
        cache.putSegment(
            requestUrl = "http://edge/seg.ts",
            effectiveUri = "http://edge/seg.ts",
            responseHeaders = emptyMap(),
            bytes = tsBytes,
        )

        assertTrue(cache.hasFreshPlaylist("http://origin/live.m3u8"))
        // 3s 后仍在 4s 有效期内：一次性消费，二次 take 返回 null
        nowMs.set(13_000L)
        val hitPl = cache.take("http://origin/live.m3u8")
        assertNotNull(hitPl)
        assertEquals("http://edge/live.m3u8", hitPl?.effectiveUri)
        assertArrayEquals(plBytes, hitPl?.bytes)
        assertNull(cache.take("http://origin/live.m3u8"))
        assertFalse(cache.hasFreshPlaylist("http://origin/live.m3u8"))

        // 首片 10s 后仍在 15s 有效期内：一次性消费
        nowMs.set(20_000L)
        val hitTs = cache.take("http://edge/seg.ts")
        assertArrayEquals(tsBytes, hitTs?.bytes)
        assertNull(cache.take("http://edge/seg.ts"))

        // 覆盖新 m3u8 会同步清掉旧首片；超期 m3u8 自动失效
        cache.putSegment("http://edge/old.ts", "http://edge/old.ts", emptyMap(), tsBytes)
        cache.putPlaylist("http://origin/new.m3u8", "http://edge/new.m3u8", emptyMap(), plBytes, targetDurationSec = 2)
        assertNull(cache.take("http://edge/old.ts"))
        nowMs.set(22_001L)
        assertFalse(cache.hasFreshPlaylist("http://origin/new.m3u8"))
        assertNull(cache.take("http://origin/new.m3u8"))
    }
}
