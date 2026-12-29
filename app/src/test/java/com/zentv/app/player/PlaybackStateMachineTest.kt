package com.zentv.app.player

import com.zentv.app.data.YspClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random

/**
 * 播放状态机的属性测试与历史缺陷回归测试。
 *
 * 覆盖：
 * - RetryBackoff：60 秒退避必达、等待本身不重置连败计数、连续播放 >= 30s 才重置；
 * - PausableTimer：首帧看门狗在任意暂停/恢复序列下绝不计入暂停时间；
 * - StreamGeneration：取消在途换画质/换台时不破坏当前活跃流的看门狗监听；
 * - QualityState：多跳切换保留初始稳定档与 switchApplied、仅在出画后才持久化；
 * - IntentSanitizer：对任意外部不可信 extras 保持长度与字符集不变量。
 */
class PlaybackStateMachineTest {

    @Test
    fun retryBackoffReaches60sAndNeverResetsWithoutPlayback() {
        val rng = Random(0xBAC0FF01L)
        repeat(200) {
            val backoff = RetryBackoff()
            var now = rng.nextInt(100_000).toLong()
            val expected = listOf(0L, 0L, 15_000L, 30_000L, 60_000L, 60_000L, 60_000L)
            for (want in expected) {
                val delay = backoff.onFailure(now)
                assertEquals(want, delay)
                // 模拟真实断网：等完退避 + 随机 1~20 秒的网络/看门狗耗时，中间从未触发 onPlaying
                now += delay + 1_000L + rng.nextInt(20_000)
            }
        }
    }

    @Test
    fun retryBackoffResetsOnlyAfter30sContinuousPlayback() {
        val backoff = RetryBackoff()
        assertEquals(0L, backoff.onFailure(1_000L))
        assertEquals(0L, backoff.onFailure(2_000L))
        assertEquals(15_000L, backoff.onFailure(3_000L))

        // 播了 29.999 秒就断了：不算稳定播放，继续走到 30s 档
        backoff.onPlaying(20_000L)
        assertEquals(30_000L, backoff.onFailure(49_999L))

        // 播满 30 秒后再断：算新故障，回到第 1 次立刻重连
        backoff.onPlaying(80_000L)
        assertEquals(0L, backoff.onFailure(110_000L))
    }

    @Test
    fun pausableTimerCountsOnlyActiveTimeAcrossRandomPauseSequences() {
        // 形式不变量：任意次 pause/resume 后，累计活跃（未暂停）时间精确等于 timeoutMs
        val rng = Random(0x714E0001L)
        repeat(300) {
            val timeout = 1_000L + rng.nextInt(20_000)
            val timer = PausableTimer()
            var now = rng.nextInt(10_000).toLong()
            val startRunning = rng.nextBoolean()
            var scheduledDelay = timer.arm(now, timeout, startRunning)
            var running = startRunning
            var activeConsumed = 0L

            repeat(40) {
                if (!running) {
                    // 暂停任意长时间（甚至远超 timeout，覆盖之前的 Bug #2）
                    now += rng.nextInt(100_000).toLong()
                    scheduledDelay = timer.resume(now)
                    assertNotNull(scheduledDelay)
                    assertEquals(timeout - activeConsumed, scheduledDelay!!)
                    running = true
                } else {
                    val remaining = scheduledDelay!!
                    if (remaining <= 1L) return@repeat
                    val step = rng.nextInt(remaining.toInt())
                    now += step
                    activeConsumed += step
                    timer.pause(now)
                    running = false
                    scheduledDelay = null
                }
            }
            if (!running) {
                now += 60_000L
                scheduledDelay = timer.resume(now)
            }
            assertEquals(timeout, activeConsumed + scheduledDelay!!)
            assertEquals(scheduledDelay, timer.currentDelayMs(now))
        }
    }

