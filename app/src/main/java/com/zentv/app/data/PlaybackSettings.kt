package com.zentv.app.data

import android.content.ComponentName
import android.content.Context
import android.content.SharedPreferences
import android.content.pm.PackageManager
import com.zentv.app.BootReceiver

/**
 * 解码器偏好。
 *
 * - [AUTO]：默认，按稳定性排硬解 → 软解，出过事的换人；
 * - [HARDWARE] / [SOFTWARE]：只在该类里选，设备上一个都没有时才退回 [AUTO]。
 *   排查用的强制档位，老盒子硬解花屏时切到软解。
 */
enum class DecoderMode {
    AUTO,
    HARDWARE,
    SOFTWARE,
}

/**
 * 画面比例。
 *
 * - [FIT]：保持视频原始比例，屏幕比例对不上时留黑边；
 * - [STRETCH]：铺满整屏，比例会被拉变形；
 * - [CROP]：保持原始比例铺满整屏，超出的部分裁掉。
 */
enum class AspectMode {
    FIT,
    STRETCH,
    CROP,
}

/**
 * 时间显示。
 *
 * - [OFF]：彻底关闭，全屏与浮层都不显示右上角时钟；
 * - [OVERLAY]：默认，仅在节目浮层或面板展开时显示时钟；
 * - [ALWAYS]：浮层收起后右上角时钟继续以柔和半透留驻。
 */
enum class ClockMode {
    OFF,
    OVERLAY,
    ALWAYS,
}

/**
 * 网速显示（统计本应用自身上下行网速）。
 *
 * - [OFF]：默认，彻底关闭，全屏与浮层都不显示实时网速且不采样；
 * - [OVERLAY]：仅在节目浮层或面板展开时显示实时网速；
 * - [ALWAYS]：浮层收起后右上角实时网速继续以柔和半透留驻。
 */
enum class NetSpeedMode {
    OFF,
    OVERLAY,
    ALWAYS,
}

/**
 * 主题配色（基于 OKLCH 感知均匀色空间生成深色与浅色两套语义调色板）。
 *
 * - [AUTO]：默认，在支持系统深色模式的非电视设备（Android 10 / API 29+）上跟随系统深浅主题；
 *   电视端及 Android 9 及以下老设备不支持系统切换，统一兜底深色；
 * - [LIGHT]：宣纸白抽屉 + 暖灰石停靠舞台的浅色主题（全屏观影黑边仍保持纯黑）；
 * - [DARK]：曜石暗场深色主题，兼顾暗室电视观影与低眩光阅读。
 */
enum class ThemeMode {
    AUTO,
    LIGHT,
    DARK,
}

/**
 * 开机自启（仅电视端展示，默认关闭）。
 *
 * - [OFF]：默认，开机不自动拉起；
 * - [ON]：电视或盒子开机完成后自动进入直播页，直达上次观看频道。
 */
enum class AutoStartMode {
    OFF,
    ON,
}

/** 按设备记住播放相关的选择，默认自动和适应屏幕 */
object PlaybackSettings {

    private const val KEY_DECODER_MODE = "decoder_mode"
    private const val KEY_ASPECT_MODE = "aspect_mode"
    private const val KEY_THEME_MODE = "theme_mode"
    private const val KEY_CLOCK_MODE = "clock_mode"
    private const val KEY_NET_SPEED_MODE = "net_speed_mode"
    private const val KEY_AUTO_START_MODE = "auto_start_mode"
    /** v0.8.0 及以前两档开关落盘的旧值：升级后时间平滑映射为「显示」，网速映射为「关闭」 */
    private const val LEGACY_HIDDEN = "HIDDEN"

    fun decoderMode(context: Context): DecoderMode =
        readEnum(context, KEY_DECODER_MODE, DecoderMode.entries, DecoderMode.AUTO)

    fun saveDecoderMode(context: Context, mode: DecoderMode) =
        writeEnum(context, KEY_DECODER_MODE, DecoderMode.entries, DecoderMode.AUTO, mode)

    fun aspectMode(context: Context): AspectMode =
        readEnum(context, KEY_ASPECT_MODE, AspectMode.entries, AspectMode.FIT)

    fun saveAspectMode(context: Context, mode: AspectMode) =
        writeEnum(context, KEY_ASPECT_MODE, AspectMode.entries, AspectMode.FIT, mode)

    fun themeMode(context: Context): ThemeMode =
        parseThemeMode(appPrefs(context).getString(KEY_THEME_MODE, null))

