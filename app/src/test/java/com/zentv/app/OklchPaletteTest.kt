package com.zentv.app

import android.content.res.Configuration
import android.os.Build
import com.zentv.app.data.ThemeMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/** OKLCH 色彩引擎精度、感知明度单调性、深浅双主题色相一致性及 WCAG 2.1 对比度不变量测试。 */
class OklchPaletteTest {

    @Test
    fun oklchRoundTripAndGamutClampingPreserveLightnessAndHue() {
        // 极端黑白与中性灰精确落点
        assertEquals(0xFF000000.toInt(), Oklch.color(0f, 0f, 0f))
        assertEquals(0xFFFFFFFF.toInt(), Oklch.color(1f, 0f, 0f))
        assertEquals(0x80000000.toInt(), Oklch.color(0f, 0f, 0f, alpha = 0.5f))

        // 色域内颜色往返（8-bit 量化误差内完全还原 L / C / H）
        val samples = listOf(
            Triple(0.670f, 0.208f, 25.5f),
            Triple(0.525f, 0.195f, 25.5f),
            Triple(0.550f, 0.120f, 240f),
            Triple(0.720f, 0.110f, 145f),
            Triple(0.955f, 0.003f, 264f),
        )
        for ((l, c, h) in samples) {
            val argb = Oklch.color(l, c, h)
            val back = Oklch.fromArgb(argb)
            assertEquals("L roundtrip for ($l,$c,$h)", l, back.l, 0.012f)
            assertEquals("C roundtrip for ($l,$c,$h)", c, back.c, 0.015f)
            if (c >= 0.05f) {
                assertTrue("H roundtrip for ($l,$c,$h): got ${back.h}", hueDelta(h, back.h) <= 2.0f)
            }
        }

        // 超出 sRGB 色域的高色度输入：二分色域映射只收敛 C，保持 L 与 H 不漂移
        val outOfGamut = Oklch.color(0.70f, 0.40f, 25.5f)
        val mapped = Oklch.fromArgb(outOfGamut)
        assertEquals("gamut mapping keeps L", 0.70f, mapped.l, 0.015f)
        assertTrue("gamut mapping keeps H (got ${mapped.h})", hueDelta(25.5f, mapped.h) <= 2.5f)
        assertTrue("gamut mapping reduces C (got ${mapped.c})", mapped.c in 0.10f..0.28f)
    }

    @Test
    fun darkAndLightPalettesHaveStrictlyMonotonicLightnessLadders() {
        val dark = ThemePalette.DARK
        // 深色表面：全屏黑 < 停靠舞台 < 抽屉面板 < 缩略图占位 < 停靠进度槽
        assertLightnessStrictlyIncreasing(
            "dark surfaces",
            dark.fullscreenBg,
            dark.stageBg,
            dark.drawerBg,
            dark.thumbPlaceholder,
            dark.trackDocked,
        )
        // 深色文字：禁用 < 分组标题 < 弱化 < 次级 < 选项 < 主正文 < 焦点
        assertLightnessStrictlyIncreasing(
            "dark text hierarchy",
            dark.textDisabled,
            dark.textSection,
            dark.textMuted,
            dark.textSecondary,
            dark.textOption,
            dark.textPrimary,
            dark.textFocused,
        )

        val light = ThemePalette.LIGHT
        // 浅色表面（由深至浅）：停靠进度槽 < 缩略图占位 < 停靠舞台 < 抽屉面板
        assertLightnessStrictlyIncreasing(
            "light surfaces",
            light.trackDocked,
            light.thumbPlaceholder,
            light.stageBg,
            light.drawerBg,
        )
        // 浅色文字（由深至浅）：焦点 < 主正文 < 选项 < 次级 < 弱化 < 分组标题 < 禁用
        assertLightnessStrictlyIncreasing(
            "light text hierarchy",
            light.textFocused,
            light.textPrimary,
            light.textOption,
            light.textSecondary,
            light.textMuted,
            light.textSection,
            light.textDisabled,
        )
    }

