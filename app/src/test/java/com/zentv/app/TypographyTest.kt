package com.zentv.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class TypographyTest {

    @Test
    fun formatCachesRepeatedPureLookups() {
        val first = Typography.format("江苏卫视")
        val second = Typography.format("江苏卫视")
        assertEquals("江苏卫视", first)
        assertSame(first, second)
        assertEquals("", Typography.format(""))
    }

    @Test
    fun insertsSpaceBetweenCjkAndLatinOrDigits() {
        assertEquals("CGTN 外语纪录频道", Typography.spacing("CGTN外语纪录频道"))
        assertEquals("新闻 30 分", Typography.spacing("新闻30分"))
        assertEquals("2026 年春节联欢晚会", Typography.spacing("2026年春节联欢晚会"))
        assertEquals("高清 540P", Typography.spacing("高清540P"))
    }

    @Test
    fun preservesLatinSuffixAndParenthesisSpacing() {
        assertEquals("CCTV5+ 体育赛事", Typography.spacing("CCTV5+体育赛事"))
        assertEquals("特别呈现(英) 2026-293", Typography.spacing("特别呈现(英)2026-293"))
        assertEquals("100% 流畅", Typography.spacing("100%流畅"))
    }

    @Test
    fun leavesPureOrAlreadySpacedTextUntouched() {
        assertEquals("CCTV1", Typography.spacing("CCTV1"))
        assertEquals("CCTV8K", Typography.spacing("CCTV8K"))
        assertEquals("江苏卫视", Typography.spacing("江苏卫视"))
        assertEquals("蓝光 1080P", Typography.spacing("蓝光 1080P"))
        assertEquals("秘境之眼-2026-307", Typography.spacing("秘境之眼-2026-307"))
    }

    @Test
    fun slashContinuesLatinRunWithoutSplittingSeasonOrFraction() {
        val season = "2026/2027 赛季"
        val fraction = "1/4 决赛"
        assertTrue(Typography.isLatinRunContinuation(season, season.indexOf('/')))
        assertTrue(Typography.isLatinRunContinuation(fraction, fraction.indexOf('/')))
        assertFalse(Typography.isLatinRunContinuation(season, season.indexOf(' ')))
        assertFalse(Typography.isLatinRunContinuation(season, season.indexOf('赛')))
    }

    @Test
    fun classifiesCjkAndLatinAndKeepsJvmFallbackSafe() {
        assertTrue(Typography.hasCjk("江苏卫视"))
        assertFalse(Typography.hasLatinOrDigit("江苏卫视"))

        assertFalse(Typography.hasCjk("CGTN"))
        assertTrue(Typography.hasLatinOrDigit("CGTN"))
        assertFalse(Typography.hasCjk("CCTV5+"))
        assertTrue(Typography.hasLatinOrDigit("CCTV5+"))
        assertFalse(Typography.hasCjk("4K"))
        assertTrue(Typography.hasLatinOrDigit("4K"))

        assertTrue(Typography.hasCjk("CGTN 外语纪录频道"))
        assertTrue(Typography.hasLatinOrDigit("CGTN 外语纪录频道"))

        assertEquals("CGTN", Typography.format("CGTN").toString())
        assertEquals("CGTN 法语频道", Typography.format("CGTN法语频道").toString())
    }
}
