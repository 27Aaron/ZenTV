package com.zentv.app.player

import android.util.Log
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.mediacodec.MediaCodecInfo
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import com.zentv.app.data.DecoderMode
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * 解码器选择：硬解优先，厂商解码器按已知稳定性排名，软解排在后面兜底。
 * 老设备落到 `omx.google.h264.decoder` 软解会明显卡，排名表就是为此。
 *
 * 排好的顺序：没出过事的硬解 → 软解 → 这次运行里出过事的
 * （最早出事的在前）→ 已知有问题的硬解。
 * 出过事的一个不剩时，最早出事的排到最前面，重连时先轮到它，见 [rank]。
 *
 * 解码器**初始化**失败不用这里管，ExoPlayer 顺着这份清单往下试（`setEnableDecoderFallback`）。
 * 它管不了的是另外两种：初始化成功、跑起来才报错；初始化成功却不出帧。
 * 这两种由播放器发现后调 [demote]，该解码器在这次运行里不再优先，
 * 下次起播直接换下一个。
 */
@androidx.annotation.OptIn(UnstableApi::class)
class VendorCodecSelector(
    /** 设备上有哪些解码器，默认问 ExoPlayer 自带的清单 */
    private val platform: MediaCodecSelector = MediaCodecSelector.DEFAULT,
) : MediaCodecSelector {

    /** 一次查询：哪个类型的解码器、要不要安全解码、要不要带隧道播放、当前是哪种解码偏好 */
    private data class Query(
        val mimeType: String,
        val secure: Boolean,
        val tunneling: Boolean,
        val mode: DecoderMode,
    )

    /**
     * 排好序的清单。设备上的解码器不会变，同一份查询只排一次；
     * 出过事的解码器每多一个就整体换一份，旧清单跟着作废。
     */
    private class Ranked(val failed: List<String>) {
        val lists = ConcurrentHashMap<Query, List<MediaCodecInfo>>()
    }

    /** 解码偏好。换档只影响之后的查询，播放器要重新起播才会用上新清单 */
    @Volatile
    private var mode: DecoderMode = DecoderMode.AUTO

    fun setMode(value: DecoderMode) {
        mode = value
    }

    override fun getDecoderInfos(
        mimeType: String,
        secure: Boolean,
        tunneling: Boolean,
    ): List<MediaCodecInfo> = rankedInfos(Query(mimeType, secure, tunneling, mode))

    private fun rankedInfos(query: Query): List<MediaCodecInfo> {
        val snapshot = ranked
        return snapshot.lists.getOrPut(query) {
            rank(platform.getDecoderInfos(query.mimeType, query.secure, query.tunneling), query, snapshot.failed)
        }
    }

    /**
     * [codecName] 跑的时候出了问题：这次运行里不再优先用它。
     *
     * [mimeType] 非空时只看这一种 MIME 的清单有没有换出新候选，
     * 避免历史上查过的另一种 MIME（如 HEVC）干扰判断。
     * 只有 [codecName] 是本次运行里**新**出事的解码器、
     * 且对应清单确实换出未出事的首位候选时才返回 true，
     * 从数学上保证最多重试 N 次必然终止，绝不会在几个坏解码器之间死循环。
     */
    fun demote(codecName: String, mimeType: String? = null): Boolean {
        val before = ranked
        val alreadyFailed = codecName in before.failed
        val failed = listOf(codecName) + before.failed.filterNot { it == codecName }
        ranked = Ranked(failed)
        if (alreadyFailed) return false
        val currentMode = mode
        val queries = before.lists.keys.filter {
            it.mode == currentMode && (mimeType == null || it.mimeType == mimeType)
        }
        return queries.any { query ->
            val was = before.lists.getValue(query).map { it.name }
            if (codecName !in was) return@any false
            val now = namesOf(query)
            was != now && now.isNotEmpty() && now.first() !in failed
        }
    }

    /** 这份查询现在排好的名字。解码器清单问不到（极少见）就当没有 */
    private fun namesOf(query: Query): List<String> =
        runCatching { rankedInfos(query) }
            .getOrDefault(emptyList())
            .map { it.name }

    /**
     * 排出优先顺序。出过事的解码器按最早出事的在前排在兜底位：
     * 没出过事的都初始化不了时，ExoPlayer 顺着清单往下试也能轮换到隔得最久的那一个。
     *
     * 硬解/软解偏好只筛候选清单：设备上一个对应类型的解码器都没有时退回全部，
     * 否则这台设备就彻底没画面了。
     */
    private fun rank(
        infos: List<MediaCodecInfo>,
        query: Query,
        failed: List<String>,
    ): List<MediaCodecInfo> {
        if (infos.isEmpty()) return infos
        val video = MimeTypes.isVideo(query.mimeType)
        val candidates = if (!video) {
            infos
        } else {
            when (query.mode) {
                DecoderMode.AUTO -> infos
                DecoderMode.HARDWARE -> infos.filterNot { isSoftware(it) }.ifEmpty { infos }
                DecoderMode.SOFTWARE -> infos.filter { isSoftware(it) }.ifEmpty { infos }
            }
        }

        // 先把已知坏解码器分离到最末尾，防止它们出事后反被提进 triedOldestFirst 排到正常解码器前面
        val (knownBad, usable) = candidates.partition { isKnownBad(it, video) }
        // failed 是最近出事在前；asReversed() 让最早出事的排在前面，两种分支顺序一致
        val triedOldestFirst = failed.asReversed().mapNotNull { name -> usable.firstOrNull { it.name == name } }
        val working = usable.filterNot { it.name in failed }
        val ordered =
            if (!video) {
                working
            } else {
                val (software, hardware) = working.partition { isSoftware(it) }
                hardware.sortedWith(
                    compareByDescending<MediaCodecInfo> { rankFor(it.name) }
                        .thenByDescending { it.hardwareAccelerated },
                ) + software
            }

        if (ordered.isEmpty()) {
            val restart = triedOldestFirst + knownBad
            Log.w(
                TAG,
                "every decoder for ${query.mimeType} failed in this run, start over from the one that failed first: " +
                    restart.joinToString(", ") { it.name },
            )
            return restart
        }
        Log.i(
            TAG,
            "codec discovery mode=${query.mode} mime=${query.mimeType} secure=${query.secure} " +
                "tunneling=${query.tunneling} candidates=[" +
                ordered.joinToString(", ") {
                    "${it.name}[rank=${rankFor(it.name)},hw=${it.hardwareAccelerated},sw=${it.softwareOnly}]"
                } + "]",
        )
        return buildList(ordered.size + triedOldestFirst.size + knownBad.size) {
            addAll(ordered)
            addAll(triedOldestFirst)
            addAll(knownBad)
        }
    }

    /**
     * Android 5~9（API 21~28）没有 MediaCodecInfo.isSoftwareOnly()，
     * Media3 只靠前缀认得出 google / ffmpeg / sec.sw / c2.android 这几种；
     * 厂商自带软解（omx.pv / omx.avcodec / k3.ffmpeg / sprd.soft / marvell 等）
     * 的 softwareOnly 是 false，按排名表和名字一并归到软解，
     * 防止被误判成 knownBad 垫到出过事的硬解后面。
     */
    private fun isSoftware(info: MediaCodecInfo): Boolean =
        info.softwareOnly || rankFor(info.name) == RANK_SOFTWARE

    /** 已知会出问题的硬解：排名低于可用线且不是软解。只用于安全解码的那几个也算，这个应用用不上 */
    private fun isKnownBad(info: MediaCodecInfo, video: Boolean): Boolean =
        video && !isSoftware(info) && rankFor(info.name) < RANK_LAST_CHANCE

    companion object {
        private const val TAG = "YspCodec"

        /** 已知会出问题的解码器，一律不用 */
        private const val RANK_NO_SENSE = 0

        internal const val RANK_SOFTWARE = 200

        /** 只用于安全解码，这个应用用不上，让它排在可用线以下 */
        private const val RANK_SECURE_ONLY = 300

        /** 可用线：排名低于它的硬解一律不用 */
        private const val RANK_LAST_CHANCE = 600

        /** 没收录的解码器按这个算 */
        private const val RANK_ACCEPTABLE = 700

        /** 实测稳的 */
        private const val RANK_TESTED = 800

        /** 实测稳，而且比同设备上别的硬解更好用 */
        private const val RANK_PREFERRED = 801

        /**
         * 这次运行里出过事的解码器，最近出事的排在最前面；排序时反过来让最早出事的排前面。
         * 放在伴生对象里是因为播放器会跟着页面重建，出过事这件事得记到进程结束；
         * 下次冷启动重新给机会。
         */
        @Volatile
        private var ranked = Ranked(emptyList())

        /** 忘掉出过事的记录，只给单元测试用 */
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
            "c2.android.avc.decoder" to RANK_SOFTWARE,
            "c2.android.hevc.decoder" to RANK_SOFTWARE,
            "c2.rk.avc.decoder" to RANK_TESTED,
            "c2.rk.hevc.decoder" to RANK_TESTED,
            "c2.qti.avc.decoder" to RANK_TESTED,
            "c2.qti.hevc.decoder" to RANK_TESTED,
        )

        /** 按解码器名字判断是否属于软解（用于运行期只有 decoderName 时的快速判断） */
        internal fun isSoftwareName(codecName: String): Boolean = rankFor(codecName) == RANK_SOFTWARE

        /**
         * 已知表之后按厂商前缀兜底，规则和 ijkplayer 的 `IjkMediaCodecInfo` 一致。
         * 这些名字的软解在 API 21~28 上 Media3 认不出来（softwareOnly == false），
         * 只靠精确表又会漏掉它们的其他变体，所以按前缀归类。
         */
        fun rankFor(codecName: String): Int {
            val lower = codecName.lowercase(Locale.US)
            KNOWN_CODEC_RANKS[lower]?.let { return it }
            when {
                lower.startsWith("omx.pv") ||
                    lower.startsWith("omx.google.") ||
                    lower.startsWith("omx.ffmpeg.") ||
                    lower.startsWith("omx.k3.ffmpeg.") ||
                    lower.startsWith("omx.avcodec.") ||
                    (lower.startsWith("omx.qti.video.decoder") && lower.contains("sw")) ->
                    return RANK_SOFTWARE
                lower.startsWith("omx.ittiam.") -> return RANK_NO_SENSE
                // minSdk 21，参考实现里 API < 18 才降级的分支在这里恒不成立
                lower.startsWith("omx.mtk.") -> return RANK_TESTED
            }
            if (lower.contains("soft") || lower.contains(".sw.")) return RANK_SOFTWARE
            return RANK_ACCEPTABLE
        }
    }
}
