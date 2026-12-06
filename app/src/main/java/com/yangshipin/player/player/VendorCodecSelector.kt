package com.yangshipin.player.player

import android.os.Build
import android.util.Log
import androidx.media3.common.MimeTypes
import androidx.media3.exoplayer.mediacodec.MediaCodecInfo
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.mediacodec.MediaCodecUtil
import java.util.Locale

/**
 * 解码器选择：硬解优先，厂商解码器按已知稳定性排名，软解只兜底。
 * 老设备落到 `omx.google.h264.decoder` 软解会明显卡，排名表就是为此。
 */
class VendorCodecSelector(
    private val logTag: String = "YspTv",
) : MediaCodecSelector {

    override fun getDecoderInfos(
        mimeType: String,
        secure: Boolean,
        tunneling: Boolean,
    ): List<MediaCodecInfo> {
        val infos = MediaCodecSelector.DEFAULT.getDecoderInfos(mimeType, secure, tunneling)
        if (!MimeTypes.isVideo(mimeType)) return infos

        // 排名低于 RANK_LAST_CHANCE 的和软解都排除；一个都没有时退回默认列表
        val minRank = RANK_LAST_CHANCE
        val filtered = infos.filter { info ->
            rankFor(info.name) >= minRank && !info.softwareOnly
        }.sortedWith(
            compareByDescending<MediaCodecInfo> { rankFor(it.name) }
                .thenByDescending { it.hardwareAccelerated },
        )

        val desc = filtered.take(6).joinToString(", ") {
            "${it.name}[rank=${rankFor(it.name)},hw=${it.hardwareAccelerated},sw=${it.softwareOnly}]"
        }
        Log.i(
            logTag,
            "codec discovery mime=$mimeType device=${Build.MANUFACTURER}/${Build.MODEL} " +
                "api=${Build.VERSION.SDK_INT} secure=$secure tunneling=$tunneling candidates=[$desc]",
        )
        if (filtered.isEmpty()) {
            Log.w(logTag, "no hardware decoder for $mimeType, fallback to default list")
            return infos
        }
        return filtered
    }

    companion object {
        private const val RANK_NO_SENSE = 0
        private const val RANK_SOFTWARE = 200
        private const val RANK_LAST_CHANCE = 600
        private const val RANK_ACCEPTABLE = 700
        private const val RANK_TESTED = 800

        /** 厂商硬解排名；未列出的按 RANK_ACCEPTABLE 处理 */
        private val KNOWN_CODEC_RANKS: Map<String, Int> = mapOf(
            "omx.nvidia.h264.decode" to RANK_TESTED,
            "omx.nvidia.h264.decode.secure" to 300,
            "omx.intel.hw_vd.h264" to 801,
            "omx.intel.videodecoder.avc" to RANK_TESTED,
            "omx.qcom.video.decoder.avc" to RANK_TESTED,
            "omx.ittiam.video.decoder.avc" to RANK_NO_SENSE,
            "omx.sec.avc.dec" to RANK_TESTED,
            "omx.sec.avc.decoder" to 799,
            "omx.sec.avcdec" to 798,
            "omx.sec.avc.sw.dec" to RANK_SOFTWARE,
            "omx.exynos.avc.dec" to RANK_TESTED,
            "omx.exynos.avc.decoder" to 799,
            "omx.k3.video.decoder.avc" to RANK_TESTED,
            "omx.img.msvdx.decoder.avc" to RANK_TESTED,
            "omx.ti.ducati1.video.decoder" to RANK_TESTED,
            "omx.rk.video_decoder.avc" to RANK_TESTED,
            "omx.amlogic.avc.decoder.awesome" to RANK_TESTED,
            "omx.marvell.video.hw.coda7542decoder" to RANK_TESTED,
            "omx.marvell.video.h264decoder" to RANK_SOFTWARE,
            "omx.google.h264.decoder" to RANK_SOFTWARE,
            "omx.google.h264.lc.decoder" to RANK_SOFTWARE,
            "omx.k3.ffmpeg.decoder" to RANK_SOFTWARE,
            "omx.ffmpeg.video.decoder" to RANK_SOFTWARE,
            "omx.sprd.soft.h264.decoder" to RANK_SOFTWARE,
            "c2.android.avc.decoder" to RANK_LAST_CHANCE,
            "c2.android.hevc.decoder" to RANK_LAST_CHANCE,
            "c2.rk.avc.decoder" to RANK_LAST_CHANCE,
            "c2.rk.hevc.decoder" to RANK_LAST_CHANCE,
            "c2.qti.avc.decoder" to RANK_LAST_CHANCE,
            "c2.qti.hevc.decoder" to RANK_LAST_CHANCE,
        )

        fun rankFor(codecName: String): Int {
            val lower = codecName.lowercase(Locale.US)
            KNOWN_CODEC_RANKS[lower]?.let { return it }
            // 名字里带 soft / sw 的一律当软解
            if (lower.contains("soft") || lower.contains(".sw.")) return RANK_SOFTWARE
            return RANK_ACCEPTABLE
        }
    }
}
