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
 * - [HIDDEN]：默认，只在节目浮层出现时显示时间；
 * - [ALWAYS]：浮层收起后右上角那个时钟继续留着，别的信息照常淡出。
 */
enum class ClockMode {
    HIDDEN,
    ALWAYS,
}

/**
 * 网速显示（统计本应用自身上下行网速）。
 *
 * - [HIDDEN]：默认，只在节目浮层出现时显示实时网速；
 * - [ALWAYS]：浮层收起后右上角实时网速继续留着，别的信息照常淡出。
 */
enum class NetSpeedMode {
    HIDDEN,
    ALWAYS,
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
    private const val KEY_CLOCK_MODE = "clock_mode"
    private const val KEY_NET_SPEED_MODE = "net_speed_mode"
    private const val KEY_AUTO_START_MODE = "auto_start_mode"

    fun decoderMode(context: Context): DecoderMode =
        readEnum(context, KEY_DECODER_MODE, DecoderMode.entries, DecoderMode.AUTO)

    fun saveDecoderMode(context: Context, mode: DecoderMode) =
        writeEnum(context, KEY_DECODER_MODE, DecoderMode.entries, DecoderMode.AUTO, mode)

    fun aspectMode(context: Context): AspectMode =
        readEnum(context, KEY_ASPECT_MODE, AspectMode.entries, AspectMode.FIT)

    fun saveAspectMode(context: Context, mode: AspectMode) =
        writeEnum(context, KEY_ASPECT_MODE, AspectMode.entries, AspectMode.FIT, mode)

    fun clockMode(context: Context): ClockMode =
        readEnum(context, KEY_CLOCK_MODE, ClockMode.entries, ClockMode.HIDDEN)

    fun saveClockMode(context: Context, mode: ClockMode) =
        writeEnum(context, KEY_CLOCK_MODE, ClockMode.entries, ClockMode.HIDDEN, mode)

    fun netSpeedMode(context: Context): NetSpeedMode =
        readEnum(context, KEY_NET_SPEED_MODE, NetSpeedMode.entries, NetSpeedMode.HIDDEN)

    fun saveNetSpeedMode(context: Context, mode: NetSpeedMode) =
        writeEnum(context, KEY_NET_SPEED_MODE, NetSpeedMode.entries, NetSpeedMode.HIDDEN, mode)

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
