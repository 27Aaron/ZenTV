package com.zentv.app.data

import com.qq.taf.jce.CctvJceTestCodec
import com.tencent.videolite.android.datamodel.cctvjce.TVProgramInfo
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.util.Random
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * 数据层与节目单的属性测试：信封打包/拆包、gzip 炸弹防护、节目时间窗、
 * URL 拼装安全、时钟格式化。
 */
class DataAndEpgPropertyTest {

    private val transport = JceTransport("0123456789abcdef0123456789abcdef")
    private val client = ProgramClient("0123456789abcdef0123456789abcdef")

    private fun unpackPayload(env: ByteArray, cmd: Int = ProgramClient.CMD): ByteArray {
        val plain = transport.unpackFrame(env, cmd)
        return plain.copyOfRange(JceTransport.JCE_OFFSET, plain.size - 1)
    }

    @Test
    fun programClientEnvelopeRoundTripAndCorruptionRejection() {
        val rng = Random(0xE46E109EL)
        repeat(100) {
            val payload = ByteArray(1 + rng.nextInt(4096)) { rng.nextInt(256).toByte() }
            val env = transport.wrapEnvelope(payload, ProgramClient.CMD)
            assertArrayEquals(payload, unpackPayload(env))

            // 破坏头魔数、尾魔数、总长、cmdId、错误码都必须被拒收
            val badMagic = env.copyOf().apply { this[0] = 0x14 }
            expectIllegalState { unpackPayload(badMagic) }

            val badTail = env.copyOf().apply { this[size - 1] = 0x04 }
            expectIllegalState { unpackPayload(badTail) }

            val badErr = env.copyOf().apply { this[12] = 1 }
            expectIllegalState { unpackPayload(badErr) }

            val badCmd = env.copyOf().apply { this[10] = (this[10].toInt() xor 1).toByte() }
            expectIllegalState { unpackPayload(badCmd) }
        }
    }

    @Test
    fun yspClientSanitizesVkeyRenewInterval() {
        // 正常值原样保留
        assertEquals(14_400L, YspClient.sanitizeRenewIntervalSec(14_400L))
        assertEquals(3_600L, YspClient.sanitizeRenewIntervalSec(3_600L))
        // 字段缺失/非正数：和官方 TVK 一样按 1800 秒兜底，而不是「不续期」
        assertEquals(1_800L, YspClient.DEFAULT_VKEY_RENEW_SEC)
        assertEquals(YspClient.DEFAULT_VKEY_RENEW_SEC, YspClient.sanitizeRenewIntervalSec(0L))
        assertEquals(YspClient.DEFAULT_VKEY_RENEW_SEC, YspClient.sanitizeRenewIntervalSec(-60L))
        // 过小/过大的异常值夹到允许范围
        assertEquals(YspClient.MIN_VKEY_RENEW_SEC, YspClient.sanitizeRenewIntervalSec(1L))
        assertEquals(YspClient.MAX_VKEY_RENEW_SEC, YspClient.sanitizeRenewIntervalSec(7 * 24 * 3600L))
    }

    @Test
    fun programClientRejectsGzipBombOverMaxPlainBytes() {
        // 3 MiB 全零数据 gzip 后只有几 KB，unpack 必须在超过 2 MiB 时果断拒绝
        val hugePayload = ByteArray(JceTransport.MAX_PLAIN_BYTES + 4096)
        val env = transport.wrapEnvelope(hugePayload, ProgramClient.CMD)
        expectIllegalState { transport.unpackFrame(env, ProgramClient.CMD) }
    }

    @Test
    fun programClientFiltersOverflowAndBlankPrograms() {
        val body = CctvJceTestCodec.encodeProgramRecentListResponse(
            errCode = 0,
            intervalSec = 180,
            programInfos = mapOf(
                "600001859" to listOf(
                    TVProgramInfo().apply { title = "溢出节目"; startTimestamp = Long.MAX_VALUE - 5; duration = 100 },
                    TVProgramInfo().apply { title = "   "; programTitle = "  "; startTimestamp = 1700000000; duration = 600 },
                    TVProgramInfo().apply { title = "后一档"; programTitle = "真标题"; startTimestamp = 1700003600; duration = 1800 },
                    TVProgramInfo().apply { title = "前一档"; programTitle = ""; startTimestamp = 1700000000; duration = 1800 },
                ),
            ),
        )
        val wire = CctvJceTestCodec.encodeResponseCommand(
            requestId = -1,
            cmdId = ProgramClient.CMD,
            errCode = 0,
            sUserid = "",
            body = body,
        )
        val guide = client.parsePrograms(wire)
        val list = guide.programs.getValue("600001859")
        assertEquals(listOf("前一档", "真标题"), list.map { it.title })
        assertTrue(list[0].startAt < list[1].startAt)
    }

