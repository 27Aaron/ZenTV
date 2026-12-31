package com.zentv.app.player

import com.zentv.app.player.CatchupPlaylistRewriter.Companion.LIVE_TRAIL_SEC
import com.zentv.app.player.CatchupPlaylistRewriter.Companion.MAX_PLAYLIST_SEGMENTS
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 回看播放列表改写：锚定序号、朝直播头外推、VOD 输出与透传兜底 */
class CatchupPlaylistRewriterTest {

    private val playlistUri = "http://cdn.example/tcloud/abc/list.m3u8"

    companion object {
        /** 2026-12-08T12:00:00+08:00（= 04:00:00Z）的 epoch 毫秒：上游窗口锚在这里 */
        private const val ANCHOR_MS = 1_796_702_400_000L

        /** 铸列表的时刻：锚点之后 2 小时（服务器会把窗口铸在回看起点附近，现在在这里看直播） */
        private const val NOW_SEC = ANCHOR_MS / 1000 + 2 * 3600L
    }

    /**
     * 上游列表：3 片，序号 1786988000 起，PDT 从 12:00:00+08:00 起，片长 6.0/7.0/6.5（均值 6.5 秒）。
     * 服务端按回看起点铸的窗口就长这样：第一片落在回看点附近，只盖住几十秒。
     */
    private fun upstream(): String = buildList {
        add("#EXTM3U")
        add("#EXT-X-VERSION:3")
        add("#EXT-X-TARGETDURATION:12")
        add("#EXT-X-MEDIA-SEQUENCE:1786988000")
        add("#EXT-X-PROGRAM-DATE-TIME:2026-12-08T12:00:00+08:00")
        add("#EXTINF:6.000,")
        add("83vod/path/0-47-1786988000.ts?timeshift=1&starttime=1")
        add("#EXT-X-PROGRAM-DATE-TIME:2026-12-08T12:00:06+08:00")
        add("#EXTINF:7.000,")
        add("83vod/path/0-47-1786988001.ts?timeshift=1&starttime=1")
        add("#EXT-X-PROGRAM-DATE-TIME:2026-12-08T12:00:13+08:00")
        add("#EXTINF:6.500,")
        add("83vod/path/0-47-1786988002.ts?timeshift=1&starttime=1")
    }.joinToString("\n") + "\n"

    @Test
    fun programDateTimeParsesOffsetsAndFractions() {
        val utcMs = CatchupPlaylistRewriter.parseProgramDateTime("2026-12-08T04:00:00Z")
        val utcFractionMs = CatchupPlaylistRewriter.parseProgramDateTime("2026-12-08T04:00:00.000Z")
        val plus08FractionMs = CatchupPlaylistRewriter.parseProgramDateTime("2026-12-08T12:00:06.500+08:00")
        val microsecCompactOffset = CatchupPlaylistRewriter.parseProgramDateTime("2026-12-08T12:00:06.500123+0800")
        val singleDigitFrac = CatchupPlaylistRewriter.parseProgramDateTime("2026-12-08T04:00:00.5Z")
        assertEquals(ANCHOR_MS, utcMs)
        assertEquals(ANCHOR_MS, utcFractionMs)
        assertEquals(ANCHOR_MS + 6_500, plus08FractionMs)
        assertEquals(ANCHOR_MS + 6_500, microsecCompactOffset)
        assertEquals(ANCHOR_MS + 500, singleDigitFrac)
        // 纯整数历法边界：Unix 纪元、闰年 2/29、负时区偏移、无时区、世纪平年 2100
        assertEquals(0L, CatchupPlaylistRewriter.parseProgramDateTime("1970-01-01T00:00:00Z"))
        assertEquals(1_709_251_199_999L, CatchupPlaylistRewriter.parseProgramDateTime("2024-02-29T23:59:59.999Z"))
        assertEquals(1_709_251_200_000L, CatchupPlaylistRewriter.parseProgramDateTime("2024-03-01T00:00:00Z"))
        assertEquals(ANCHOR_MS, CatchupPlaylistRewriter.parseProgramDateTime("2026-12-07T23:00:00-05:00"))
        assertEquals(ANCHOR_MS, CatchupPlaylistRewriter.parseProgramDateTime("2026-12-08T04:00:00"))
        assertEquals(4_107_542_400_000L, CatchupPlaylistRewriter.parseProgramDateTime("2100-03-01T00:00:00Z"))
        assertNull(CatchupPlaylistRewriter.parseProgramDateTime("not-a-date"))
        assertNull(CatchupPlaylistRewriter.parseProgramDateTime("2026-12-08 12:00:00"))
        assertNull(CatchupPlaylistRewriter.parseProgramDateTime("2026-12-08T12:00:00+25:00"))
        assertNull(CatchupPlaylistRewriter.parseProgramDateTime("2026-12-08T12:00:00+08:60"))
        assertNull(CatchupPlaylistRewriter.parseProgramDateTime("2026-12-08T12:00:00.Z"))
        assertNull(CatchupPlaylistRewriter.parseProgramDateTime("2026-12-08T12:00:00Zextra"))
    }

