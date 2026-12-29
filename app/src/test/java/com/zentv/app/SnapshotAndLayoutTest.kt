package com.zentv.app

import com.qq.taf.jce.CctvJceTestCodec
import com.qq.taf.jce.JceInputStream
import com.tencent.videolite.android.datamodel.cctvjce.TVProgramInfo
import com.zentv.app.data.AspectMode
import com.zentv.app.data.SnapshotLoader
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 节目快照加载器、JCE 快照字段与右侧缩小视频布局的单元测试。 */
class SnapshotAndLayoutTest {

    @Test
    fun tvProgramInfoRoundTripsImageUrlInTag0() {
        val src = TVProgramInfo().apply {
            imageUrl = "http://livescreecshot.ysp.cctv.cn/ving/2024078400_p300_170"
            title = "CCTV5 世界杯决赛"
            startTimestamp = 1796558400L
            duration = 9000L
            programTitle = "世界杯决赛"
        }
        val decoded = TVProgramInfo()
        decoded.readFrom(JceInputStream(CctvJceTestCodec.encodeProgramInfo(src)))
        assertEquals(src.imageUrl, decoded.imageUrl)
        assertEquals(src.title, decoded.title)
        assertEquals(src.startTimestamp, decoded.startTimestamp)
        assertEquals(src.duration, decoded.duration)
        assertEquals(src.programTitle, decoded.programTitle)
    }

    @Test
    fun snapshotLoaderValidatesSchemesAndComputesPowerOfTwoSampleSize() {
        assertTrue(SnapshotLoader.isSafeImageUrl("http://livescreecshot.ysp.cctv.cn/ving/1_p300_170"))
        assertTrue(SnapshotLoader.isSafeImageUrl("https://jietufengmian.yangshipin.cn/a.webp"))
        assertFalse(SnapshotLoader.isSafeImageUrl(""))
        assertFalse(SnapshotLoader.isSafeImageUrl("file:///etc/passwd"))
        assertFalse(SnapshotLoader.isSafeImageUrl("javascript:alert(1)"))
        assertFalse(SnapshotLoader.isSafeImageUrl("https://example.com/" + "a".repeat(600)))

        assertEquals(1, SnapshotLoader.computeSampleSize(300, 170, 320, 180))
        assertEquals(2, SnapshotLoader.computeSampleSize(640, 360, 320, 180))
        assertEquals(4, SnapshotLoader.computeSampleSize(1280, 720, 320, 180))
        // 1920/8=240、1080/8=135，必须落到 320×180 以内；旧算法会停在 4，解出 480×270
        assertEquals(8, SnapshotLoader.computeSampleSize(1920, 1080, 320, 180))
        assertEquals(16, SnapshotLoader.computeSampleSize(3840, 2160, 320, 180))
        assertEquals(1, SnapshotLoader.computeSampleSize(0, 0, 320, 180))
    }

    @Test
    fun inFlightTrackerPreventsStaleGenerationFromClearingNewRequest() {
        val tracker = SnapshotLoader.InFlightTracker<String>()
        val url = "http://livescreecshot.ysp.cctv.cn/ving/1_p300_170"

        // 第一代发起下载并在途
        val gen1 = tracker.enqueue(url, "view-1")
        assertNotNull(gen1)
        assertNull(tracker.enqueue(url, "view-1b")) // 同代并发去重
        assertTrue(tracker.claim(url, gen1!!) { true })

        // trim() 发生后同一 URL 再次绑定（第二代）
        val genAfterReset = tracker.reset()
        assertEquals(gen1 + 1, genAfterReset)
        val gen2 = tracker.enqueue(url, "view-2")
        assertEquals(genAfterReset, gen2)

        // 第一代的旧下载晚点完成：不能删掉第二代的在途记录
        assertTrue(tracker.complete(url, gen1).isEmpty())

        // 第二代仍然能正常认领并收到等待者列表
        assertTrue(tracker.claim(url, gen2!!) { it == "view-2" })
        assertEquals(listOf("view-2"), tracker.complete(url, gen2))

        // 无存活等待者时 claim 应放弃并清理记录
        val gen3 = tracker.enqueue(url, "stale-view")!!
        assertFalse(tracker.claim(url, gen3) { false })
        assertNotNull(tracker.enqueue(url, "fresh-view"))
    }