    @Test
    fun programGuideCurrentNextAndGraceInvariants() {
        // 明确反例：重叠节目 A=[1000..1580], B=[1100..1550] 在 now=1590 时应选更晚结束的 A
        val overlapping = listOf(
            Program("A", 1000, 580),
            Program("B", 1100, 450),
        )
        assertEquals("A", ProgramGuide.pickCurrent(overlapping, 1590)?.title)

        // 溢出保护：startAt + duration 逼近 Long.MAX_VALUE 不回绕成负数
        val huge = listOf(Program("Max", Long.MAX_VALUE - 10, 100))
        assertNotNull(ProgramGuide.pickCurrent(huge, Long.MAX_VALUE - 1))

        // 缓存新鲜期在 elapsedRealtime == 0L 时也生效
        assertTrue(ProgramGuide.isCacheFresh(nowMs = 0L, fetchedAtMs = 0L, ttlSec = 180L))
        assertFalse(ProgramGuide.isCacheFresh(nowMs = 180_000L, fetchedAtMs = 0L, ttlSec = 180L))
        assertFalse(ProgramGuide.isCacheFresh(nowMs = 0L, fetchedAtMs = -1L, ttlSec = 180L))

        // TTL 夹紧属性
        assertEquals(ProgramGuide.DEFAULT_TTL_SEC, ProgramGuide.clampTtl(0))
        assertEquals(ProgramGuide.DEFAULT_TTL_SEC, ProgramGuide.clampTtl(59))
        assertEquals(60L, ProgramGuide.clampTtl(60))
        assertEquals(1800L, ProgramGuide.clampTtl(1800))
        assertEquals(ProgramGuide.DEFAULT_TTL_SEC, ProgramGuide.clampTtl(1801))

        // 单日节目单缓存只允许今天和兜底目标日留下
        assertTrue(ProgramGuide.isDailyDateAllowed("20261206", "20261206", "20261207"))
        assertTrue(ProgramGuide.isDailyDateAllowed("20261207", "20261206", "20261207"))
        assertFalse(ProgramGuide.isDailyDateAllowed("20261205", "20261206", "20261207"))
        assertFalse(ProgramGuide.isDailyDateAllowed("", "20261206", "20261207"))

        // 随机节目表属性测试
        val rng = Random(0xE960001L)
        repeat(300) {
            val base = 1_700_000_000L
            val items = List(1 + rng.nextInt(8)) {
                Program("P$it", base + rng.nextInt(10_000), 60L + rng.nextInt(3600))
            }.sortedBy { it.startAt }
            val now = base + rng.nextInt(12_000)
            val cur = ProgramGuide.pickCurrent(items, now)
            val nxt = ProgramGuide.pickNext(items, now)
            if (cur != null) {
                assertTrue(cur.startAt <= now)
                assertTrue(now < cur.startAt + cur.durationSec + ProgramGuide.ENDED_GRACE_SEC)
            }
            if (nxt != null) {
                assertTrue(nxt.startAt > now)
                if (cur != null) assertNotEquals(cur, nxt)
            }
        }
    }

