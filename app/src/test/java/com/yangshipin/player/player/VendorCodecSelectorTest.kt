package com.yangshipin.player.player

import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.mediacodec.MediaCodecInfo
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.mediacodec.TestCodecInfo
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
 * 老盒子上「硬解初始化成功、跑起来才报错」全靠这几条规则才能接着放，规则在模拟器上比在真机上好验证。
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

    /** 没出过事时这个设备的顺序：排名靠前的硬解 → 没收录的硬解 → 软解 → 已知有问题的硬解。排名相同的保持系统给的顺序 */
    private val freshOrder =
        listOf(intel, qcom, nvidia, vendor, soft, broken).map { it.name }

    @Test
    fun hardwareFirstByRankThenSoftwareThenKnownBad() {
        assertEquals(freshOrder, videoOrder())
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
        // 排第一的那个初始化就失败，ExoPlayer 自己跳到了第二个；第二个跑起来才出错，也该让位给软解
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

        // 软解初始化失败，ExoPlayer 自己又试回出过事的那个，又出错：清单跟上一轮一模一样，不再重来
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
        assertEquals(listOf(soft.name, qcom.name, nvidia.name), videoOrder())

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
}
