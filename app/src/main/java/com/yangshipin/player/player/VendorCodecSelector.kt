package com.yangshipin.player.player

import android.util.Log
import androidx.media3.common.MimeTypes
import androidx.media3.exoplayer.mediacodec.MediaCodecInfo
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.common.util.UnstableApi
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * 解码器选择：硬解优先，厂商解码器按已知稳定性排名，软解排在后面兜底。
 * 老设备落到 `omx.google.h264.decoder` 软解会明显卡，排名表就是为此。
 *
 * 排好的顺序是：没出过事的硬解 → 软解 → 这次运行里出过事的 → 已知有问题的硬解。
 * 出过事的一个不剩时，最早出事的排到最前面，重连时先轮到它，见 [rank]。
 *
 * 解码器**初始化**失败不用这里管，ExoPlayer 顺着这份清单往下试（`setEnableDecoderFallback`）。
 * 它管不了的是另外两种：初始化成功、跑起来才报错；初始化成功却不出帧。
 * 这两种由播放器发现之后调 [demote]，这个解码器在这次运行里就不再优先，下次起播直接换下一个。
 * 老盒子上这两种硬解并不少见，不换的话每次重连都是同一个解码器、同一个错，一直黑屏。
 */
// 跟 ExoPlayer 一样挂在「可能变」的标记下，升级 media3 之后看一眼这几个接口还认不认
@androidx.annotation.OptIn(UnstableApi::class)
class VendorCodecSelector(
    /** 设备上有哪些解码器，默认问 ExoPlayer 自带的清单 */
    private val platform: MediaCodecSelector = MediaCodecSelector.DEFAULT,
) : MediaCodecSelector {

    /** 一次查询：哪个类型的解码器、要不要安全解码、要不要带隧道播放 */
    private data class Query(val mimeType: String, val secure: Boolean, val tunneling: Boolean)

    /**
     * 排好序的清单。设备上的解码器不会变，同一份查询只排一次；
     * 出过事的解码器每多一个就整体换一份，旧清单跟着作废。
     */
    private class Ranked(val failed: List<String>) {
        val lists = ConcurrentHashMap<Query, List<MediaCodecInfo>>()
    }

    override fun getDecoderInfos(
        mimeType: String,
        secure: Boolean,
        tunneling: Boolean,
    ): List<MediaCodecInfo> {
        val snapshot = ranked
        return snapshot.lists.getOrPut(Query(mimeType, secure, tunneling)) {
            val query = Query(mimeType, secure, tunneling)
            rank(platform.getDecoderInfos(mimeType, secure, tunneling), query, snapshot.failed)
        }
    }

    /**
     * [codecName] 跑的时候出了问题：这次运行里不再优先用它。
     *
     * 返回换了之后有没有别的解码器顶上来：清单真的变了，而且变完排在最前面的是这次运行里没出过事的。
     * 清单没变（这个解码器已经记过一笔，再排一遍还是同一个顺序）或者能试的都试过了，都返回 false。
     * 这时调用方按一般的播放出错处理，不要重来：再来一遍还是同样的结果，只是让用户多等一个看门狗的超时。
     */
    fun demote(codecName: String): Boolean {
        val before = ranked
        val failed = listOf(codecName) + before.failed.filterNot { it == codecName }
        ranked = Ranked(failed)
        return before.lists.keys.any { query ->
            val was = before.lists.getValue(query).map { it.name }
            val now = namesOf(query)
            was != now && now.isNotEmpty() && now.first() !in failed
        }
    }

    /** 这份查询现在排好的名字。解码器清单问不到（极少见）就当没有 */
    private fun namesOf(query: Query): List<String> =
        runCatching { getDecoderInfos(query.mimeType, query.secure, query.tunneling) }
            .getOrDefault(emptyList())
            .map { it.name }

    /**
     * 排出优先顺序。出过事的解码器排在最后垫底：不出过事的都初始化不了的时候，
     * ExoPlayer 自己顺着清单往下试，试到它们还有一线机会；[demote] 不会主动把出头的一个已经出过事的再拿来重来。
     */
    private fun rank(
        infos: List<MediaCodecInfo>,
        query: Query,
        failed: List<String>,
    ): List<MediaCodecInfo> {
        // 带隧道播放的查询，绝大多数设备本来就没有对应的解码器，回空表是正常的
        if (infos.isEmpty()) return infos
        val video = MimeTypes.isVideo(query.mimeType)

        val tried = failed.mapNotNull { name -> infos.firstOrNull { it.name == name } }
        val (knownBad, working) = infos.filterNot { it.name in failed }.partition { isKnownBad(it, video) }
        val ordered =
            if (!video) {
                working
            } else {
                val (software, hardware) = working.partition { it.softwareOnly }
                hardware.sortedWith(
                    compareByDescending<MediaCodecInfo> { rankFor(it.name) }
                        .thenByDescending { it.hardwareAccelerated },
                ) + software
            }

        if (ordered.isEmpty()) {
            // 没出过事的一个都不剩：退而求其次，出过事的里最早出事的排在前面。
            // 隔得最久，最可能是偶发的，下次重连先轮到它，两个轮着来，谁都不会被另一个一直挡着。
            // 重连之间隔多久由页面的重试退避掌握，这里只管顺序
            val restart = tried.asReversed() + knownBad
            Log.w(
                TAG,
                "every decoder for ${query.mimeType} failed in this run, start over from the one that failed first: " +
                    restart.joinToString(", ") { it.name },
            )
            return restart
        }
        Log.i(
            TAG,
            "codec discovery mime=${query.mimeType} secure=${query.secure} tunneling=${query.tunneling} candidates=[" +
                ordered.joinToString(", ") {
                    "${it.name}[rank=${rankFor(it.name)},hw=${it.hardwareAccelerated},sw=${it.softwareOnly}]"
                } + "]",
        )
        return ordered + tried + knownBad
    }

    /** 已知会出问题的硬解：排名低于可用线。只用于安全解码的那几个也算，这个应用用不上 */
    private fun isKnownBad(info: MediaCodecInfo, video: Boolean): Boolean =
        video && !info.softwareOnly && rankFor(info.name) < RANK_LAST_CHANCE

    companion object {
        private const val TAG = "YspCodec"

        /** 已知会出问题的解码器，一律不用 */
        private const val RANK_NO_SENSE = 0

        private const val RANK_SOFTWARE = 200

        /** 只用于安全解码，这个应用用不上，让它排在可用线以下 */
        private const val RANK_SECURE_ONLY = 300

        /** 可用线：排名低于它的一律不用 */
        private const val RANK_LAST_CHANCE = 600

        /** 没收录的解码器按这个算 */
        private const val RANK_ACCEPTABLE = 700

        /** 实测稳的 */
        private const val RANK_TESTED = 800

        /** 实测稳，而且比同设备上别的硬解更好用 */
        private const val RANK_PREFERRED = 801

        /**
         * 这次运行里出过事的解码器，最近出事的排在最前面；全都出过事时倒过来，最早出事的重连时先轮到（见 [rank]）。
         * 放在伴生对象里是因为播放器会跟着页面重建，解码器出过事这件事得记到进程结束：
         * 硬解坏了就是坏了，退出重进再拿它去碰一次，只是多黑一次屏。下次冷启动会重新给它机会。
         */
        @Volatile
        private var ranked = Ranked(emptyList())

        /** 忘掉出过事的记录，只给单元测试用：每个用例都要从干净的记录开始 */
        internal fun resetForTest() {
            ranked = Ranked(emptyList())
        }

        /**
         * 厂商硬解排名；未列出的按 [RANK_ACCEPTABLE] 处理。
         * 同一个厂商有几个名字的，用 [RANK_TESTED] 减 1、减 2 让主名字排在前面。
         */
        private val KNOWN_CODEC_RANKS: Map<String, Int> = mapOf(
            "omx.nvidia.h264.decode" to RANK_TESTED,
            "omx.nvidia.h264.decode.secure" to RANK_SECURE_ONLY,
            "omx.intel.hw_vd.h264" to RANK_PREFERRED,
            "omx.intel.videodecoder.avc" to RANK_TESTED,
            "omx.qcom.video.decoder.avc" to RANK_TESTED,
            "omx.ittiam.video.decoder.avc" to RANK_NO_SENSE,
            "omx.sec.avc.dec" to RANK_TESTED,
            "omx.sec.avc.decoder" to RANK_TESTED - 1,
            "omx.sec.avcdec" to RANK_TESTED - 2,
            "omx.sec.avc.sw.dec" to RANK_SOFTWARE,
            "omx.exynos.avc.dec" to RANK_TESTED,
            "omx.exynos.avc.decoder" to RANK_TESTED - 1,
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
