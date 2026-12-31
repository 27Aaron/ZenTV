package com.zentv.app.data

import org.junit.Assert.assertEquals
import org.junit.Test

class PlaybackSettingsTest {

    @Test
    fun parseClockModeHandlesDefaultsCurrentValuesAndLegacyMigration() {
        // 默认「显示」（仅浮层）
        assertEquals(ClockMode.OVERLAY, PlaybackSettings.parseClockMode(null))
        assertEquals(ClockMode.OVERLAY, PlaybackSettings.parseClockMode(""))
        assertEquals(ClockMode.OVERLAY, PlaybackSettings.parseClockMode("UNKNOWN"))

        // 三档当前值
        assertEquals(ClockMode.OFF, PlaybackSettings.parseClockMode("OFF"))
        assertEquals(ClockMode.OVERLAY, PlaybackSettings.parseClockMode("OVERLAY"))
        assertEquals(ClockMode.ALWAYS, PlaybackSettings.parseClockMode("ALWAYS"))

        // v0.8.0 旧值平滑迁移：旧 HIDDEN 表示「关闭常显、仅浮层显示」
        assertEquals(ClockMode.OVERLAY, PlaybackSettings.parseClockMode("HIDDEN"))
    }

    @Test
    fun parseNetSpeedModeHandlesDefaultsCurrentValuesAndLegacyMigration() {
        // 默认「关闭」（彻底隐藏且不采样）
        assertEquals(NetSpeedMode.OFF, PlaybackSettings.parseNetSpeedMode(null))
        assertEquals(NetSpeedMode.OFF, PlaybackSettings.parseNetSpeedMode(""))
        assertEquals(NetSpeedMode.OFF, PlaybackSettings.parseNetSpeedMode("UNKNOWN"))

        // 三档当前值
        assertEquals(NetSpeedMode.OFF, PlaybackSettings.parseNetSpeedMode("OFF"))
        assertEquals(NetSpeedMode.OVERLAY, PlaybackSettings.parseNetSpeedMode("OVERLAY"))
        assertEquals(NetSpeedMode.ALWAYS, PlaybackSettings.parseNetSpeedMode("ALWAYS"))

        // v0.8.0 旧值平滑迁移：旧 HIDDEN 映射为新默认「关闭」，ALWAYS 保持「常显」
        assertEquals(NetSpeedMode.OFF, PlaybackSettings.parseNetSpeedMode("HIDDEN"))
    }

    @Test
    fun parseThemeModeHandlesDefaultsAndAllModes() {
        assertEquals(ThemeMode.DARK, PlaybackSettings.parseThemeMode(null))
        assertEquals(ThemeMode.DARK, PlaybackSettings.parseThemeMode(""))
        assertEquals(ThemeMode.DARK, PlaybackSettings.parseThemeMode("UNKNOWN"))

        assertEquals(ThemeMode.DARK, PlaybackSettings.parseThemeMode("DARK"))
        assertEquals(ThemeMode.LIGHT, PlaybackSettings.parseThemeMode("LIGHT"))
        assertEquals(ThemeMode.AUTO, PlaybackSettings.parseThemeMode("AUTO"))
    }
}