    @Test
    fun snapshotLoaderFailureBackoffExpiresAndClears() {
        val url = "http://livescreecshot.ysp.cctv.cn/ving/missing_p300_170"
        SnapshotLoader.clearFailure(url)
        assertFalse(SnapshotLoader.isInFailureBackoff(url, 10_000L))

        SnapshotLoader.recordFailure(url, 10_000L)
        assertTrue(SnapshotLoader.isInFailureBackoff(url, 10_000L))
        assertTrue(SnapshotLoader.isInFailureBackoff(url, 10_000L + SnapshotLoader.FAILURE_BACKOFF_MS - 1L))
        assertFalse(SnapshotLoader.isInFailureBackoff(url, 10_000L + SnapshotLoader.FAILURE_BACKOFF_MS))

        SnapshotLoader.recordFailure(url, 50_000L)
        assertTrue(SnapshotLoader.isInFailureBackoff(url, 51_000L))
        SnapshotLoader.clearFailure(url)
        assertFalse(SnapshotLoader.isInFailureBackoff(url, 51_000L))
    }

    @Test
    fun shrunkVideoRectFitsWithinRightPaneAndPreservesAspectRatio() {
        // 1920x1080 电视：左侧 800px 侧边栏，右侧 1120px
        val rect = PlayerActivity.computeShrunkVideoRect(
            totalWidth = 1920,
            totalHeight = 1080,
            leftInset = 800,
            leftPadding = 40,
            topReserved = 112,
            bottomReserved = 192,
            aspectRatio = 16f / 9f,
        )
        assertNotNull(rect)
        rect!!
        assertTrue(rect.left >= 840)
        assertTrue(rect.left + rect.width <= 1880)
        assertTrue(rect.top >= 112)
        assertTrue(rect.top + rect.height <= 1080 - 192)
        val actualRatio = rect.width.toFloat() / rect.height.toFloat()
        assertEquals(16f / 9f, actualRatio, 0.02f)

        // 4:3 内容在宽屏里高度受限时居中不超出
        val rect43 = PlayerActivity.computeShrunkVideoRect(
            totalWidth = 1920,
            totalHeight = 1080,
            leftInset = 600,
            leftPadding = 40,
            topReserved = 120,
            bottomReserved = 200,
            aspectRatio = 4f / 3f,
        )
        assertNotNull(rect43)
        assertEquals(4f / 3f, rect43!!.width.toFloat() / rect43.height.toFloat(), 0.02f)

        // 异常窄屏幕返回 null 而不是负尺寸
        assertNull(
            PlayerActivity.computeShrunkVideoRect(
                totalWidth = 400,
                totalHeight = 800,
                leftInset = 400,
                leftPadding = 20,
                topReserved = 50,
                bottomReserved = 80,
                aspectRatio = 16f / 9f,
            ),
        )
    }

    @Test
    fun shrunkVideoRectMirrorsInnerAndOuterPaddingAcrossLeftAndRightPanels() {
        val totalW = 1920
        val totalH = 1080
        val panelW = 680
        val innerPad = 36
        val outerPad = 44
        val leftPanelRect = PlayerActivity.computeShrunkVideoRect(
            totalWidth = totalW,
            totalHeight = totalH,
            leftInset = panelW,
            leftPadding = innerPad,
            rightPadding = outerPad,
            topReserved = 104,
            bottomReserved = 188,
            aspectRatio = 16f / 9f,
        )!!
        val rightPanelRect = PlayerActivity.computeShrunkVideoRect(
            totalWidth = totalW,
            totalHeight = totalH,
            leftInset = 0,
            leftPadding = outerPad,
            rightPadding = panelW + innerPad,
            topReserved = 104,
            bottomReserved = 188,
            aspectRatio = 16f / 9f,
        )!!
        assertEquals(leftPanelRect.width, rightPanelRect.width)
        assertEquals(leftPanelRect.height, rightPanelRect.height)
        assertEquals(leftPanelRect.top, rightPanelRect.top)
        // 右侧面板展开时视频靠左、左留 outerPad、右贴面板留 innerPad，与左侧面板镜像对称
        assertEquals(totalW - (leftPanelRect.left + leftPanelRect.width), rightPanelRect.left)
        assertEquals(outerPad, rightPanelRect.left)
        assertEquals(totalW - panelW - innerPad, rightPanelRect.left + rightPanelRect.width)

        // TV 5% Overscan 安全区联动：37% 面板宽 + 32dp 外距 + 60/102dp 上下留白，左右依然对称且不贴字
        val tvPanelW = (totalW * 0.37f).toInt() // 710
        val tvInner = 36 // 18dp @ 2x
        val tvOuter = 64 // 32dp @ 2x
        val tvTop = 120 // 60dp @ 2x
        val tvBottom = 204 // 102dp @ 2x
        val tvLeft = PlayerActivity.computeShrunkVideoRect(
            totalWidth = totalW,
            totalHeight = totalH,
            leftInset = tvPanelW,
            leftPadding = tvInner,
            rightPadding = tvOuter,
            topReserved = tvTop,
            bottomReserved = tvBottom,
            aspectRatio = 16f / 9f,
        )!!
        val tvRight = PlayerActivity.computeShrunkVideoRect(
            totalWidth = totalW,
            totalHeight = totalH,
            leftInset = 0,
            leftPadding = tvOuter,
            rightPadding = tvPanelW + tvInner,
            topReserved = tvTop,
            bottomReserved = tvBottom,
            aspectRatio = 16f / 9f,
        )!!
        assertEquals(tvLeft.width, tvRight.width)
        assertEquals(tvLeft.height, tvRight.height)
        assertTrue(tvLeft.top >= tvTop)
        assertTrue(tvLeft.top + tvLeft.height <= totalH - tvBottom)
        assertEquals(tvOuter, tvRight.left)
        assertEquals(totalW - tvPanelW - tvInner, tvRight.left + tvRight.width)
    }

