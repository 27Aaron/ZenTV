package com.zentv.app

import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.TimeZone

/** 回看节目单按天跳转（左右键）与日期分组标题的边界行为测试。 */
class CatchupPanelTest {

    @Test
    fun formatDayLabelDistinguishesTodayYesterdayAndOlderDays() {
        val tz = TimeZone.getTimeZone("GMT+8")
        // 2026-12-08 12:00:00 +08:00（周二）
        val todayNoon = 1_796_702_400L
        assertEquals("今天 · 12月8日", CatchupPanel.formatDayLabel(todayNoon, todayNoon, tz))
        assertEquals("昨天 · 12月7日", CatchupPanel.formatDayLabel(todayNoon - 86_400L, todayNoon, tz))
        assertEquals("12月6日 周日", CatchupPanel.formatDayLabel(todayNoon - 2 * 86_400L, todayNoon, tz))
    }

    @Test
    fun stepDayMovesToFirstSelectableRowOfAdjacentDay() {
        // 索引：0=回到直播, 1=Day1 不可选, 2=Day1 可选A, 3=Day1 可选B, 4=Day2 可选A, 5=Day3 可选A, 6=Day3 未来不可选
        val dayKeys = listOf(null, 2026341L, 2026341L, 2026341L, 2026342L, 2026343L, 2026343L)
        val selectable = listOf(true, false, true, true, true, true, false)

        assertEquals(4, CatchupPanel.findDayStepTarget(dayKeys, selectable, currentKey = 2026343L, delta = -1))
        assertEquals(2, CatchupPanel.findDayStepTarget(dayKeys, selectable, currentKey = 2026342L, delta = -1))
        assertEquals(-1, CatchupPanel.findDayStepTarget(dayKeys, selectable, currentKey = 2026341L, delta = -1))

        assertEquals(4, CatchupPanel.findDayStepTarget(dayKeys, selectable, currentKey = 2026341L, delta = 1))
        assertEquals(5, CatchupPanel.findDayStepTarget(dayKeys, selectable, currentKey = 2026342L, delta = 1))
        assertEquals(-1, CatchupPanel.findDayStepTarget(dayKeys, selectable, currentKey = 2026343L, delta = 1))
    }

    @Test
    fun stepDaySkipsEntireUnplayableDay() {
        val dayKeys = listOf(2026341L, 2026342L, 2026342L, 2026343L)
        val selectable = listOf(true, false, false, true)

        assertEquals(0, CatchupPanel.findDayStepTarget(dayKeys, selectable, currentKey = 2026343L, delta = -1))
        assertEquals(3, CatchupPanel.findDayStepTarget(dayKeys, selectable, currentKey = 2026341L, delta = 1))
    }

    @Test
    fun stepDayWorksFromLiveRowWhenTodayHasNoProgramsYet() {
        // 午夜刚过，列表只有前一天节目，光标在「回到直播」（currentKey=今天）按左应落到昨天第一档
        val dayKeys = listOf(null, 2026342L, 2026342L)
        val selectable = listOf(true, true, true)

        assertEquals(1, CatchupPanel.findDayStepTarget(dayKeys, selectable, currentKey = 2026343L, delta = -1))
        assertEquals(-1, CatchupPanel.findDayStepTarget(dayKeys, selectable, currentKey = 2026343L, delta = 1))
    }

    @Test
    fun findAdjacentPlayableDaySkipsUnplayableDaysAndStopsAtBounds() {
        // 5 天：第 0 天可看，第 1 天全不可看，第 2 天可看，第 3 天全不可看，第 4 天可看
        val hasSelectable = listOf(true, false, true, false, true)

        assertEquals(2, CatchupPanel.findAdjacentPlayableDay(hasSelectable, currentDayIndex = 4, delta = -1))
        assertEquals(0, CatchupPanel.findAdjacentPlayableDay(hasSelectable, currentDayIndex = 2, delta = -1))
        assertEquals(-1, CatchupPanel.findAdjacentPlayableDay(hasSelectable, currentDayIndex = 0, delta = -1))

        assertEquals(2, CatchupPanel.findAdjacentPlayableDay(hasSelectable, currentDayIndex = 0, delta = 1))
        assertEquals(4, CatchupPanel.findAdjacentPlayableDay(hasSelectable, currentDayIndex = 2, delta = 1))
        assertEquals(-1, CatchupPanel.findAdjacentPlayableDay(hasSelectable, currentDayIndex = 4, delta = 1))
    }

    @Test
    fun shouldCommitDaySwipeCommitsOnDistanceOrMatchingFling() {
        // 宽度 300px（20% = 60px），甩动阈值 800px/s
        assertEquals(true, CatchupPanel.shouldCommitDaySwipe(dxPx = 65f, velocityXPx = 0f, widthPx = 300, flingThresholdPx = 800f))
        assertEquals(true, CatchupPanel.shouldCommitDaySwipe(dxPx = -65f, velocityXPx = 0f, widthPx = 300, flingThresholdPx = 800f))
        // 距离不够但同向快甩：提交
        assertEquals(true, CatchupPanel.shouldCommitDaySwipe(dxPx = 28f, velocityXPx = 900f, widthPx = 300, flingThresholdPx = 800f))
        assertEquals(true, CatchupPanel.shouldCommitDaySwipe(dxPx = -28f, velocityXPx = -900f, widthPx = 300, flingThresholdPx = 800f))
        // 距离不够且反向甩回（用户反悔）：取消
        assertEquals(false, CatchupPanel.shouldCommitDaySwipe(dxPx = 28f, velocityXPx = -900f, widthPx = 300, flingThresholdPx = 800f))
        // 距离与速度都不足：取消
        assertEquals(false, CatchupPanel.shouldCommitDaySwipe(dxPx = 25f, velocityXPx = 200f, widthPx = 300, flingThresholdPx = 800f))
    }

    @Test
    fun formatProgramClockUsesPerProgramOffsetAcrossDstBoundary() {
        val ny = TimeZone.getTimeZone("America/New_York")
        // 2026-03-08 02:00 EST -> 03:00 EDT（春令时前一天 EST -05:00，后一天 EDT -04:00）
        // 2026-03-07 12:00:00 EST = UTC 17:00:00 (epoch 1772902800)
        // 2026-03-09 12:00:00 EDT = UTC 16:00:00 (epoch 1773072000)
        assertEquals("12:00", CatchupPanel.formatProgramClock(1_772_902_800L, ny))
        assertEquals("12:00", CatchupPanel.formatProgramClock(1_773_072_000L, ny))
    }
}