    @Test
    fun pausableTimerCurrentDelayMsTracksRemainingAndClampsPastDeadline() {
        val timer = PausableTimer()
        assertNull(timer.currentDelayMs(1_000L))

        // 暂停态武装：暂停期间不返回剩余延迟
        assertNull(timer.arm(1_000L, 15_000L, isRunning = false))
        assertNull(timer.currentDelayMs(5_000L))

        // 恢复运行：按截止点返回精确剩余时长
        assertEquals(15_000L, timer.resume(5_000L))
        assertEquals(15_000L, timer.currentDelayMs(5_000L))
        assertEquals(10_000L, timer.currentDelayMs(10_000L))

        // 超过截止点（例如看门狗在无缝切换窗口内已过期被忽略）：钳位为 1ms 以便立即补检
        assertEquals(1L, timer.currentDelayMs(20_000L))
        assertEquals(1L, timer.currentDelayMs(25_000L))

        // 再次暂停与解除武装均返回 null
        timer.pause(12_000L)
        assertNull(timer.currentDelayMs(15_000L))
        timer.disarm()
        assertNull(timer.currentDelayMs(15_000L))
    }

    @Test
    fun streamGenerationKeepsAppliedCurrentAfterCancelPendingSwitch() {
        val rng = Random(0x6E4E0002L)
        repeat(200) {
            val gen = StreamGeneration()
            val g1 = gen.beginLoad()
            assertTrue(gen.isResolveCurrent(g1))
            assertFalse(gen.isAppliedCurrent())

            gen.onApplied(g1)
            assertTrue(gen.isAppliedCurrent())

            // 连续发起若干次无缝切换并取消：在途旧取流全部作废，当前已挂流保持活跃且标签代数不变
            val staleGens = mutableListOf<Int>()
            repeat(1 + rng.nextInt(5)) {
                staleGens += gen.beginSwitch()
                assertFalse(gen.isAppliedCurrent())
            }
            gen.cancelPendingSwitch()
            assertTrue("cancelPendingSwitch 后当前流必须保持活跃", gen.isAppliedCurrent())
            assertEquals("cancelPendingSwitch 不应篡改已挂流的 appliedGeneration", g1, gen.appliedGeneration)
            for (stale in staleGens) {
                assertFalse("已取消的在途取流 $stale 不应再有效", gen.isResolveCurrent(stale))
            }

            // 取消切换后以原 appliedGeneration 原地重挂（解码器换人/重建 Surface）仍保持活跃
            gen.onApplied(gen.appliedGeneration)
            assertTrue(gen.isAppliedCurrent())
            assertFalse(gen.renderedSinceApply)
            assertFalse(gen.playingReported)

            // stop 后一切失效
            gen.stop()
            assertFalse(gen.isAppliedCurrent())
            assertFalse(gen.itemApplied)
        }
    }

