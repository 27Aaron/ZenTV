package com.yangshipin.player.player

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
 * - RetryBackoff：60 秒退避必达、不因等待本身重置连败计数、仅在连续播放 >= 30s 后重置；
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
        }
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

            // 连续发起若干次无缝切换并取消：在途旧取流全部作废，当前已挂流始终保持活跃
            val staleGens = mutableListOf<Int>()
            repeat(1 + rng.nextInt(5)) {
                staleGens += gen.beginSwitch()
                assertFalse(gen.isAppliedCurrent())
            }
            gen.cancelPendingSwitch()
            assertTrue("cancelPendingSwitch 后当前流必须保持活跃", gen.isAppliedCurrent())
            for (stale in staleGens) {
                assertFalse("已取消的在途取流 $stale 不应再有效", gen.isResolveCurrent(stale))
            }

            // stop 后一切失效
            gen.stop()
            assertFalse(gen.isAppliedCurrent())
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
}
