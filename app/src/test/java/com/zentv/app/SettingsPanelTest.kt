package com.zentv.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 设置页分组前瞻滚动计算规则测试。 */
class SettingsPanelTest {

    // 模拟 6 组设置（每组含分组标题与选项行）：画质 0..90，其余 5 组每组 80px，总高 490px
    private val rowTops = intArrayOf(0, 90, 170, 250, 330, 410)
    private val rowBottoms = intArrayOf(90, 170, 250, 330, 410, 490)
    private val contentHeight = 490

    @Test
    fun noScrollNeededWhenAllSectionsFitInViewport() {
        val target = SettingsPanel.computeScrollTargetY(
            rowTops = rowTops,
            rowBottoms = rowBottoms,
            focusedRow = 2,
            direction = -1,
            currentScrollY = 0,
            viewportHeight = 500,
            contentHeight = contentHeight,
        )
        assertEquals(0, target)
    }

    @Test
    fun movingUpProactivelyRevealsPreviousSectionWithHeader() {
        // 视口 360px，maxScroll = 130；当前停在底部（scrollY = 130），第 1 组标题(90)在视口外
        // 从第 3 组上移到第 2 组（画面比例 170..250）：提前把第 1 组（解码方式 90..170）整层滚出
        val scrollAtRow2 = SettingsPanel.computeScrollTargetY(
            rowTops = rowTops,
            rowBottoms = rowBottoms,
            focusedRow = 2,
            direction = -1,
            currentScrollY = 130,
            viewportHeight = 360,
            contentHeight = contentHeight,
        )
        assertEquals(90, scrollAtRow2)

        // 继续上移到第 1 组（解码方式 90..170）：提前把顶部第 0 组（画质 0..90）完整滚出到 0
        val scrollAtRow1 = SettingsPanel.computeScrollTargetY(
            rowTops = rowTops,
            rowBottoms = rowBottoms,
            focusedRow = 1,
            direction = -1,
            currentScrollY = scrollAtRow2,
            viewportHeight = 360,
            contentHeight = contentHeight,
        )
        assertEquals(0, scrollAtRow1)
    }

    @Test
    fun movingDownProactivelyRevealsNextSection() {
        // 当前在顶部（scrollY = 0），视口 360px
        // 移到第 2 组（画面比例 170..250）：下一组(250..330)已完整在 360 内，保持静止不晃动
        val scrollAtRow2 = SettingsPanel.computeScrollTargetY(
            rowTops = rowTops,
            rowBottoms = rowBottoms,
            focusedRow = 2,
            direction = 1,
            currentScrollY = 0,
            viewportHeight = 360,
            contentHeight = contentHeight,
        )
        assertEquals(0, scrollAtRow2)

        // 移到第 3 组（时间显示 250..330）：下一组(开机自启 330..410)超出 360，提前滚到 50 露出整组
        val scrollAtRow3 = SettingsPanel.computeScrollTargetY(
            rowTops = rowTops,
            rowBottoms = rowBottoms,
            focusedRow = 3,
            direction = 1,
            currentScrollY = scrollAtRow2,
            viewportHeight = 360,
            contentHeight = contentHeight,
        )
        assertEquals(50, scrollAtRow3)

        // 移到第 4 组（开机自启 330..410）：下一组(版本更新 410..490)直达 maxScroll = 130
        val scrollAtRow4 = SettingsPanel.computeScrollTargetY(
            rowTops = rowTops,
            rowBottoms = rowBottoms,
            focusedRow = 4,
            direction = 1,
            currentScrollY = scrollAtRow3,
            viewportHeight = 360,
            contentHeight = contentHeight,
        )
        assertEquals(130, scrollAtRow4)
    }

    @Test
    fun firstAndLastRowsAlwaysSnapCleanlyToBounds() {
        assertEquals(
            0,
            SettingsPanel.computeScrollTargetY(rowTops, rowBottoms, 0, -1, 130, 360, contentHeight),
        )
        assertEquals(
            130,
            SettingsPanel.computeScrollTargetY(rowTops, rowBottoms, 5, 1, 0, 360, contentHeight),
        )
    }

    @Test
    fun shortViewportKeepsFocusedSectionCompletelyVisibleWithoutClipping() {
        // 极短视口（120px，不足以同时放下前后两层）：至少保证当前整组（含标题）完整可见
        val target = SettingsPanel.computeScrollTargetY(
            rowTops = rowTops,
            rowBottoms = rowBottoms,
            focusedRow = 2,
            direction = -1,
            currentScrollY = 260,
            viewportHeight = 120,
            contentHeight = contentHeight,
        )
        // 第 2 组是 170..250，minSafe = 250 - 120 = 130, maxSafe = 170, prevTop = 90 -> 夹到 130（完整保留 170..250）
        assertEquals(130, target)
    }

    @Test
    fun topAndBottomBreathClearsEdgeFadeWhenScrollingToMiddleSection() {
        val fade = 24
        val rawTops = intArrayOf(0, 90, 170, 250, 330, 410)
        val rawBottoms = intArrayOf(90, 170, 250, 330, 410, 490)
        val topsWithBreath = IntArray(rawTops.size) { i -> if (i > 0) (rawTops[i] - fade).coerceAtLeast(0) else 0 }
        val bottomsWithBreath = IntArray(rawBottoms.size) { i -> (rawBottoms[i] + fade).coerceAtMost(contentHeight) }

        // 向上滚到第 2 组（原区间 170..250，含 24px 上下呼吸区为 146..274），视口 140px：
        // minSafe = 274 - 140 = 134，maxSafe = 146，prevTop = 66 -> 夹到 134（顶留 36px >= 24px，底留 24px >= 24px，完全避开渐隐带）
        val upTarget = SettingsPanel.computeScrollTargetY(
            rowTops = topsWithBreath,
            rowBottoms = bottomsWithBreath,
            focusedRow = 2,
            direction = -1,
            currentScrollY = 260,
            viewportHeight = 140,
            contentHeight = contentHeight,
        )
        assertEquals(134, upTarget)
        assertTrue(rawTops[2] - upTarget >= fade)
        assertTrue(upTarget + 140 - rawBottoms[2] >= fade)
    }
}