    @Test
    fun midnightCarryStitchesTheProgramThatCrossesMidnight() {
        // 前一天最后一档 23:53 开播，服务端把跨日节目截在 00:00；今天第一档 01:17
        val yesterdayLast = Program("好戏看浙里", 100_000L, 420L)
        val midnight = yesterdayLast.startAt + yesterdayLast.durationSec
        val nextStartsAt = 100_000L + 84 * 60
        val carry = ProgramGuide.carryProgram(yesterdayLast, nextStartsAt, midnight)
        assertNotNull(carry)
        assertEquals("好戏看浙里", carry!!.title)
        assertEquals(yesterdayLast.startAt, carry.startAt)
        assertEquals(84 * 60L, carry.durationSec)
        // 补出来的这档在 0 点到下一档开始之间能当成「正在播」
        assertEquals("好戏看浙里", ProgramGuide.pickCurrent(listOf(carry), 100_000L + 30 * 60)?.title)

        // 下一档比前一档还早：数据对不上，不拼
        assertNull(ProgramGuide.carryProgram(yesterdayLast, yesterdayLast.startAt - 1, midnight))
        // 超过上限的一夜（前后两份节目单对不上）不拼
        assertNull(
            ProgramGuide.carryProgram(
                yesterdayLast,
                yesterdayLast.startAt + ProgramGuide.MAX_CARRY_SEC + 1,
                midnight,
            ),
        )
        // 前一天最后一档没撑到午夜：这台半夜停播，不硬拼
        assertNull(
            ProgramGuide.carryProgram(
                Program("早收台", 90_000L, 600L),
                nextStartsAt,
                midnight,
            ),
        )
        // 没有前一天的数据
        assertNull(ProgramGuide.carryProgram(null, nextStartsAt, midnight))
        // 开始时间非法的数据
        assertNull(ProgramGuide.carryProgram(Program("坏数据", 0, 600), nextStartsAt, midnight))
    }

    @Test
    fun yspClientUrlAndServerTimeInvariants() {
        val channel = Channel("CCTV1", "600001859", "2024078201", "央视")
        val url = YspClient.buildUrl(
            c = channel,
            defn = "FHD&injected=1",
            ts = 1_700_000_000L,
            ckey = "A".repeat(682),
            flowId = "flow_1",
            estId = "bad&param=1",
            guid = "0123456789abcdef0123456789abcdef",
            randNum = 0.125,
        )
        assertTrue(url.startsWith("https://liveinfo.ysp.cctv.cn/?"))
        val pairs = url.substringAfter('?').split('&')
        // 精确 37 个参数，无参数注入
        assertEquals(37, pairs.size)
        assertTrue(pairs.contains("spacode=23"))
        assertTrue(pairs.contains("defn=fhd"))
        // 保留原始未二次编码的 %3D%0A
        assertTrue(pairs.any { it.startsWith("spvcode=") && it.contains("%3D%0A") })
        assertFalse(url.contains("injected=1"))
        assertFalse(url.contains("bad&param=1"))

        // appendRevoi 保留 fragment
        assertEquals(
            "http://cdn.example/live.m3u8?a=1&revoi=xyz&encrypt=0#top",
            YspClient.appendRevoi("http://cdn.example/live.m3u8?a=1#top", "xyz"),
        )
        assertEquals(
            "http://cdn.example/live.m3u8?revoi=xyz&encrypt=0",
            YspClient.appendRevoi("http://cdn.example/live.m3u8", "xyz"),
        )

        // serverTime 拒绝 0、负数和毫秒级时间戳
        assertFalse(YspClient.isValidServerTime(0L))
        assertFalse(YspClient.isValidServerTime(999_999_999L))
        assertTrue(YspClient.isValidServerTime(1_700_000_000L))
        assertFalse(YspClient.isValidServerTime(1_700_000_000_000L))
    }

    @Test
    fun channelOrderByGroupDeduplicatesAndKeepsGroupsContiguous() {
        val rng = Random(0xC4A4E1L)
        val groupNames = listOf("央视", "卫视", "国际", "其他")
        repeat(200) {
            val raw = List(1 + rng.nextInt(40)) {
                val pid = (600000000 + rng.nextInt(25)).toString()
                Channel("CH$it", pid, "20240000$it", groupNames[rng.nextInt(groupNames.size)])
            }
            val ordered = Channels.orderByGroup(raw)
            // pid 唯一
            assertEquals(ordered.size, ordered.map { it.pid }.toSet().size)
            // 同一分组必须连续出现
            val seenGroups = HashSet<String>()
            var prevGroup: String? = null
            for (ch in ordered) {
                if (ch.group != prevGroup) {
                    assertTrue("group ${ch.group} appeared non-contiguously", seenGroups.add(ch.group))
                    prevGroup = ch.group
                }
            }
        }
    }

    @Test
    fun jceTransportRejectsZeroBytePayload() {
        val emptyFrameEnv = transport.wrapEnvelope(ByteArray(0), CatchupClient.CMD)
        expectIllegalState { transport.unpackFrame(emptyFrameEnv, CatchupClient.CMD) }
    }

