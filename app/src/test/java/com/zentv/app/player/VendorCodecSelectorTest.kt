package com.zentv.app.player

import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.mediacodec.MediaCodecInfo
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.mediacodec.TestCodecInfo
import com.zentv.app.data.DecoderMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * 解码器的排序和「出过事就换人」：在电脑上跑，不进安装包。
 *
 *     ./gradlew :app:testDebugUnitTest
 *
 * 设备上有哪些解码器由测试自己给，排序、缓存、换不换人的判断走的都是真代码。
 * 老盒子上「硬解初始化成功、跑起来才报错」全靠这几条规则才能接着放，
 * 规则在模拟器上比在真机上好验证。
 */
@androidx.annotation.OptIn(UnstableApi::class)
class VendorCodecSelectorTest {

    private val intel = TestCodecInfo.video("omx.intel.hw_vd.h264", hardware = true)
    private val nvidia = TestCodecInfo.video("omx.nvidia.h264.decode", hardware = true)
    private val qcom = TestCodecInfo.video("omx.qcom.video.decoder.avc", hardware = true)
    private val vendor = TestCodecInfo.video("omx.vendor.h264.decoder", hardware = true)
    private val soft = TestCodecInfo.video("omx.google.h264.decoder", hardware = false)
    private val broken = TestCodecInfo.video("omx.ittiam.video.decoder.avc", hardware = true)

    /** 设备上有的解码器，按系统给的顺序 */
    private var videoDecoders = listOf(qcom, vendor, broken, intel, nvidia, soft)
    private var audioDecoders = listOf<MediaCodecInfo>()

    private lateinit var selector: VendorCodecSelector

    @Before
    fun setUp() {
        VendorCodecSelector.resetForTest()
        selector = VendorCodecSelector { mimeType, _, _ ->
            when (mimeType) {
                MimeTypes.VIDEO_H264 -> videoDecoders
                MimeTypes.AUDIO_AAC -> audioDecoders
                else -> emptyList()
            }
        }
    }

    /** 视频解码器排好顺序之后的名字 */
    private fun videoOrder(): List<String> =
        selector.getDecoderInfos(MimeTypes.VIDEO_H264, secure = false, tunneling = false).map { it.name }

    private fun audioOrder(): List<String> =
        selector.getDecoderInfos(MimeTypes.AUDIO_AAC, secure = false, tunneling = false).map { it.name }

    /**
     * 没出过事时的顺序：排名靠前的硬解 → 没收录的硬解 → 软解 → 已知有问题的硬解。
     * 排名相同的保持系统给的顺序。
     */
    private val freshOrder =
        listOf(intel, qcom, nvidia, vendor, soft, broken).map { it.name }

    @Test
    fun hardwareFirstByRankThenSoftwareThenKnownBad() {
        assertEquals(freshOrder, videoOrder())
    }

    // ---- 解码偏好：自动 / 硬解 / 软解 ----

    @Test
    fun softwareModeOnlyOffersSoftwareDecoders() {
        selector.setMode(DecoderMode.SOFTWARE)
        assertEquals(listOf(soft.name), videoOrder())
    }

    @Test
    fun hardwareModeOffersEveryHardwareDecoderAndKeepsKnownBadLast() {
        selector.setMode(DecoderMode.HARDWARE)
        assertEquals(
            listOf(intel, qcom, nvidia, vendor, broken).map { it.name },
            videoOrder(),
        )
    }

    @Test
    fun switchingModeReRanksInsteadOfReusingTheCachedList() {
        assertEquals(freshOrder, videoOrder())

        selector.setMode(DecoderMode.SOFTWARE)
        assertEquals(listOf(soft.name), videoOrder())

        selector.setMode(DecoderMode.AUTO)
        assertEquals(freshOrder, videoOrder())
    }

    @Test
    fun aStrictModeFallsBackToAllDecodersWhenTheDeviceHasNoSuchKind() {
        videoDecoders = listOf(qcom, nvidia)
        selector.setMode(DecoderMode.SOFTWARE)
        assertEquals(listOf(qcom.name, nvidia.name), videoOrder())

        videoDecoders = listOf(soft)
        selector.setMode(DecoderMode.HARDWARE)
        assertEquals(listOf(soft.name), videoOrder())
    }

    @Test
    fun aStrictModeDoesNotSwitchToTheOtherKindWhenItsOnlyDecoderFails() {
        // 明确的「只用软解」：软解也放不出来就交给页面报错重连，不偷偷换回硬解
        selector.setMode(DecoderMode.SOFTWARE)
        assertEquals(listOf(soft.name), videoOrder())

        assertFalse(selector.demote(soft.name, MimeTypes.VIDEO_H264))
        assertEquals(listOf(soft.name), videoOrder())
    }