    @Test
    fun fullScreenVideoRectLetterboxesTallAndWideScreens() {
        // 16:9 电视：正好铺满，没有黑边
        val tv = PlayerActivity.computeVideoRect(1920, 1080, 16f / 9f, AspectMode.FIT)
        assertEquals(PlayerActivity.VideoRect(0, 0, 1920, 1080), tv)

        // 4:3 电视放 16:9：上下留黑边，左右铺满
        val tv43 = PlayerActivity.computeVideoRect(1440, 1080, 16f / 9f, AspectMode.FIT)
        assertEquals(1440, tv43.width)
        assertEquals(810, tv43.height)
        assertEquals(0, tv43.left)
        assertEquals(135, tv43.top)
        assertEquals(16f / 9f, tv43.width.toFloat() / tv43.height.toFloat(), 0.02f)

        // 20:9 长屏手机放 16:9：左右留黑边，上下铺满
        val phone = PlayerActivity.computeVideoRect(2400, 1080, 16f / 9f, AspectMode.FIT)
        assertEquals(1080, phone.height)
        assertEquals(1920, phone.width)
        assertEquals(0, phone.top)
        assertEquals(240, phone.left)
        assertEquals(16f / 9f, phone.width.toFloat() / phone.height.toFloat(), 0.02f)
    }

    @Test
    fun stretchAndCropAlwaysUseTheWholeScreen() {
        assertEquals(
            PlayerActivity.VideoRect(0, 0, 1440, 1080),
            PlayerActivity.computeVideoRect(1440, 1080, 16f / 9f, AspectMode.STRETCH),
        )
        assertEquals(
            PlayerActivity.VideoRect(0, 0, 2400, 1080),
            PlayerActivity.computeVideoRect(2400, 1080, 16f / 9f, AspectMode.CROP),
        )
        // 拉伸/裁剪不需要知道视频比例，异常比例也不会算出负数
        assertEquals(
            PlayerActivity.VideoRect(0, 0, 1920, 1080),
            PlayerActivity.computeVideoRect(1920, 1080, 0f, AspectMode.CROP),
        )
    }

    @Test
    fun previewMorphKeepsBothEndpointsAndTheAspectRatioInBetween() {
        // 16:9 长屏手机上，全屏矩形和右侧预览矩形宽高比相同
        val full = PlayerActivity.computeVideoRect(2400, 1080, 16f / 9f, AspectMode.FIT)
        val preview = PlayerActivity.computeShrunkVideoRect(
            totalWidth = 2400,
            totalHeight = 1080,
            leftInset = 900,
            leftPadding = 40,
            rightPadding = 50,
            topReserved = 110,
            bottomReserved = 190,
            aspectRatio = 16f / 9f,
        )!!
        assertEquals(full, PlayerActivity.lerpVideoRect(full, preview, 0f))
        assertEquals(preview, PlayerActivity.lerpVideoRect(full, preview, 1f))
        // 两端宽高比一致，线性插值中途也保持同一比例，过渡时画面不会变形
        assertEquals(
            16f / 9f,
            PlayerActivity.lerpVideoRect(full, preview, 0.5f).let {
                it.width.toFloat() / it.height.toFloat()
            },
            0.01f,
        )
    }