    @Test
    fun rewritesIntoVodEndingAtLiveEdge() {
        // 回看起点 = 锚点（服务端把窗口铸在起点附近）：起点从锚点前 1 片开始
        val startAtSec = ANCHOR_MS / 1000
        val rewriter = CatchupPlaylistRewriter(startAtSec) { NOW_SEC }
        val result = rewriter.rewrite(upstream().toByteArray(), playlistUri)

        assertFalse(result.atLiveEdge)
        val text = String(result.bytes, Charsets.UTF_8)
        assertTrue("应有 ENDLIST", text.contains("#EXT-X-ENDLIST"))
        assertTrue("应有 MEDIA-SEQUENCE", text.contains("#EXT-X-MEDIA-SEQUENCE:"))
        // 起点：锚点前 1 片；终点：铸列表时刻之前 40 秒，floor(7160000/6500) = 1101 片之后
        val expectedStart = 1786988000L - 1
        val expectedEnd = 1786988000L + (2 * 3600 - LIVE_TRAIL_SEC) * 1000 / 6500
        assertEquals(expectedStart, result.firstSequence)
        assertEquals(expectedEnd - expectedStart + 1, result.segmentCount.toLong())
        // 上游窗口里的分片保持原序号，且补全成绝对地址
        assertTrue(
            "应包含改写序号的绝对地址",
            text.contains("http://cdn.example/tcloud/abc/83vod/path/0-47-$expectedStart.ts?timeshift=1&starttime=1"),
        )
        assertTrue(text.contains("0-47-1786988002.ts"))
        // 窗口之外的历史分片按第一片的模板外推
        assertTrue(text.contains("0-47-${expectedEnd - 100}.ts"))
        assertTrue("应以 ENDLIST 结尾", text.trimEnd().endsWith("#EXT-X-ENDLIST"))
    }

    @Test
    fun capsVeryLongWindows() {
        // 起点在锚点处、现在在 40 小时之后：理论 22150+ 片，超上限就封顶
        val startAtSec = ANCHOR_MS / 1000
        val nowSec = ANCHOR_MS / 1000 + 40 * 3600L
        val rewriter = CatchupPlaylistRewriter(startAtSec) { nowSec }
        val result = rewriter.rewrite(upstream().toByteArray(), playlistUri)
        assertEquals(MAX_PLAYLIST_SEGMENTS.toLong(), result.segmentCount.toLong())
        assertEquals(1786988000L - 1, result.firstSequence)
        // 精确字节分配不可带尾部 NUL 填充
        val text = String(result.bytes, Charsets.UTF_8)
        assertFalse(text.contains('\u0000'))
        assertTrue(text.endsWith("#EXT-X-ENDLIST\n"))
    }

    @Test
    fun passesThroughWhenStartBeyondLiveEdge() {
        // 「现在」还在锚点附近，回看起点却在未来：没有历史内容，原样透传
        val rewriter = CatchupPlaylistRewriter(ANCHOR_MS / 1000 + 3600) { ANCHOR_MS / 1000 }
        val upstreamBytes = upstream().toByteArray()
        val result = rewriter.rewrite(upstreamBytes, playlistUri)
        assertTrue(result.atLiveEdge)
        assertTrue(upstreamBytes.contentEquals(result.bytes))
    }

    @Test
    fun passesThroughWithoutAnchor() {
        val noPdt = upstream().lines()
            .filterNot { it.startsWith("#EXT-X-PROGRAM-DATE-TIME") }
            .joinToString("\n")
        val rewriter = CatchupPlaylistRewriter(NOW_SEC - 3600) { NOW_SEC }
        assertTrue(rewriter.rewrite(noPdt.toByteArray(), playlistUri).atLiveEdge)
        assertTrue(rewriter.rewrite("garbage".toByteArray(), playlistUri).atLiveEdge)
    }

    @Test
    fun sequenceArithmeticRoundsOutward() {
        val rewriter = CatchupPlaylistRewriter(ANCHOR_MS / 1000 - 60) { NOW_SEC }
        rewriter.rewrite(upstream().toByteArray(), playlistUri)
        // 锚点序号 1786988000 对应 12:00:00；往前 60 秒 = 往前 ceil(60000/6500) = 10 片
        assertEquals(1786988000L - 10, rewriter.sequenceForTime(ANCHOR_MS - 60_000))
        // 往后 60 秒 = 往后 floor(60000/6500) = 9 片
        assertEquals(1786988000L + 9, rewriter.sequenceForTime(ANCHOR_MS + 60_000))
    }