    @Test
    fun audioIgnoresTheDecoderMode() {
        val audio = TestCodecInfo.audio("c2.android.aac.decoder")
        audioDecoders = listOf(audio)
        selector.setMode(DecoderMode.SOFTWARE)
        assertEquals(listOf(audio.name), audioOrder())
    }

    @Test
    fun audioKeepsTheSystemOrderUntilOneOfThemFails() {
        val first = TestCodecInfo.audio("c2.android.inproc.aac.decoder")
        val second = TestCodecInfo.audio("c2.android.aac.decoder")
        audioDecoders = listOf(first, second)
        assertEquals(listOf(first.name, second.name), audioOrder())

        assertTrue(selector.demote(first.name))
        assertEquals(listOf(second.name, first.name), audioOrder())
    }

    @Test
    fun aFailedDecoderMovesBehindTheOnesThatWork() {
        assertEquals(freshOrder, videoOrder())
        assertTrue(selector.demote(qcom.name))
        assertEquals(
            listOf(intel, nvidia, vendor, soft, qcom, broken).map { it.name },
            videoOrder(),
        )
    }

    @Test
    fun theSameQueryIsSortedOnlyOnce() {
        val first = selector.getDecoderInfos(MimeTypes.VIDEO_H264, secure = false, tunneling = false)
        assertSame(first, selector.getDecoderInfos(MimeTypes.VIDEO_H264, secure = false, tunneling = false))

        selector.demote(intel.name)
        assertNotSame(first, selector.getDecoderInfos(MimeTypes.VIDEO_H264, secure = false, tunneling = false))
    }

    @Test
    fun nothingTakesOverBeforeAnyDecoderWasAskedFor() {
        assertFalse(selector.demote(intel.name))
    }

    @Test
    fun aDecoderThatIsNotOnThisDeviceChangesNothing() {
        assertEquals(freshOrder, videoOrder())
        assertFalse(selector.demote("omx.rk.video_decoder.avc"))
        assertEquals(freshOrder, videoOrder())
    }

    @Test
    fun softwareTakesOverWhenHardwareFails() {
        videoDecoders = listOf(qcom, soft)
        assertEquals(listOf(qcom.name, soft.name), videoOrder())

        assertTrue(selector.demote(qcom.name))
        assertEquals(listOf(soft.name, qcom.name), videoOrder())
    }

    @Test
    fun aDecoderThatWasNotFirstStillMovesBehindSoftwareWhenItFails() {
        // 排第一的那个初始化就失败，ExoPlayer 自己跳到了第二个；
        // 第二个跑起来才出错，也该让位给软解
        videoDecoders = listOf(nvidia, qcom, soft)
        assertEquals(listOf(nvidia.name, qcom.name, soft.name), videoOrder())

        assertTrue(selector.demote(qcom.name))
        assertEquals(listOf(nvidia.name, soft.name, qcom.name), videoOrder())
    }

    @Test
    fun demotingTheSameDecoderAgainStopsWhenNothingChanged() {
        videoDecoders = listOf(qcom, soft)
        assertEquals(listOf(qcom.name, soft.name), videoOrder())
        assertTrue(selector.demote(qcom.name))
        assertEquals(listOf(soft.name, qcom.name), videoOrder())

        // 软解初始化失败，ExoPlayer 自己又试回出过事的那个，又出错：
        // 清单跟上一轮一模一样，不再重来
        assertFalse(selector.demote(qcom.name))
        assertEquals(listOf(soft.name, qcom.name), videoOrder())
    }

    @Test
    fun everyDecoderGetsOneTryBeforeGivingUp() {
        videoDecoders = listOf(nvidia, qcom, soft)
        assertEquals(listOf(nvidia.name, qcom.name, soft.name), videoOrder())

        assertTrue(selector.demote(nvidia.name))
        assertEquals(listOf(qcom.name, soft.name, nvidia.name), videoOrder())

        assertTrue(selector.demote(qcom.name))
        assertEquals(listOf(soft.name, nvidia.name, qcom.name), videoOrder())

        // 都出过事了：不再自己重来，交给页面按一般的出错重连
        assertFalse(selector.demote(soft.name))
    }