    @Test
    fun brandHueMatchesAcrossThemesAndAllContrastInvariantsHold() {
        val dark = ThemePalette.DARK
        val light = ThemePalette.LIGHT

        // 深浅品牌红锁定同一央视朱红相角，浅色仅压低感知明度以守住白底可读性
        val darkBrandLch = Oklch.fromArgb(dark.brand)
        val lightBrandLch = Oklch.fromArgb(light.brand)
        assertTrue(
            "brand hue mismatch: dark=${darkBrandLch.h} light=${lightBrandLch.h}",
            hueDelta(darkBrandLch.h, lightBrandLch.h) <= 1.5f,
        )
        assertTrue("dark brand should be lighter than light brand", darkBrandLch.l > lightBrandLch.l + 0.10f)

        // 双主题全部正文/选项/品牌色在抽屉底色与停靠舞台底色上的 WCAG 2.1 对比度核验
        for (palette in listOf(dark, light)) {
            val tag = if (palette.isLight) "LIGHT" else "DARK"
            assertContrastAtLeast("$tag textFocused on drawer", palette.textFocused, palette.drawerBg, 15.0)
            assertContrastAtLeast("$tag textPrimary on drawer", palette.textPrimary, palette.drawerBg, 13.0)
            assertContrastAtLeast("$tag textOption on drawer", palette.textOption, palette.drawerBg, 11.0)
            assertContrastAtLeast("$tag textSecondary on drawer", palette.textSecondary, palette.drawerBg, 7.0)
            assertContrastAtLeast("$tag textMuted on drawer", palette.textMuted, palette.drawerBg, 5.0)
            assertContrastAtLeast("$tag textSection on drawer", palette.textSection, palette.drawerBg, 4.2)
            assertContrastAtLeast("$tag brand on drawer", palette.brand, palette.drawerBg, 4.8)
            assertContrastAtLeast("$tag brand on stage", palette.brand, palette.stageBg, 4.8)
            assertContrastAtLeast("$tag textPrimary on stage", palette.textPrimary, palette.stageBg, 13.0)
            assertContrastAtLeast("$tag textSecondary on stage", palette.textSecondary, palette.stageBg, 7.0)
            assertContrastAtLeast("$tag textMuted on stage", palette.textMuted, palette.stageBg, 5.0)
            assertContrastAtLeast(
                "$tag badgeDockedText on badgeDockedFill",
                palette.badgeDockedText,
                palette.badgeDockedFill,
                10.5,
            )
            assertContrastAtLeast(
                "$tag badgeFullText on badgeFullFill",
                palette.badgeFullText,
                palette.badgeFullFill or -0x1000000,
                12.0,
            )
            assertContrastAtLeast(
                "$tag hudText on hudPillBottom",
                palette.hudText,
                palette.hudPillBottom or -0x1000000,
                11.0,
            )
        }

        // 浅色胶囊在全屏与停靠下保持浅白质感，同时全屏半透柔和不过曝、停靠比纯白焦点卡更克制
        assertTrue(
            "LIGHT badgeFullFill should stay light",
            Oklch.fromArgb(light.badgeFullFill).l > 0.90f,
        )
        assertTrue(
            "LIGHT badgeFullFill should be softer translucent than opaque white",
            ((light.badgeFullFill ushr 24) and 0xFF) in 0x90..0xC0,
        )
        assertContrastAtLeast("DARK badgeDockedText on badgeDockedFill", dark.badgeDockedText, dark.badgeDockedFill, 11.0)

        // 浅色主题高对比度与表面层次专项防退化：确保长辈远距清晰、选中卡/徽标/进度槽均不发虚
        assertContrastAtLeast("LIGHT textPrimary on drawer", light.textPrimary, light.drawerBg, 14.0)
        assertContrastAtLeast("LIGHT textPrimary on stage", light.textPrimary, light.stageBg, 14.0)
        assertContrastAtLeast("LIGHT textSecondary on drawer", light.textSecondary, light.drawerBg, 9.5)
        assertContrastAtLeast("LIGHT textSecondary on stage", light.textSecondary, light.stageBg, 9.0)
        assertContrastAtLeast("LIGHT textMuted on drawer", light.textMuted, light.drawerBg, 7.0)
        assertContrastAtLeast("LIGHT textMuted on stage", light.textMuted, light.stageBg, 6.5)
        assertContrastAtLeast("LIGHT textSection on drawer", light.textSection, light.drawerBg, 6.0)
        assertContrastAtLeast("LIGHT brand on drawer", light.brand, light.drawerBg, 5.2)
        assertContrastAtLeast("LIGHT brand on stage", light.brand, light.stageBg, 5.0)
        assertContrastAtLeast("LIGHT brand on tvFocusTop", light.brand, light.tvFocusTop, 6.0)
        assertContrastAtLeast("LIGHT brand on phonePlayingTop", light.brand, light.phonePlayingTop, 6.0)
        assertContrastAtLeast("LIGHT badgeDockedText on badgeDockedFill", light.badgeDockedText, light.badgeDockedFill, 10.5)
        assertContrastAtLeast("LIGHT starOutline on drawer", light.starOutline, light.drawerBg, 5.5)
        // 浅色表面分离度：纯白焦点/播放卡相对抽屉底、柔白徽标相对舞台底、停靠进度槽相对舞台底均须明确可辨
        assertEquals("LIGHT tvFocusTop should be opaque", 0xFF, (light.tvFocusTop ushr 24) and 0xFF)
        assertEquals("LIGHT phonePlayingTop should be opaque", 0xFF, (light.phonePlayingTop ushr 24) and 0xFF)
        assertContrastAtLeast("LIGHT tvFocusTop vs drawerBg", light.tvFocusTop, light.drawerBg, 1.12)
        assertTrue(
            "LIGHT badgeDockedFill should sit between stageBg and pure-white focus card",
            Oklch.fromArgb(light.badgeDockedFill).l in
                (Oklch.fromArgb(light.stageBg).l + 0.03f)..(Oklch.fromArgb(light.tvFocusTop).l - 0.02f),
        )
        assertContrastAtLeast("LIGHT badgeDockedFill vs stageBg", light.badgeDockedFill, light.stageBg, 1.14)
        assertTrue(
            "LIGHT badgeDockedText should be calmer than textPrimary",
            Oklch.fromArgb(light.badgeDockedText).l > Oklch.fromArgb(light.textPrimary).l,
        )
        assertContrastAtLeast("LIGHT trackDocked vs stageBg", light.trackDocked, light.stageBg, 1.65)
    }