    @Test
    fun sequenceRewriteKeepsQueryAndSkipsNonNumericTsSegments() {
        fun singleSegmentPlaylist(segmentUri: String): ByteArray = buildList {
            add("#EXTM3U")
            add("#EXT-X-VERSION:3")
            add("#EXT-X-TARGETDURATION:10")
            add("#EXT-X-MEDIA-SEQUENCE:100")
            add("#EXT-X-PROGRAM-DATE-TIME:2026-12-08T12:00:00+08:00")
            add("#EXTINF:6.000,")
            add(segmentUri)
        }.joinToString("\n", postfix = "\n").toByteArray()

        // 路径前置含无数字的 .ts 时仍能命中后续 -<digits>.ts，并完整保留查询串
        val rewriter = CatchupPlaylistRewriter(ANCHOR_MS / 1000) { NOW_SEC }
        val result = rewriter.rewrite(singleSegmentPlaylist("foo.ts/0-47-100.ts?k=1"), playlistUri)
        assertFalse(result.atLiveEdge)
        val text = String(result.bytes, Charsets.UTF_8)
        assertTrue(text.contains("http://cdn.example/tcloud/abc/foo.ts/0-47-99.ts?k=1"))
        assertTrue(text.contains("http://cdn.example/tcloud/abc/foo.ts/0-47-101.ts?k=1"))

        // 缺少合法 -<digits>.ts 模板时原样透传
        assertTrue(rewriter.rewrite(singleSegmentPlaylist("-.ts"), playlistUri).atLiveEdge)
        assertTrue(rewriter.rewrite(singleSegmentPlaylist("chunk.ts"), playlistUri).atLiveEdge)
    }

    @Test
    fun absolutizesRelativeUris() {
        assertEquals(
            "http://cdn.example/a/b.ts",
            CatchupPlaylistRewriter.absolutize("b.ts", "http://cdn.example/a/list.m3u8"),
        )
        assertEquals(
            "http://cdn.example/x/b.ts",
            CatchupPlaylistRewriter.absolutize("/x/b.ts", "http://cdn.example/a/list.m3u8"),
        )
        assertEquals(
            "https://other.example/c.ts",
            CatchupPlaylistRewriter.absolutize("https://other.example/c.ts", playlistUri),
        )
        // 查询串里带 base64 斜杠（estid/revoi）时不能把相对路径拼进 query
        assertEquals(
            "http://cdn.example/a/83vod/0-47-1.ts?timeshift=1",
            CatchupPlaylistRewriter.absolutize(
                "83vod/0-47-1.ts?timeshift=1",
                "http://cdn.example/a/list.m3u8?estid=abc/def+ghi=&revoi=x/y#frag",
            ),
        )
        assertEquals(
            "http://cdn.example/x/b.ts",
            CatchupPlaylistRewriter.absolutize("/x/b.ts", "http://cdn.example?estid=a/b"),
        )
    }

    @Test
    fun rewritePreservesBasePathWhenPlaylistQueryHasSlashes() {
        val startAtSec = ANCHOR_MS / 1000
        val rewriter = CatchupPlaylistRewriter(startAtSec) { NOW_SEC }
        val queryWithSlashes = "$playlistUri?estid=zg+Ym/3rN==&revoi=a/b/c"
        val result = rewriter.rewrite(upstream().toByteArray(), queryWithSlashes)
        assertFalse(result.atLiveEdge)
        val text = String(result.bytes, Charsets.UTF_8)
        assertTrue(text.contains("http://cdn.example/tcloud/abc/83vod/path/0-47-1786988000.ts?timeshift=1&starttime=1"))
        assertTrue(text.contains("http://cdn.example/tcloud/abc/83vod/path/0-47-1786987999.ts?timeshift=1&starttime=1"))
        assertFalse("相对分片地址绝不能落进播放列表查询串里", text.contains("estid="))
    }

    @Test
    fun passesThroughWhenTemplateLacksSequencePattern() {
        val noSeq = buildList {
            add("#EXTM3U")
            add("#EXT-X-VERSION:3")
            add("#EXT-X-TARGETDURATION:10")
            add("#EXT-X-MEDIA-SEQUENCE:100")
            add("#EXT-X-PROGRAM-DATE-TIME:2026-12-08T12:00:00+08:00")
            add("#EXTINF:6.000,")
            add("chunk_without_dash.ts")
        }.joinToString("\n") + "\n"
        val bytes = noSeq.toByteArray()
        val rewriter = CatchupPlaylistRewriter(ANCHOR_MS / 1000) { NOW_SEC }
        val result = rewriter.rewrite(bytes, playlistUri)
        assertTrue(result.atLiveEdge)
        assertTrue(bytes.contentEquals(result.bytes))
    }
}