    @Test
    fun onceEverythingFailedRetriesGoRoundRobinFromTheOldestFailure() {
        videoDecoders = listOf(nvidia, qcom, soft)
        selector.demote(nvidia.name)
        selector.demote(qcom.name)

        assertFalse(selector.demote(soft.name))
        // 最早出事的排到最前面：隔得最久，最可能是偶发的
        assertEquals(listOf(nvidia.name, qcom.name, soft.name), videoOrder())

        // 重连后又出事，这一下不重来，但下一次重连轮到下一个
        assertFalse(selector.demote(nvidia.name))
        assertEquals(listOf(qcom.name, soft.name, nvidia.name), videoOrder())
    }

    // ---- API 21~28 厂商软解分类、多 MIME 隔离与形式不变量属性测试 ----

    @Test
    fun api21To28VendorSoftwareDecodersAreNotMisclassifiedAsKnownBad() {
        // API 21~28 上厂商软解（ffmpeg / sprd.soft / marvell）的 softwareOnly == false，
        // 之前因为 rankFor == 200 < 600 被错分进 knownBad，导致硬解挂了后无法回退到它们
        val vendorSw = TestCodecInfo.video("omx.ffmpeg.video.decoder", hardware = true)
        val namedSw = TestCodecInfo.video("omx.vendor.soft.h264.decoder", hardware = true)
        videoDecoders = listOf(qcom, vendorSw, namedSw, broken)

        assertEquals(listOf(qcom.name, vendorSw.name, namedSw.name, broken.name), videoOrder())
        assertTrue(selector.demote(qcom.name, MimeTypes.VIDEO_H264))
        assertEquals(listOf(vendorSw.name, namedSw.name, qcom.name, broken.name), videoOrder())
    }

    @Test
    fun vendorSoftwarePrefixesAreClassifiedAsSoftware() {
        // omx.pv / omx.avcodec / k3.ffmpeg 这些名字的变体在 API 21~28 上 Media3 认不出来，
        // 之前会被当成未知硬解；按前缀补上之后，严格硬解模式不会再选中它们。
        val pv = TestCodecInfo.video("omx.pv.h264.decoder", hardware = true)
        val avcodec = TestCodecInfo.video("omx.avcodec.h264.decoder", hardware = true)
        val k3 = TestCodecInfo.video("omx.k3.ffmpeg.video.decoder", hardware = true)
        val googleHevc = TestCodecInfo.video("omx.google.hevc.decoder", hardware = true)
        val qtiSw = TestCodecInfo.video("omx.qti.video.decoder.avc.sw", hardware = true)
        val vendorSw = listOf(pv, avcodec, k3, googleHevc, qtiSw)
        videoDecoders = buildList {
            add(qcom)
            addAll(vendorSw)
            add(soft)
        }
        val softwareNames = buildList {
            addAll(vendorSw.map { it.name })
            add(soft.name)
        }
        val expectedAuto = buildList {
            add(qcom.name)
            addAll(softwareNames)
        }

        // 自动：硬解在前，这些全部归到软解桶
        assertEquals(expectedAuto, videoOrder())

        selector.setMode(DecoderMode.SOFTWARE)
        assertEquals(softwareNames, videoOrder())

        selector.setMode(DecoderMode.HARDWARE)
        assertEquals(listOf(qcom.name), videoOrder())
    }

    @Test
    fun ittiamVariantsAreKnownBadEvenWithoutAnExactTableEntry() {
        // 表里只有 omx.ittiam.video.decoder.avc，.secure / hevc 这些变体也得垫底
        val secure = TestCodecInfo.video("omx.ittiam.video.decoder.avc.secure", hardware = true)
        val hevc = TestCodecInfo.video("omx.ittiam.video.decoder.hevc", hardware = true)
        videoDecoders = listOf(qcom, secure, hevc)

        assertEquals(listOf(qcom.name, secure.name, hevc.name), videoOrder())

        selector.setMode(DecoderMode.HARDWARE)
        assertEquals(listOf(qcom.name, secure.name, hevc.name), videoOrder())
    }

    @Test
    fun mediatekHardwareRanksAboveUnknownHardware() {
        val mtk = TestCodecInfo.video("omx.mtk.video.decoder.avc", hardware = true)
        videoDecoders = listOf(vendor, mtk)

        assertEquals(listOf(mtk.name, vendor.name), videoOrder())
    }