    fun saveThemeMode(context: Context, mode: ThemeMode) {
        val prefs = appPrefs(context)
        if (mode == parseThemeMode(prefs.getString(KEY_THEME_MODE, null))) return
        prefs.edit().putString(KEY_THEME_MODE, mode.name).apply()
    }

    internal fun parseThemeMode(raw: String?): ThemeMode = when (raw) {
        ThemeMode.AUTO.name -> ThemeMode.AUTO
        ThemeMode.LIGHT.name -> ThemeMode.LIGHT
        ThemeMode.DARK.name -> ThemeMode.DARK
        else -> ThemeMode.AUTO
    }

    fun clockMode(context: Context): ClockMode =
        parseClockMode(appPrefs(context).getString(KEY_CLOCK_MODE, null))

    fun saveClockMode(context: Context, mode: ClockMode) {
        val prefs = appPrefs(context)
        if (mode == parseClockMode(prefs.getString(KEY_CLOCK_MODE, null))) return
        prefs.edit().putString(KEY_CLOCK_MODE, mode.name).apply()
    }

    fun netSpeedMode(context: Context): NetSpeedMode =
        parseNetSpeedMode(appPrefs(context).getString(KEY_NET_SPEED_MODE, null))

    fun saveNetSpeedMode(context: Context, mode: NetSpeedMode) {
        val prefs = appPrefs(context)
        if (mode == parseNetSpeedMode(prefs.getString(KEY_NET_SPEED_MODE, null))) return
        prefs.edit().putString(KEY_NET_SPEED_MODE, mode.name).apply()
    }

    internal fun parseClockMode(raw: String?): ClockMode = when (raw) {
        ClockMode.OFF.name -> ClockMode.OFF
        ClockMode.OVERLAY.name, LEGACY_HIDDEN -> ClockMode.OVERLAY
        ClockMode.ALWAYS.name -> ClockMode.ALWAYS
        else -> ClockMode.OVERLAY
    }

    internal fun parseNetSpeedMode(raw: String?): NetSpeedMode = when (raw) {
        NetSpeedMode.OFF.name, LEGACY_HIDDEN -> NetSpeedMode.OFF
        NetSpeedMode.OVERLAY.name -> NetSpeedMode.OVERLAY
        NetSpeedMode.ALWAYS.name -> NetSpeedMode.ALWAYS
        else -> NetSpeedMode.OFF
    }

    fun autoStartMode(context: Context): AutoStartMode =
        readEnum(context, KEY_AUTO_START_MODE, AutoStartMode.entries, AutoStartMode.OFF)

    fun saveAutoStartMode(context: Context, mode: AutoStartMode) {
        writeEnum(context, KEY_AUTO_START_MODE, AutoStartMode.entries, AutoStartMode.OFF, mode)
        syncBootReceiver(context, mode)
    }

    /** 按开关同步 BootReceiver 启用态：关闭时彻底禁用组件，系统开机不再拉起本应用进程 */
    fun syncBootReceiver(context: Context, mode: AutoStartMode) {
        val appCtx = context.applicationContext
        val desired = if (mode == AutoStartMode.ON) {
            PackageManager.COMPONENT_ENABLED_STATE_ENABLED
        } else {
            PackageManager.COMPONENT_ENABLED_STATE_DISABLED
        }
        runCatching {
            val component = ComponentName(appCtx, BootReceiver::class.java)
            if (appCtx.packageManager.getComponentEnabledSetting(component) != desired) {
                appCtx.packageManager.setComponentEnabledSetting(
                    component,
                    desired,
                    PackageManager.DONT_KILL_APP,
                )
            }
        }
    }

    private fun <E : Enum<E>> readEnum(
        context: Context,
        key: String,
        entries: List<E>,
        default: E,
    ): E = readEnumFrom(appPrefs(context), key, entries, default)

    private fun <E : Enum<E>> writeEnum(
        context: Context,
        key: String,
        entries: List<E>,
        default: E,
        mode: E,
    ) {
        val prefs = appPrefs(context)
        if (mode == readEnumFrom(prefs, key, entries, default)) return
        prefs.edit().putString(key, mode.name).apply()
    }

    private fun <E : Enum<E>> readEnumFrom(
        prefs: SharedPreferences,
        key: String,
        entries: List<E>,
        default: E,
    ): E {
        val raw = prefs.getString(key, null) ?: return default
        return entries.firstOrNull { it.name == raw } ?: default
    }
}
