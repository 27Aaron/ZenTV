package com.yangshipin.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random

/** 选台侧边栏时钟格式化的属性测试：覆盖负数时间戳与负时区偏移。 */
class ChannelDrawerTest {

    @Test
    fun formatClockAlwaysProducesValidHHMMForAllTimestampsAndTimezones() {
        val clockRegex = Regex("(?:[01][0-9]|2[0-3]):[0-5][0-9]")
        // 明确反例：负时区 + epochSec = 0，之前会产生 "0-5:00"
        assertEquals("19:00", ChannelDrawer.formatClock(0L, -5 * 3600 * 1000))
        assertEquals("08:00", ChannelDrawer.formatClock(0L, 8 * 3600 * 1000))

        val rng = Random(0xC10C4L)
        repeat(500) {
            val epoch = rng.nextLong() / 1000L
            val tzHours = -12 + rng.nextInt(27) // -12 .. +14
            val formatted = ChannelDrawer.formatClock(epoch, tzHours * 3600 * 1000)
            assertTrue("invalid clock '$formatted' for epoch=$epoch tz=$tzHours", clockRegex.matches(formatted))
        }
    }
}