    @Test
    fun codec2HardwareRanksAboveUnknownAndCodec2AndroidIsSoftware() {
        val c2Qti = TestCodecInfo.video("c2.qti.avc.decoder", hardware = true)
        val c2Android = TestCodecInfo.video("c2.android.avc.decoder", hardware = false)
        val c2AndroidMpeg2 = TestCodecInfo.video("c2.android.mpeg2.decoder", hardware = true)
        videoDecoders = listOf(vendor, c2Android, c2AndroidMpeg2, c2Qti)

        assertEquals(listOf(c2Qti.name, vendor.name, c2Android.name, c2AndroidMpeg2.name), videoOrder())
        assertTrue(VendorCodecSelector.isSoftwareName("c2.android.mpeg2.decoder"))
        assertTrue(VendorCodecSelector.isSoftwareName("c2.android.vp9.decoder"))
        selector.setMode(DecoderMode.HARDWARE)
        assertEquals(listOf(c2Qti.name, vendor.name), videoOrder())
        selector.setMode(DecoderMode.SOFTWARE)
        assertEquals(listOf(c2Android.name, c2AndroidMpeg2.name), videoOrder())
    }

    @Test
    fun crossMimeDemoteDoesNotInterfere() {
        val hevcOnly = TestCodecInfo.video("omx.hevc.only.decoder", hardware = true)
        val multi = TestCodecInfo.video("omx.multi.decoder", hardware = true)
        selector = VendorCodecSelector { mimeType, _, _ ->
            when (mimeType) {
                MimeTypes.VIDEO_H264 -> listOf(multi) // H.264 只有这一个
                MimeTypes.VIDEO_H265 -> listOf(multi, hevcOnly)
                else -> emptyList()
            }
        }
        // 先查过 HEVC，再切到 H.264
        selector.getDecoderInfos(MimeTypes.VIDEO_H265, secure = false, tunneling = false)
        selector.getDecoderInfos(MimeTypes.VIDEO_H264, secure = false, tunneling = false)
        // H.264 没有其他候选，按 H.264 降级必须返回 false，不能被历史 HEVC 查询干扰
        assertFalse(selector.demote(multi.name, MimeTypes.VIDEO_H264))
    }

    @Test
    fun crossModeDemoteDoesNotInterfere() {
        videoDecoders = listOf(qcom, soft)
        // 先在 AUTO 模式下查过（缓存里同时有 AUTO 的 [qcom, soft]），再切到严格 HARDWARE 模式
        assertEquals(listOf(qcom.name, soft.name), videoOrder())
        selector.setMode(DecoderMode.HARDWARE)
        assertEquals(listOf(qcom.name), videoOrder())

        // HARDWARE 模式下只有 qcom 一个硬解：降级必须返回 false，不能被历史 AUTO 查询干扰
        assertFalse(selector.demote(qcom.name, MimeTypes.VIDEO_H264))
        assertEquals(listOf(qcom.name), videoOrder())
    }

    @Test
    fun propertyPermutationPartitionAndGuaranteedTermination() {
        // 性质：对任意随机解码器集合与降级序列：
        // 1. 输出永远是输入的严格排列（不丢不重）；
        // 2. 任意已知坏解码器永远排在末尾；
        // 3. 有限个解码器上，demote() 返回 true 的总次数严格 <= N（必然终止，绝不死循环）。
        val rng = java.util.Random(0xC0DEC99L)
        val pool = listOf(
            intel, nvidia, qcom, vendor, soft, broken,
            TestCodecInfo.video("omx.ffmpeg.video.decoder", hardware = true),
            TestCodecInfo.video("c2.rk.avc.decoder", hardware = true),
            TestCodecInfo.video("omx.nvidia.h264.decode.secure", hardware = true),
            TestCodecInfo.video("omx.unknown.avc.dec", hardware = true),
        )
        repeat(200) {
            VendorCodecSelector.resetForTest()
            val subset = pool.shuffled(rng).take(1 + rng.nextInt(pool.size))
            videoDecoders = subset
            val inputNames = subset.map { it.name }.toSet()

            var trueCount = 0
            repeat(subset.size * 3) {
                val order = videoOrder()
                // 排列守恒
                assertEquals(subset.size, order.size)
                assertEquals(inputNames, order.toSet())
                // knownBad 永远在末尾
                val badIdx = order.indexOfFirst { it == broken.name || it == "omx.nvidia.h264.decode.secure" }
                if (badIdx >= 0) {
                    val tail = order.subList(badIdx, order.size)
                    assertTrue(tail.all { it == broken.name || it == "omx.nvidia.h264.decode.secure" })
                }
                val victim = order[rng.nextInt(order.size)]
                if (selector.demote(victim, MimeTypes.VIDEO_H264)) trueCount++
            }
            assertTrue("demote returned true $trueCount times > ${subset.size}", trueCount <= subset.size)
        }
    }
}
