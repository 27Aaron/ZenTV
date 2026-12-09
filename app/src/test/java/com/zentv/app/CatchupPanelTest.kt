package com.zentv.app

import org.junit.Assert.assertEquals
import org.junit.Test

/** 回看节目单按天跳转（左右键）的边界行为测试。 */
class CatchupPanelTest {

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
}
