package com.zentv.app.data

import android.content.ComponentName
import android.content.Context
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
    private const val KEY_AUTO_START_MODE = "auto_start_mode"

    fun decoderMode(context: Context): DecoderMode {
        val raw = prefs(context).getString(KEY_DECODER_MODE, null) ?: return DecoderMode.AUTO
        return DecoderMode.entries.firstOrNull { it.name == raw } ?: DecoderMode.AUTO
    }

    fun saveDecoderMode(context: Context, mode: DecoderMode) {
        if (mode == decoderMode(context)) return
        prefs(context).edit().putString(KEY_DECODER_MODE, mode.name).apply()
    }

    fun aspectMode(context: Context): AspectMode {
        val raw = prefs(context).getString(KEY_ASPECT_MODE, null) ?: return AspectMode.FIT
        return AspectMode.entries.firstOrNull { it.name == raw } ?: AspectMode.FIT
    }

    fun saveAspectMode(context: Context, mode: AspectMode) {
        if (mode == aspectMode(context)) return
        prefs(context).edit().putString(KEY_ASPECT_MODE, mode.name).apply()
    }

    fun clockMode(context: Context): ClockMode {
        val raw = prefs(context).getString(KEY_CLOCK_MODE, null) ?: return ClockMode.HIDDEN
        return ClockMode.entries.firstOrNull { it.name == raw } ?: ClockMode.HIDDEN
    }

    fun saveClockMode(context: Context, mode: ClockMode) {
        if (mode == clockMode(context)) return
        prefs(context).edit().putString(KEY_CLOCK_MODE, mode.name).apply()
    }

    fun autoStartMode(context: Context): AutoStartMode {
        val raw = prefs(context).getString(KEY_AUTO_START_MODE, null) ?: return AutoStartMode.OFF
        return AutoStartMode.entries.firstOrNull { it.name == raw } ?: AutoStartMode.OFF
    }

    fun saveAutoStartMode(context: Context, mode: AutoStartMode) {
        if (mode != autoStartMode(context)) {
            prefs(context).edit().putString(KEY_AUTO_START_MODE, mode.name).apply()
        }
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

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(Channels.PREFS_NAME, Context.MODE_PRIVATE)
}