    @Test
    fun streamGenerationReportsPlayingExactlyOnceAcrossSwitchRaces() {
        // 场景 1：正常起播，首帧只上报一次，重复回调或后续对账不重复上报
        val normal = StreamGeneration()
        val g1 = normal.beginLoad()
        assertFalse(normal.onFirstFrameRendered())
        normal.onApplied(g1)
        assertTrue(normal.onFirstFrameRendered())
        assertTrue(normal.renderedSinceApply)
        assertTrue(normal.playingReported)
        assertFalse(normal.onFirstFrameRendered())
        assertFalse(normal.consumePendingPlayingReport())

        // 场景 2：稳态播放后发生静默续期失败或 DRM 回退，取消切换绝不可重复触发 onPlaying
        normal.beginSwitch()
        normal.cancelPendingSwitch()
        assertFalse(normal.consumePendingPlayingReport())

        // 场景 3：起播尚未出帧时发起无缝切换，旧流在窗口内出首帧；取消切换后恰好补发一次 onPlaying
        val race = StreamGeneration()
        val r1 = race.beginLoad()
        race.onApplied(r1)
        race.beginSwitch()
        assertFalse("切换窗口内暂不上报", race.onFirstFrameRendered())
        assertTrue("切换窗口内已出帧必须记下来，避免取消后看门狗误杀硬解", race.renderedSinceApply)
        assertFalse(race.playingReported)
        race.cancelPendingSwitch()
        assertTrue("取消切换后应恰好补发一次 onPlaying", race.consumePendingPlayingReport())
        assertTrue(race.playingReported)
        assertFalse("补发后不得再次触发", race.consumePendingPlayingReport())

        // 场景 4：随机状态序列不变量 —— 每挂一路新流，对外上报 onPlaying 总次数绝不超过 1 次
        val rng = Random(0xF1F57001L)
        repeat(300) {
            val gen = StreamGeneration()
            var reportsForCurrentApply = 0
            var pendingResolve: Int? = null
            repeat(50) {
                when (rng.nextInt(7)) {
                    0 -> {
                        pendingResolve = gen.beginLoad()
                        reportsForCurrentApply = 0
                    }
                    1 -> pendingResolve = gen.beginSwitch()
                    2 -> {
                        val g = pendingResolve
                        if (g != null && gen.isResolveCurrent(g)) {
                            gen.onApplied(g)
                            reportsForCurrentApply = 0
                        }
                    }
                    3 -> gen.cancelPendingSwitch()
                    4 -> {
                        if (gen.onFirstFrameRendered()) reportsForCurrentApply++
                    }
                    5 -> {
                        if (gen.consumePendingPlayingReport()) reportsForCurrentApply++
                    }
                    6 -> {
                        gen.stop()
                        pendingResolve = null
                        reportsForCurrentApply = 0
                    }
                }
                assertTrue("同一路已挂流 onPlaying 不得超过 1 次", reportsForCurrentApply <= 1)
                if (gen.isAppliedCurrent() && gen.renderedSinceApply) {
                    if (gen.consumePendingPlayingReport()) reportsForCurrentApply++
                    assertEquals("活跃且已出帧的流最终必须恰好上报 1 次", 1, reportsForCurrentApply)
                }
            }
        }
    }

    @Test
    fun qualityStatePreservesMultiHopAppliedFlagAndOnlyPersistsOnPlaying() {
        val rng = Random(0xFA11BAC0L)
        val tiers = listOf("fhd", "hd", "sd", "ld")

        // 明确反例回归：fhd -> hd（已 apply 顶掉旧流）-> sd（resolve 失败），必须 reload 回 fhd
        val q = QualityState("fhd")
        q.onPlaying("fhd")
        q.beginSwitch("fhd")
        q.onDefinitions("hd") // switchApplied = true
        q.beginSwitch("hd") // 多跳到 sd
        val decision = q.onFailure(isPlaying = true)
        assertNotNull(decision)
        assertEquals("fhd", decision!!.targetFn)
        assertTrue("多跳前已顶掉旧流，回退必须重新起播", decision.needsReload)

        // 随机序列不变量检查
        repeat(300) {
            val state = QualityState("fhd")
            var requested = "fhd"
            var isPlaying = true
            var everAppliedDuringSwitch = false

            repeat(30) {
                when (rng.nextInt(5)) {
                    0 -> { // 切画质
                        val target = tiers[rng.nextInt(tiers.size)]
                        if (state.isStableTarget(target)) {
                            val cancel = state.cancelToStable(isPlaying)
                            if (cancel != null) {
                                if (everAppliedDuringSwitch || !isPlaying) assertTrue(cancel.needsReload)
                                requested = cancel.targetFn
                                everAppliedDuringSwitch = false
                            }
                        } else {
                            state.beginSwitch(requested)
                            requested = target
                        }
                    }
                    1 -> { // onDefinitions
                        val serverFn = tiers[rng.nextInt(tiers.size)]
                        val wasSwitching = state.revertFn != null
                        state.onDefinitions(serverFn)
                        if (wasSwitching) everAppliedDuringSwitch = true
                    }
                    2 -> { // onPlaying
                        val saved = state.onPlaying(requested)
                        if (saved != null) assertEquals(requested, saved)
                        isPlaying = true
                        everAppliedDuringSwitch = false
                    }
                    3 -> { // onFailure
                        val rev = state.onFailure(isPlaying)
                        if (rev != null) {
                            if (everAppliedDuringSwitch || !isPlaying) assertTrue(rev.needsReload)
                            requested = rev.targetFn
                            everAppliedDuringSwitch = false
                        } else {
                            isPlaying = false
                        }
                    }
                    4 -> { // clearPendingSwitch
                        state.clearPendingSwitch()
                        everAppliedDuringSwitch = false
                    }
                }
            }
        }
    }

