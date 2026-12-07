package com.zentv.app.data

import android.content.Context

/**
 * 解码器偏好。
 *
 * - [AUTO]：现在的默认行为，按稳定性排硬解 → 软解，出过事的换人；
 * - [HARDWARE] / [SOFTWARE]：只在对应那一类里选，设备上一个这类解码器都没有时才退回 [AUTO]。
 *   这是排查用的强制档位，老盒子硬解花屏时让老人（或被指导的人）切到软解。
 */
enum class DecoderMode {
    AUTO,
    HARDWARE,
    SOFTWARE,
}

/**
 * 画面比例。
 *
 * - [FIT]：保持视频原始比例，屏幕比例对不上时留黑边（电视、长屏手机、4:3 电视都安全）；
 * - [STRETCH]：铺满整屏，比例会被拉变形；
 * - [CROP]：保持原始比例铺满整屏，超出的部分裁掉。
 */
enum class AspectMode {
    FIT,
    STRETCH,
    CROP,
}

/** 按设备记住播放相关的选择。默认自动和适应屏幕，别让一次误操作改变所有人的播放路径 */
object PlaybackSettings {

    private const val KEY_DECODER_MODE = "decoder_mode"
    private const val KEY_ASPECT_MODE = "aspect_mode"

    fun decoderMode(context: Context): DecoderMode {
        val raw = prefs(context).getString(KEY_DECODER_MODE, null) ?: return DecoderMode.AUTO
        return DecoderMode.values().firstOrNull { it.name == raw } ?: DecoderMode.AUTO
    }

    fun saveDecoderMode(context: Context, mode: DecoderMode) {
        if (mode == decoderMode(context)) return
        prefs(context).edit().putString(KEY_DECODER_MODE, mode.name).apply()
    }

    fun aspectMode(context: Context): AspectMode {
        val raw = prefs(context).getString(KEY_ASPECT_MODE, null) ?: return AspectMode.FIT
        return AspectMode.values().firstOrNull { it.name == raw } ?: AspectMode.FIT
    }

    fun saveAspectMode(context: Context, mode: AspectMode) {
        if (mode == aspectMode(context)) return
        prefs(context).edit().putString(KEY_ASPECT_MODE, mode.name).apply()
    }

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(Channels.PREFS_NAME, Context.MODE_PRIVATE)
}