    @Test
    fun previewMorphKeepsGoingWhenTheTargetChangesMidAnimation() {
        val full = PlayerActivity.VideoRect(0, 0, 1920, 1080)
        val preview = PlayerActivity.VideoRect(300, 100, 900, 500)
        // 正常请求过渡
        assertTrue(PlayerActivity.shouldMorphPreview(animate = true, inFlight = false, from = full, to = preview))
        // 不在过渡中、调用方也不要求：直接对齐
        assertFalse(PlayerActivity.shouldMorphPreview(animate = false, inFlight = false, from = full, to = preview))
        // 过渡途中目标变了（转向、首帧才发现比例）：即使调用方说直接对齐，也从当前位置接着走
        assertTrue(PlayerActivity.shouldMorphPreview(animate = false, inFlight = true, from = full, to = preview))
        // 已经在这个位置：不用再动
        assertFalse(PlayerActivity.shouldMorphPreview(animate = true, inFlight = true, from = preview, to = preview))
        // 还没布局过：没有起点可插值
        assertFalse(PlayerActivity.shouldMorphPreview(animate = true, inFlight = false, from = null, to = preview))
    }

    @Test
    fun fitFallsBackTo16By9ForAnInvalidAspectAndNeverGoesNegative() {
        // 还没出帧时 videoAspectRatio 是 16:9；异常值也按 16:9 兜底
        val rect = PlayerActivity.computeVideoRect(1920, 1080, Float.NaN, AspectMode.FIT)
        assertEquals(PlayerActivity.VideoRect(0, 0, 1920, 1080), rect)

        val tiny = PlayerActivity.computeVideoRect(1, 1, 16f / 9f, AspectMode.FIT)
        assertTrue(tiny.width >= 1 && tiny.height >= 1)
        assertTrue(tiny.width <= 1 && tiny.height <= 1)

        // 还没布局完：返回空矩形，调用方不能拿它去设 LayoutParams
        assertEquals(
            PlayerActivity.VideoRect(0, 0, 0, 0),
            PlayerActivity.computeVideoRect(0, 1080, 16f / 9f, AspectMode.FIT),
        )
    }

    @Test
    fun copyrightRestrictedClassifierDistinguishesServerRefusalFromNetworkErrors() {
        assertTrue(PlayerActivity.isCopyrightRestricted("iretcode=-1 liveinfo 无播放地址"))
        assertTrue(PlayerActivity.isCopyrightRestricted("iretcode=1001 应版权方要求暂停直播"))
        assertTrue(PlayerActivity.isCopyrightRestricted("因版权受限无法观看"))
        assertTrue(PlayerActivity.isCopyrightRestricted("频道停播中"))

        assertFalse(PlayerActivity.isCopyrightRestricted(""))
        assertFalse(PlayerActivity.isCopyrightRestricted("ERROR_CODE_IO_NETWORK_CONNECTION_FAILED"))
        assertFalse(PlayerActivity.isCopyrightRestricted("ERROR_CODE_IO_BAD_HTTP_STATUS"))
        assertFalse(PlayerActivity.isCopyrightRestricted("SocketTimeoutException"))
    }

    @Test
    fun compactPanelCheckAccountsForOuterCutoutInset() {
        val threshold = 310
        assertFalse(EdgeDrawerPanel.isCompactWidth(panelWidthPx = 324, outerCutoutPx = 0, thresholdPx = threshold))
        // 打孔屏扣掉 42dp 挖孔后可用宽跌破阈值，需切到紧凑密度
        assertTrue(EdgeDrawerPanel.isCompactWidth(panelWidthPx = 324, outerCutoutPx = 42, thresholdPx = threshold))
        // 平板/大屏扣完挖孔仍宽于阈值，维持常规密度
        assertFalse(EdgeDrawerPanel.isCompactWidth(panelWidthPx = 390, outerCutoutPx = 42, thresholdPx = threshold))
    }

    @Test
    fun resolveCatchupTimeSecIgnoresStalePlayerPositionDuringSwitch() {
        assertNull(PlayerActivity.resolveCatchupTimeSec(null, null, 3600L))
        // 直播（playerStartSec=null，已播 1 小时）切回看在途：不能把直播播放时长加到新回看起点上
        assertEquals(10_000L, PlayerActivity.resolveCatchupTimeSec(10_000L, null, 3600L))
        // 旧回看切新回看在途：不能叠加旧回看已播时长
        assertEquals(20_000L, PlayerActivity.resolveCatchupTimeSec(20_000L, 10_000L, 1200L))
        // 播放器已挂上当前回看流：正常累加播放位置，负值保护为 0
        assertEquals(20_045L, PlayerActivity.resolveCatchupTimeSec(20_000L, 20_000L, 45L))
        assertEquals(20_000L, PlayerActivity.resolveCatchupTimeSec(20_000L, 20_000L, -5L))
    }
}