    @Test
    fun intentSanitizerEnforcesWhitelistAndLengthBounds() {
        val rng = Random(0x147E47L)
        val defnRegex = Regex("[a-z0-9_]{1,16}")
        val malicious = listOf(
            null, "", "   ", "fhd&evil=1", "hd#frag", "A".repeat(50),
            "../../../etc", "HD", "  sd  ", "shd_60", "bad!!", "\n\rfhd",
        )
        for (raw in malicious) {
            val defn = IntentSanitizer.sanitizeDefn(raw, "hd")
            assertTrue("invalid defn '$defn' from '$raw'", defnRegex.matches(defn))
            val name = IntentSanitizer.sanitizeName(raw, "CCTV1")
            assertTrue(name.isNotEmpty())
            assertTrue(name.length <= IntentSanitizer.MAX_NAME_LENGTH)
        }
        // 非法 defn 不覆盖已保存画质，合法 defn 才覆盖
        assertEquals("hd", IntentSanitizer.sanitizeDefn("fhd&inject=1", "hd"))
        assertEquals("sd", IntentSanitizer.sanitizeDefn("  SD ", "hd"))

        repeat(200) {
            val raw = buildString {
                repeat(rng.nextInt(64)) { append((32 + rng.nextInt(95)).toChar()) }
            }
            val defn = IntentSanitizer.sanitizeDefn(raw, "fhd")
            assertTrue(defnRegex.matches(defn))
            val name = IntentSanitizer.sanitizeName(raw, "CCTV1")
            assertTrue(name.length in 1..IntentSanitizer.MAX_NAME_LENGTH)
        }
    }

    @Test
    fun vkeyRenewalSchedulesAtEightyPercentOfInterval() {
        // 官方 TVK 在间隔的 80% 处续期：4 小时 → 3 小时 12 分
        assertEquals(11_520_000L, VkeyRenewal.delayMs(4 * 3600L))
        // 服务端没给时的兜底 1800 秒 → 24 分钟
        assertEquals(1_440_000L, VkeyRenewal.delayMs(1_800L))
        // 极短间隔也按 80% 走，绝不返回负的等待
        assertEquals(48_000L, VkeyRenewal.delayMs(60L))
        assertEquals(800L, VkeyRenewal.delayMs(1L))
        // 非正数：不续期（YspClient 的清洗不会放行 0，这里是防御）
        assertEquals(-1L, VkeyRenewal.delayMs(0L))
        assertEquals(-1L, VkeyRenewal.delayMs(-1L))
        // 任意正间隔：等待始终是间隔的 80%
        val rng = Random(0x7E1E0003L)
        repeat(200) {
            val sec = 1L + rng.nextInt(86_400)
            assertEquals(sec * 800L, VkeyRenewal.delayMs(sec))
        }
    }

