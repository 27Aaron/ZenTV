package com.zentv.app

import com.zentv.app.data.YspClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random

/** 选台侧边栏时钟格式化、环形下标与设置页画质排序的单元测试。 */
class ChannelDrawerTest {

    @Test
    fun settingsQualitiesSortDescendingWithoutRegex() {
        val defs = listOf(
            YspClient.Definition("sd", "标清", 1),
            YspClient.Definition("hd", "高清 540 p", 2),
            YspClient.Definition("shd", "超清 720P", 3),
            YspClient.Definition("uhd", "超高清 4k", 4),
            YspClient.Definition("fhd", "蓝光 1080P", 5),
            YspClient.Definition("8k", "8K 菁彩", 6),
        )
        assertEquals(
            listOf("8k", "uhd", "fhd", "shd", "hd", "sd"),
            SettingsPanel.sortQualitiesDescending(defs).map { it.fn },
        )
    }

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

    @Test
    fun circularIndexWrapsHeadToTailForPositiveAndNegativeOffsets() {
        // 17 个央视台：CCTV1（0）上面是 CCTV17（16），再上面是 CCTV16（15）
        assertEquals(16, ChannelDrawer.circularIndex(0, -1, 17))
        assertEquals(15, ChannelDrawer.circularIndex(0, -2, 17))
        assertEquals(0, ChannelDrawer.circularIndex(16, 1, 17))
        assertEquals(1, ChannelDrawer.circularIndex(16, 2, 17))
        // 极大负偏移与边界 size
        assertEquals(2, ChannelDrawer.circularIndex(0, -100, 17))
        assertEquals(0, ChannelDrawer.circularIndex(0, -5, 1))
        assertEquals(0, ChannelDrawer.circularIndex(0, -5, 0))
    }

    @Test
    fun defaultGroupIndexSkipsEmptyFavoritesTab() {
        val groups = listOf("收藏", "央视", "卫视")
        // 常驻「收藏」页在无收藏时跳过下标 0，默认落到「央视」
        assertEquals(1, ChannelDrawer.defaultGroupIndex(groups, hasFavorites = false))
        assertEquals(0, ChannelDrawer.defaultGroupIndex(groups, hasFavorites = true))
        assertEquals(0, ChannelDrawer.defaultGroupIndex(listOf("收藏"), hasFavorites = false))
        assertEquals(0, ChannelDrawer.defaultGroupIndex(emptyList(), hasFavorites = false))
    }
}