    @Test
    fun catchupClientBoundsLruCacheAndKeepsStaleFallback() {
        var nowMs = 1_000_000L
        val catchup = CatchupClient("0123456789abcdef0123456789abcdef") { nowMs }
        fun dummyGuide() = CatchupGuide(
            programs = listOf(CatchupProgram("新闻", 1_700_000_000L, 1800L, true)),
            channelPlayable = true,
        )

        catchup.putCache("p1", dummyGuide())
        assertTrue(catchup.isFresh("p1"))
        assertNotNull(catchup.peek("p1"))

        // 超过 30 分钟新鲜期但还在 12 小时兜底期内：触发后台刷新，同时 peek 仍提供旧数据兜底
        nowMs += CatchupClient.CACHE_TTL_MS + 1_000L
        assertFalse(catchup.isFresh("p1"))
        assertNotNull(catchup.peek("p1"))

        // 超过 12 小时兜底期：淘汰并返回 null
        nowMs += CatchupClient.STALE_FALLBACK_MS
        assertNull(catchup.peek("p1"))

        // 有界 LRU：超过上限自动淘汰最久未访问条目
        for (i in 0 until CatchupClient.MAX_CACHE_ENTRIES + 3) {
            catchup.putCache("ch$i", dummyGuide())
        }
        assertNull(catchup.peek("ch0"))
        assertNull(catchup.peek("ch1"))
        assertNull(catchup.peek("ch2"))
        assertNotNull(catchup.peek("ch${CatchupClient.MAX_CACHE_ENTRIES + 2}"))

        // trim 清空全部缓存
        catchup.trim()
        assertNull(catchup.peek("ch${CatchupClient.MAX_CACHE_ENTRIES + 2}"))

        // 空字节解析返回明确异常而非越界
        expectIllegalState { catchup.parse(ByteArray(0)) }

        // 既能解带 ResponseCommand 外层的回看应答，也能解裸 TVTimeShiftProgramResponse
        val inner = CctvJceTestCodec.encodeTimeShiftProgramResponse(
            errcode = 0,
            programs = listOf(
                CctvJceTestCodec.writableTimeShiftProgram(
                    id = "ignored-id",
                    startTimestamp = 1_700_000_000L,
                    name = "新闻联播",
                    timeShiftFlag = 1,
                    duration = 1800,
                    image = "https://img.example/ignored.jpg",
                ),
            ),
            timeShiftFlag = 1,
        )
        val bareGuide = catchup.parse(inner)
        assertTrue(bareGuide.channelPlayable)
        assertEquals(listOf("新闻联播"), bareGuide.programs.map { it.title })

        val wrapped = CctvJceTestCodec.encodeResponseCommand(cmdId = CatchupClient.CMD, errCode = 0, body = inner)
        val wrappedGuide = catchup.parse(wrapped)
        assertEquals(bareGuide.programs, wrappedGuide.programs)
    }

    @Test
    fun keyedFetchGateDeduplicatesBackoffAndClearsBeforeCallback() {
        var nowMs = 0L
        val gate = KeyedFetchGate(backoffMs = 30_000L) { nowMs }
        val direct = Executor { it.run() }

        // elapsedRealtime == 0L 时失败退避也必须生效
        var callbackSawBackoff = false
        gate.launch(
            key = "k0",
            executor = direct,
            notifyOnFailure = true,
            onError = {},
            onDone = { callbackSawBackoff = gate.isInBackoff("k0") },
        ) { false }
        assertTrue(callbackSawBackoff)
        assertTrue(gate.hasFailed("k0"))
        assertFalse(gate.tryEnter("k0"))

        // 满退避期后放行，成功后清退避
        nowMs = 30_000L
        assertFalse(gate.isInBackoff("k0"))
        var doneCount = 0
        assertTrue(
            gate.launch(
                key = "k0",
                executor = direct,
                onError = {},
                onDone = { doneCount++ },
            ) { true },
        )
        assertEquals(1, doneCount)
        assertFalse(gate.hasFailed("k0"))

        // 在途去重：同 key 不可重入，也不应误报为 isInBackoff
        assertTrue(gate.tryEnter("busy"))
        assertFalse(gate.tryEnter("busy"))
        assertFalse(gate.isInBackoff("busy"))
        gate.complete("busy", succeeded = false)
        assertTrue(gate.isInBackoff("busy"))

        // retainBackoffs 按日期裁剪、clear 全清
        gate.tryEnter("p1:20261205")
        gate.complete("p1:20261205", succeeded = false)
        gate.tryEnter("p1:20261206")
        gate.complete("p1:20261206", succeeded = false)
        gate.retainBackoffs { it.endsWith("20261206") }
        assertFalse(gate.isInBackoff("p1:20261205"))
        assertTrue(gate.isInBackoff("p1:20261206"))
        gate.clear()
        assertFalse(gate.isInBackoff("p1:20261206"))
    }

