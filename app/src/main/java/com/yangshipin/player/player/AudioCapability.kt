package com.yangshipin.player.player

import com.yangshipin.player.data.YspClient

/**
 * AVS Audio Vivid 3A 这条音轨我们放不出来。
 *
 * 服务端用 `acode=16` 标记它，在 TS 里是私有流（stream_type=0xD5）。
 * ExoPlayer 的 TS 解析器只处理已知流类型，遇到私有流直接忽略。
 * 取流后根本没有音频轨，设备上装了解码器也没用。
 */
object AudioCapability {

    /** 服务端标记这条音轨的 acode 值 */
    const val AC_AV3A = 16

    /** 纯音频的档位，没有画面 */
    private const val FN_AUDIO = "audio"

    fun supportsAv3a(): Boolean = false

    /** 这一档在这台设备上放得出来吗：侧边栏只列放得出来的，播放前也拿它把关 */
    fun isPlayable(definition: YspClient.Definition): Boolean =
        definition.fn != FN_AUDIO &&
            (definition.acode != AC_AV3A || supportsAv3a())
}
