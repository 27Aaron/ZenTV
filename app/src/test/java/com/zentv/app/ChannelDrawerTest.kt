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

    @Test
    fun floatingFocusMovesBetweenSecondFromTopAndSecondFromBottomBeforeScrolling() {
        // 环形大列表：初始居中（center=8, offset=0）
        // 按上一次：焦点框移至正数第二（offset=-1），列表不动（wheelDelta=0）
        val up1 = ChannelDrawer.stepFloatingFocus(8, 0, -1, count = 27, allowCircular = true, maxFocusOffset = 1)!!
        assertEquals(8, up1.centerIndex)
        assertEquals(-1, up1.focusOffset)
        assertEquals(0, up1.wheelDelta)
        assertEquals(7, up1.focusedIndex)

        // 再按上：焦点停在正数第二（offset=-1），列表接管滚动（wheelDelta=-1）
        val up2 = ChannelDrawer.stepFloatingFocus(up1.centerIndex, up1.focusOffset, -1, 27, true, 1)!!
        assertEquals(7, up2.centerIndex)
        assertEquals(-1, up2.focusOffset)
        assertEquals(-1, up2.wheelDelta)
        assertEquals(6, up2.focusedIndex)

        // 按下两次：先回中央（0），再到倒数第二（+1），列表均不动
        val down1 = ChannelDrawer.stepFloatingFocus(up2.centerIndex, up2.focusOffset, 1, 27, true, 1)!!
        assertEquals(7, down1.centerIndex)
        assertEquals(0, down1.focusOffset)
        assertEquals(0, down1.wheelDelta)
        assertEquals(7, down1.focusedIndex)

        val down2 = ChannelDrawer.stepFloatingFocus(down1.centerIndex, down1.focusOffset, 1, 27, true, 1)!!
        assertEquals(7, down2.centerIndex)
        assertEquals(1, down2.focusOffset)
        assertEquals(0, down2.wheelDelta)
        assertEquals(8, down2.focusedIndex)

        // 继续按下：焦点停在倒数第二（+1），列表向上滚动（wheelDelta=+1）
        val down3 = ChannelDrawer.stepFloatingFocus(down2.centerIndex, down2.focusOffset, 1, 27, true, 1)!!
        assertEquals(8, down3.centerIndex)
        assertEquals(1, down3.focusOffset)
        assertEquals(1, down3.wheelDelta)
        assertEquals(9, down3.focusedIndex)
    }

    @Test
    fun floatingFocusRespectsBoundsForSmallNonCircularFavorites() {
        // 3 个收藏台（非环形），初始居中在下标 1
        val up = ChannelDrawer.stepFloatingFocus(1, 0, -1, count = 3, allowCircular = false, maxFocusOffset = 1)!!
        assertEquals(0, up.focusedIndex)
        assertEquals(-1, up.focusOffset)
        assertEquals(0, up.wheelDelta)
        // 到顶后再按上不越界
        assertEquals(null, ChannelDrawer.stepFloatingFocus(up.centerIndex, up.focusOffset, -1, 3, false, 1))

        // 4 个收藏台，初始在首项（center=0, offset=0）：向下滑至 +1 后再由列表滚到尾项
        val s1 = ChannelDrawer.stepFloatingFocus(0, 0, 1, count = 4, allowCircular = false, maxFocusOffset = 1)!!
        assertEquals(0, s1.centerIndex)
        assertEquals(1, s1.focusOffset)
        assertEquals(1, s1.focusedIndex)
        val s2 = ChannelDrawer.stepFloatingFocus(s1.centerIndex, s1.focusOffset, 1, 4, false, 1)!!
        assertEquals(1, s2.centerIndex)
        assertEquals(1, s2.focusOffset)
        assertEquals(2, s2.focusedIndex)
        val s3 = ChannelDrawer.stepFloatingFocus(s2.centerIndex, s2.focusOffset, 1, 4, false, 1)!!
        assertEquals(2, s3.centerIndex)
        assertEquals(1, s3.focusOffset)
        assertEquals(3, s3.focusedIndex)
        assertEquals(null, ChannelDrawer.stepFloatingFocus(s3.centerIndex, s3.focusOffset, 1, 4, false, 1))
    }
}