    @Test
    fun compactChannelsJsonParsesAll53ChannelsAndSkipsBadTuples() {
        val asset = listOf(
            File("src/main/assets/channels.json"),
            File("app/src/main/assets/channels.json"),
        ).first { it.isFile }
        val raw = asset.readText(Charsets.UTF_8)
        // 确认资产里「央视」排在「卫视」之前（Android LinkedHashMap 保持键序）
        assertTrue(raw.indexOf("\"央视\"") in 0 until raw.indexOf("\"卫视\""))

        val channels = Channels.parseChannelsJson(raw)
        assertEquals(53, channels.size)
        val byGroup = channels.groupBy { it.group }
        assertEquals(27, byGroup.getValue("央视").size)
        assertEquals(26, byGroup.getValue("卫视").size)
        assertEquals(Channel("CCTV1", "600001859", "2024078201", "央视"), byGroup.getValue("央视").first())
        assertEquals("CGTN外语纪录频道", byGroup.getValue("央视").last().name)
        assertEquals("北京卫视", byGroup.getValue("卫视").first().name)
        assertEquals("中国教育电视台1频道", byGroup.getValue("卫视").last().name)

        // 坏条目只跳过单条，空分组名归 DEFAULT_GROUP，彻底坏 JSON 退回 FALLBACK
        val mixed = """{"":[["A","100","200"],[null,"101","201"],["B","bad","202"],["C","102"]]}"""
        val parsedMixed = Channels.parseChannelsJson(mixed)
        assertEquals(listOf(Channel("A", "100", "200", Channels.DEFAULT_GROUP)), parsedMixed)
        val parsedFallback = Channels.parseChannelsJson("not json")
        assertEquals(listOf(Channel("CCTV1", "600001859", "2024078201", "央视")), parsedFallback)
    }

    @Test
    fun yspClientDefnAndEstIdValidationWithoutRegex() {
        assertEquals("hd", YspClient.normalizeDefn("  HD  ", "sd"))
        assertEquals("sd", YspClient.normalizeDefn("bad&defn", "sd"))
        assertEquals("sd", YspClient.normalizeDefn("a".repeat(17), "sd"))
        assertEquals("a_12345678901234", YspClient.normalizeDefn("A_12345678901234", "sd"))

        val ch = Channel("CCTV1", "600001859", "2024078201", "央视")
        val okEst = "Ab0+/=%".repeat(10)
        val okUrl = YspClient.buildUrl(ch, "fhd", 1_700_000_000L, "A".repeat(682), "f1", estId = okEst, guid = "g", randNum = 0.5)
        assertTrue(okUrl.contains("&estid=$okEst&"))
        val tooLongEst = "B".repeat(513)
        val fallbackUrl = YspClient.buildUrl(ch, "fhd", 1_700_000_000L, "A".repeat(682), "f1", estId = tooLongEst, guid = "g", randNum = 0.5)
        assertFalse(fallbackUrl.contains(tooLongEst))
    }

    @Test
    fun snapshotInFlightTrackerDeduplicatesSameWaiterAndExactBaosAvoidsExtraCopy() {
        val tracker = SnapshotLoader.InFlightTracker<String>()
        val gen = tracker.enqueue("http://img/1", "view-a")!!
        assertNull(tracker.enqueue("http://img/1", "view-a"))
        assertNull(tracker.enqueue("http://img/1", "view-b"))
        assertEquals(listOf("view-a", "view-b"), tracker.complete("http://img/1", gen))

        val exact = Http.ExactBaos(5).apply { write("hello".toByteArray(Charsets.UTF_8)) }
        assertEquals("hello", exact.toUtf8())
        assertEquals("hello", exact.takeBytes().toString(Charsets.UTF_8))
    }

