package com.yangshipin.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random

/** 播放页信息浮层的纯逻辑测试：进度计算边界与时间段格式化。 */
class ProgramOverlayTest {

    @Test
    fun computeProgressClampsBoundsAndHandlesInvalidDurations() {
        // 正常播出中：恰好一半
        assertEquals(0.5f, ProgramOverlay.computeProgress(1000L, 600L, 1300L), 1e-6f)
        // 未开始 / 恰好开始
        assertEquals(0f, ProgramOverlay.computeProgress(1000L, 600L, 900L), 1e-6f)
        assertEquals(0f, ProgramOverlay.computeProgress(1000L, 600L, 1000L), 1e-6f)
        // 恰好结束 / 超时宽限期（如比赛延时）稳定停在满格
        assertEquals(1f, ProgramOverlay.computeProgress(1000L, 600L, 1600L), 1e-6f)
        assertEquals(1f, ProgramOverlay.computeProgress(1000L, 600L, 2000L), 1e-6f)
        // 无效时长
        assertEquals(0f, ProgramOverlay.computeProgress(1000L, 0L, 1500L), 1e-6f)
        assertEquals(0f, ProgramOverlay.computeProgress(1000L, -300L, 1500L), 1e-6f)
        // 溢出保护（极端大时间戳差）
        assertEquals(1f, ProgramOverlay.computeProgress(Long.MIN_VALUE, 600L, Long.MAX_VALUE), 1e-6f)
    }

    @Test
    fun computeProgressIsMonotonicAndAlwaysInUnitInterval() {
        val rng = Random(0x9A060E55L)
        repeat(300) {
            val start = rng.nextInt(2_000_000_000).toLong()
            val duration = 1L + rng.nextInt(86_400).toLong()
            var prev = -1f
            for (step in -2..12) {
                val now = start + duration * step / 10L
                val p = ProgramOverlay.computeProgress(start, duration, now)
                assertTrue("progress out of range: $p", p in 0f..1f)
                assertTrue("progress must be monotonic: $prev -> $p", p >= prev)
                prev = p
            }
        }
    }

    @Test
    fun formatTimeRangeCoversNormalMidnightAndNegativeTimezones() {
        val utcPlus8 = 8 * 3600 * 1000
        // 1970-01-01 08:00 + 90 分钟 = 08:00 - 09:30
        assertEquals("08:00 - 09:30", ProgramOverlay.formatTimeRange(0L, 90 * 60L, utcPlus8))
        // 跨午夜：23:30 + 60 分钟 = 23:30 - 00:30
        assertEquals(
            "23:30 - 00:30",
            ProgramOverlay.formatTimeRange(15 * 3600L + 30 * 60L, 3600L, utcPlus8),
        )
        // 负时区
        val utcMinus5 = -5 * 3600 * 1000
        assertEquals("19:00 - 20:00", ProgramOverlay.formatTimeRange(0L, 3600L, utcMinus5))
        // 负数时长防御：起止相同不崩
        assertEquals("08:00 - 08:00", ProgramOverlay.formatTimeRange(0L, -60L, utcPlus8))
        // 溢出防御
        val rangeRegex = Regex("(?:[01][0-9]|2[0-3]):[0-5][0-9] - (?:[01][0-9]|2[0-3]):[0-5][0-9]")
        assertTrue(rangeRegex.matches(ProgramOverlay.formatTimeRange(Long.MAX_VALUE - 10L, 3600L, utcPlus8)))
    }
}
