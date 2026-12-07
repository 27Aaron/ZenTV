package com.zentv.app.data

import android.content.Context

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

/** 按设备记住播放相关的选择，默认自动和适应屏幕 */
object PlaybackSettings {

    private const val KEY_DECODER_MODE = "decoder_mode"
    private const val KEY_ASPECT_MODE = "aspect_mode"
    private const val KEY_CLOCK_MODE = "clock_mode"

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

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(Channels.PREFS_NAME, Context.MODE_PRIVATE)
}