    @Test
    fun autoThemeFollowsSystemOnModernPhonesAndFallsBackToDarkOnTvOrLegacy() {
        // 显式深浅不受系统主题与设备类型影响
        assertFalse(OklchTheme.resolveIsLight(ThemeMode.DARK, isTv = false, Build.VERSION_CODES.Q, Configuration.UI_MODE_NIGHT_NO))
        assertTrue(OklchTheme.resolveIsLight(ThemeMode.LIGHT, isTv = true, Build.VERSION_CODES.P, Configuration.UI_MODE_NIGHT_YES))

        // Android 10+ 手机/平板：自动模式严格跟随系统深浅主题（未定义时兜底深色）
        assertTrue(OklchTheme.resolveIsLight(ThemeMode.AUTO, isTv = false, Build.VERSION_CODES.Q, Configuration.UI_MODE_NIGHT_NO))
        assertFalse(OklchTheme.resolveIsLight(ThemeMode.AUTO, isTv = false, Build.VERSION_CODES.Q, Configuration.UI_MODE_NIGHT_YES))
        assertFalse(OklchTheme.resolveIsLight(ThemeMode.AUTO, isTv = false, Build.VERSION_CODES.Q, Configuration.UI_MODE_NIGHT_UNDEFINED))

        // Android 9 及以下老设备不支持系统深色开关：即使系统上报 NIGHT_NO 也兜底深色
        assertFalse(OklchTheme.resolveIsLight(ThemeMode.AUTO, isTv = false, Build.VERSION_CODES.P, Configuration.UI_MODE_NIGHT_NO))

        // 电视端不支持系统浅色切换：自动模式一律兜底深色
        assertFalse(OklchTheme.resolveIsLight(ThemeMode.AUTO, isTv = true, Build.VERSION_CODES.UPSIDE_DOWN_CAKE, Configuration.UI_MODE_NIGHT_NO))
        assertFalse(OklchTheme.resolveIsLight(ThemeMode.AUTO, isTv = true, Build.VERSION_CODES.UPSIDE_DOWN_CAKE, Configuration.UI_MODE_NIGHT_YES))
    }

    private fun hueDelta(h1: Float, h2: Float): Float {
        val diff = abs(h1 - h2) % 360f
        return if (diff > 180f) 360f - diff else diff
    }

    private fun assertLightnessStrictlyIncreasing(label: String, vararg colors: Int) {
        var prevL = -1f
        for ((index, color) in colors.withIndex()) {
            val currL = Oklch.fromArgb(color).l
            if (index > 0) {
                assertTrue("$label[$index]: expected L $prevL < $currL", prevL < currL)
            }
            prevL = currL
        }
    }

    private fun assertContrastAtLeast(label: String, fg: Int, bg: Int, minRatio: Double) {
        val ratio = Oklch.contrastRatio(fg, bg)
        assertTrue("$label: expected contrast >= $minRatio, got $ratio", ratio >= minRatio)
    }
}
