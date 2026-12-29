package com.zentv.app.player

import com.zentv.app.data.YspClient

/**
 * AVS Audio Vivid 3A 这条音轨我们放不出来。
 *
 * 服务端用 `acode=16` 标记它，TS 里是私有流（stream_type=0xD5），
 * ExoPlayer 的 TS 解析器只认已知流类型，私有流直接忽略：
 * 取流后根本没有音频轨，设备上装了解码器也没用。
 */
object AudioCapability {

    /** 服务端标记这条音轨的 acode 值 */
    const val AC_AV3A = 16

    /** 纯音频的档位，没有画面 */
    private const val FN_AUDIO = "audio"

    /** 这一档在这台设备上放得出来吗：侧边栏只列放得出来的，播放前也拿它把关 */
    fun isPlayable(definition: YspClient.Definition): Boolean =
        definition.fn != FN_AUDIO && definition.acode != AC_AV3A

    /**
     * 当前服务端下发的档位 [actualFn] 放不出来时，挑一个能放的回退档位名：
     * 优先默认档 [YspClient.DEFAULT_DEFN]，否则取清单里第一个可播档位；
     * 当前档位可播、不在清单里、或清单里没有其他可播档位时返回 null。
     */
    fun pickPlayableFallback(definitions: List<YspClient.Definition>, actualFn: String): String? {
        val applied = definitions.firstOrNull { it.fn == actualFn } ?: return null
        if (isPlayable(applied)) return null
        val fallback = definitions.firstOrNull {
            it.fn == YspClient.DEFAULT_DEFN && isPlayable(it)
        } ?: definitions.firstOrNull { isPlayable(it) }
        return fallback?.fn?.takeIf { it != actualFn }
    }
}