    @Test
    fun programGuideSnapshotUrlStillPrefersCurrentProgramOverEarlierEndedCover() {
        val field = ProgramGuide::class.java.getDeclaredField("programs").apply { isAccessible = true }
        val prev = field.get(ProgramGuide)
        try {
            field.set(
                ProgramGuide,
                mapOf(
                    "p1" to listOf(
                        Program("已结束", 1000L, 600L, "https://img.example/old.jpg"),
                        Program("正在播", 1600L, 600L, "https://img.example/now.jpg"),
                    ),
                ),
            )
            assertEquals("https://img.example/now.jpg", ProgramGuide.snapshotUrl("p1", 1800L))
            // 当前档无图时仍回退到列表里的有效地址
            assertEquals("https://img.example/old.jpg", ProgramGuide.snapshotUrl("p1", 3000L))
        } finally {
            field.set(ProgramGuide, prev)
        }
    }

    @Test
    fun yspClientPrewarmServerTimeJoinsInFlightCalibrationWithoutDuplicateFetch() {
        val nowMs = AtomicLong(1_000L)
        val fetchCount = AtomicInteger(0)
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val expectedTime = 1_798_526_400L
        YspClient.resetCalibrationForTest()
        try {
            YspClient.elapsedRealtimeMs = { nowMs.get() }
            YspClient.checktimeFetcher = {
                fetchCount.incrementAndGet()
                started.countDown()
                assertTrue(release.await(2, TimeUnit.SECONDS))
                expectedTime
            }

            // 后台并行预热对时
            YspClient.prewarmServerTimeAsync { task -> Thread(task).start() }
            assertTrue(started.await(2, TimeUnit.SECONDS))
            // 重复预热应被去重
            YspClient.prewarmServerTimeAsync { it.run() }

            // 首次 serverTime 应汇合在途预热结果，而不是再发第二次请求或回落到本地时间
            val resolved = AtomicLong(-1L)
            val done = CountDownLatch(1)
            Thread {
                resolved.set(YspClient.serverTime())
                done.countDown()
            }.start()
            Thread.sleep(30)
            assertEquals(1, fetchCount.get())
            release.countDown()
            assertTrue(done.await(2, TimeUnit.SECONDS))
            assertEquals(expectedTime, resolved.get())
            assertEquals(1, fetchCount.get())

            // 10 分钟有效期内直接外推，不再触发网络请求
            nowMs.addAndGet(5_000L)
            assertEquals(1_798_526_405L, YspClient.serverTime())
            assertEquals(1, fetchCount.get())
        } finally {
            YspClient.resetCalibrationForTest()
        }
    }

    @Test
    fun timeFormatAndProgramCoveringHelpersHandleEdgeCases() {
        val utcPlus8 = 8 * 3600 * 1000
        val utcMinus5 = -5 * 3600 * 1000
        assertEquals("08:00", formatClock(0L, utcPlus8))
        assertEquals("08:00:05", formatClock(5L, utcPlus8, includeSeconds = true))
        assertEquals("19:00", formatClock(0L, utcMinus5))
        assertEquals("23:59", formatClock(-1L, 0))
        assertEquals("23:59:59", formatClock(-1L, 0, includeSeconds = true))
        assertEquals("08:00 - 09:30", formatTimeRange(0L, 90 * 60L, utcPlus8))
        assertEquals(Long.MAX_VALUE, safeAdd(Long.MAX_VALUE - 5L, 100L))

        val p = Program("新闻", 1_000L, 600L)
        assertEquals(1_600L, p.endAt)
        assertTrue(p.covers(1_000L))
        assertTrue(p.covers(1_599L))
        assertFalse(p.covers(1_600L))

        val guide = CatchupGuide(
            programs = listOf(
                CatchupProgram("A", 1_000L, 600L, true),
                CatchupProgram("B", 1_500L, 600L, true),
            ),
            channelPlayable = true,
        )
        assertEquals("B", guide.findCovering(1_550L)?.title)
        assertEquals(1, guide.indexOfCovering(1_550L))
        assertNull(guide.findCovering(999L))
        assertEquals(-1, guide.indexOfCovering(999L))

        assertTrue(Http.isHttpUrl("http://example.com"))
        assertTrue(Http.isHttpUrl("https://example.com"))
        assertFalse(Http.isHttpUrl("file:///etc/passwd"))
    }

    private fun expectIllegalState(block: () -> Unit) {
        try {
            block()
            fail("应该抛 IllegalStateException")
        } catch (_: IllegalStateException) {
        }
    }
}