    @Test
    fun prefetchedStreamsExpireOnTimeAndKeepTheirRenewalSlot() {
        // 预取结果有效期：最多 60 秒，且不超过续期点的一半（间隔很短时以续期点为准）
        assertEquals(60_000L, PrefetchPolicy.maxAgeMs(1_800L))
        assertEquals(30_000L, PrefetchPolicy.maxAgeMs(60L))
        assertEquals(60_000L, PrefetchPolicy.maxAgeMs(86_400L))
        assertEquals(0L, PrefetchPolicy.maxAgeMs(0L))
        assertEquals(0L, PrefetchPolicy.maxAgeMs(-1L))

        assertTrue(PrefetchPolicy.isFresh(0L, 1_800L))
        assertTrue(PrefetchPolicy.isFresh(60_000L, 1_800L))
        assertFalse(PrefetchPolicy.isFresh(60_001L, 1_800L))
        assertFalse(PrefetchPolicy.isFresh(-1L, 1_800L))
        assertFalse(PrefetchPolicy.isFresh(0L, 0L))

        // 续期点从地址铸出来的那一刻算：用的时候已经过了多久，就往后顺延多久
        assertEquals(1_440_000L, PrefetchPolicy.renewDelayMs(1_800L, 0L))
        assertEquals(1_410_000L, PrefetchPolicy.renewDelayMs(1_800L, 30_000L))
        // 离续期点太近时至少留 5 秒，别刚用上就重取
        assertEquals(PrefetchPolicy.MIN_RENEW_DELAY_MS, PrefetchPolicy.renewDelayMs(60L, 60_000L))
        assertEquals(-1L, PrefetchPolicy.renewDelayMs(0L, 10_000L))

        // 有效期内的任意年龄，续期都还在未来，而且不会晚于按「刚取的」算出来的点
        val rng = Random(0x9E3779B9L)
        repeat(200) {
            val sec = 60L + rng.nextInt(86_400)
            val age = (rng.nextDouble() * (PrefetchPolicy.maxAgeMs(sec) + 1)).toLong()
            assertTrue(PrefetchPolicy.isFresh(age, sec))
            val delay = PrefetchPolicy.renewDelayMs(sec, age)
            assertTrue(delay >= PrefetchPolicy.MIN_RENEW_DELAY_MS)
            assertTrue(delay <= VkeyRenewal.delayMs(sec))
        }
    }

    @Test
    fun seekStepsAccelerateByHoldDurationAndCapForShortPrograms() {
        // 2 小时节目（7200 秒）：长按按真实时长分档平缓提速（6 / 18 / 36 / 60 秒每 100ms）
        assertEquals(6L, SeekSteps.holdStepSec(0L, 7_200L))
        assertEquals(6L, SeekSteps.holdStepSec(999L, 7_200L))
        assertEquals(18L, SeekSteps.holdStepSec(1_000L, 7_200L))
        assertEquals(18L, SeekSteps.holdStepSec(2_499L, 7_200L))
        assertEquals(36L, SeekSteps.holdStepSec(2_500L, 7_200L))
        assertEquals(60L, SeekSteps.holdStepSec(4_000L, 7_200L))
        // 10 分钟短节目（600 秒）：上限封在 6 秒/步（1 分钟/秒），不会半秒撞到片头
        assertEquals(6L, SeekSteps.holdStepSec(0L, 600L))
        assertEquals(6L, SeekSteps.holdStepSec(5_000L, 600L))
        // 30 分钟节目（1800 秒）：上限 18 秒/步（3 分钟/秒）
        assertEquals(18L, SeekSteps.holdStepSec(5_000L, 1_800L))
        // 极短节目仍有最低步长兜底
        assertEquals(5L, SeekSteps.holdStepSec(3_000L, 200L))
        // 时长未知时直接按基础分档
        assertEquals(36L, SeekSteps.holdStepSec(3_000L, 0L))
    }

    @Test
    fun playbacktimeSanitizerAcceptsOnlyPointsInsideWindow() {
        val now = 1_796_713_654L
        val window = IntentSanitizer.CATCHUP_WINDOW_SEC
        val lag = IntentSanitizer.CATCHUP_MIN_LAG_SEC
        // 垃圾输入一律丢弃
        for (raw in listOf(null, "", "   ", "abc", "1796706453;rm -rf", "1e6", "+86", "\n123")) {
            assertNull("raw '$raw' 应被丢弃", IntentSanitizer.sanitizePlaybacktime(raw, now))
        }
        // 比直播头落后不足一档（未来 / 刚刚）：铸出来的还是「现在」，不收
        assertNull(IntentSanitizer.sanitizePlaybacktime("${now + 3600}", now))
        assertNull(IntentSanitizer.sanitizePlaybacktime("${now - lag + 1}", now))
        // 恰好落后一档：收下
        assertEquals(now - lag, IntentSanitizer.sanitizePlaybacktime("${now - lag}", now))
        // 窗口外的老节目：最早收到 7 天整减一档
        assertNull(IntentSanitizer.sanitizePlaybacktime("${now - window}", now))
        assertEquals(now - window + lag, IntentSanitizer.sanitizePlaybacktime("${now - window + lag}", now))
        // 窗口内的正常回看点：原样收下
        assertEquals(now - 7200, IntentSanitizer.sanitizePlaybacktime(" ${now - 7200} ", now))
    }

    @Test
    fun vkeyRenewalRemainingDelayRespectsExistingDeadline() {
        assertEquals(-1L, VkeyRenewal.remainingDelayMs(-1L, 10_000L))
        assertEquals(-1L, VkeyRenewal.remainingDelayMs(0L, 10_000L))
        assertEquals(50_000L, VkeyRenewal.remainingDelayMs(60_000L, 10_000L))
        // 截止点已近或已过：至少留 MIN_RENEW_DELAY_MS，避免立刻风暴重试
        assertEquals(PrefetchPolicy.MIN_RENEW_DELAY_MS, VkeyRenewal.remainingDelayMs(12_000L, 10_000L))
        assertEquals(PrefetchPolicy.MIN_RENEW_DELAY_MS, VkeyRenewal.remainingDelayMs(5_000L, 10_000L))
    }

    @Test
    fun catchupSeekWindowAcceptsOnlyOffsetsInsideLoadedVod() {
        val start = 1_796_702_400L
        val durMs = 3_600_000L // 1 小时
        // 早于当前流起点：不在窗口内，需重新取流
        assertNull(CatchupSeekWindow.inWindowOffsetMs(start, start - 1, durMs))
        // 起点和中间位置：返回精确毫秒偏移
        assertEquals(0L, CatchupSeekWindow.inWindowOffsetMs(start, start, durMs))
        assertEquals(600_000L, CatchupSeekWindow.inWindowOffsetMs(start, start + 600, durMs))
        // 紧贴末尾（留出 TAIL_MARGIN_MS 余量）：刚好允许与超出 1 秒
        val maxTargetSec = start + (durMs - CatchupSeekWindow.TAIL_MARGIN_MS) / 1000L
        assertEquals(durMs - CatchupSeekWindow.TAIL_MARGIN_MS, CatchupSeekWindow.inWindowOffsetMs(start, maxTargetSec, durMs))
        assertNull(CatchupSeekWindow.inWindowOffsetMs(start, maxTargetSec + 1, durMs))
        // 时长过短或未就绪
        assertNull(CatchupSeekWindow.inWindowOffsetMs(start, start, CatchupSeekWindow.TAIL_MARGIN_MS))
        assertNull(CatchupSeekWindow.inWindowOffsetMs(start, start, 0L))
    }

    @Test
    fun audioCapabilityPicksPlayableFallbackForAv3aAndAudioOnly() {
        val sfhdAv3a = YspClient.Definition(fn = "sfhd", name = "菁彩声", acode = AudioCapability.AC_AV3A)
        val fhd = YspClient.Definition(fn = "fhd", name = "蓝光", acode = 1)
        val hd = YspClient.Definition(fn = "hd", name = "超清", acode = 1)
        val audioOnly = YspClient.Definition(fn = "audio", name = "仅声音", acode = 1)

        // 当前档位可播或不在清单里：不回退
        assertNull(AudioCapability.pickPlayableFallback(listOf(sfhdAv3a, fhd, hd), "fhd"))
        assertNull(AudioCapability.pickPlayableFallback(listOf(sfhdAv3a, fhd, hd), "unknown"))

        // 服务端下发了不可播的 acode=16：优先回退到默认档 fhd
        assertEquals("fhd", AudioCapability.pickPlayableFallback(listOf(sfhdAv3a, hd, fhd), "sfhd"))
        // 无默认档 fhd 时回退到第一个可播档位
        assertEquals("hd", AudioCapability.pickPlayableFallback(listOf(sfhdAv3a, audioOnly, hd), "sfhd"))
        // 纯音频档位同样回退到可播视频档位
        assertEquals("hd", AudioCapability.pickPlayableFallback(listOf(audioOnly, hd), "audio"))
        // 全部档位均不可播：返回 null（避免循环重取）
        assertNull(AudioCapability.pickPlayableFallback(listOf(sfhdAv3a, audioOnly), "sfhd"))
    }

    @Test
    fun playInfoCacheEnforcesLruFreshnessDefnIsolationAndEviction() {
        val cache = PlayInfoCache(maxEntries = 3)
        fun info(url: String, renewSec: Long = 1800L, drm: Boolean = false) = YspClient.PlayInfo(
            url = url,
            defn = "fhd",
            definitions = emptyList(),
            renewIntervalSec = renewSec,
            drmProtected = drm,
        )

        // 写入 3 槽，访问 p1 让它成为最新，再写入 p4 应淘汰最久未用的 p2
        cache.put("p1", "fhd", info("http://cdn/1.m3u8"), readyAtMs = 1_000L)
        cache.put("p2", "fhd", info("http://cdn/2.m3u8"), readyAtMs = 2_000L)
        cache.put("p3", "fhd", info("http://cdn/3.m3u8"), readyAtMs = 3_000L)
        val hit1 = cache.getFresh("p1", "fhd", nowMs = 5_000L)
        assertEquals("http://cdn/1.m3u8", hit1?.first?.url)
        assertEquals(4_000L, hit1?.second)

        cache.put("p4", "fhd", info("http://cdn/4.m3u8"), readyAtMs = 6_000L)
        assertNull(cache.getFresh("p2", "fhd", nowMs = 7_000L))
        assertEquals("http://cdn/1.m3u8", cache.getFresh("p1", "fhd", nowMs = 7_000L)?.first?.url)
        assertEquals("http://cdn/3.m3u8", cache.getFresh("p3", "fhd", nowMs = 7_000L)?.first?.url)
        assertEquals("http://cdn/4.m3u8", cache.getFresh("p4", "fhd", nowMs = 7_000L)?.first?.url)

        // 按画质隔离；过期自动失效；显式剔除生效
        assertNull(cache.getFresh("p1", "shd", nowMs = 7_000L))
        assertNull(cache.getFresh("p1", "fhd", nowMs = 1_000L + PrefetchPolicy.MAX_AGE_MS + 1L))
        cache.evict("p4", "fhd")
        assertNull(cache.getFresh("p4", "fhd", nowMs = 7_000L))

        // DRM 或无有效续期间隔的地址不入缓存
        cache.put("drm", "fhd", info("http://cdn/drm.m3u8", drm = true), readyAtMs = 8_000L)
        cache.put("no-renew", "fhd", info("http://cdn/nr.m3u8", renewSec = 0L), readyAtMs = 8_000L)
        assertNull(cache.getFresh("drm", "fhd", nowMs = 8_500L))
        assertNull(cache.getFresh("no-renew", "fhd", nowMs = 8_500L))

        cache.clear()
        assertNull(cache.getFresh("p3", "fhd", nowMs = 8_500L))
    }
}
