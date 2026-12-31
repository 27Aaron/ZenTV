package com.zentv.app

import android.view.View
import com.zentv.app.data.CatchupProgram
import com.zentv.app.data.Program
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Calendar
import java.util.Random
import java.util.TimeZone

/** 播放页信息浮层的纯逻辑测试：进度计算边界与时间段格式化。 */
class ProgramOverlayTest {

    @Test
    fun computeProgressClampsBoundsAndHandlesInvalidDurations() {
        // 正常播出中：恰好一半
        assertEquals(0.5f, ProgramOverlay.computeProgress(1000L, 600L, 1300L), 1e-6f)
        // 未开始 / 恰好开始
        assertEquals(0f, ProgramOverlay.computeProgress(1000L, 600L, 900L), 1e-6f)
        assertEquals(0f, ProgramOverlay.computeProgress(1000L, 600L, 1000L), 1e-6f)
        // 恰好结束 / 超时宽限期（如比赛延时）稳定停在满格
        assertEquals(1f, ProgramOverlay.computeProgress(1000L, 600L, 1600L), 1e-6f)
        assertEquals(1f, ProgramOverlay.computeProgress(1000L, 600L, 2000L), 1e-6f)
        // 无效时长
        assertEquals(0f, ProgramOverlay.computeProgress(1000L, 0L, 1500L), 1e-6f)
        assertEquals(0f, ProgramOverlay.computeProgress(1000L, -300L, 1500L), 1e-6f)
        // 溢出保护（极端大时间戳差）
        assertEquals(1f, ProgramOverlay.computeProgress(Long.MIN_VALUE, 600L, Long.MAX_VALUE), 1e-6f)
    }

    @Test
    fun computeProgressIsMonotonicAndAlwaysInUnitInterval() {
        val rng = Random(0x9A060E55L)
        repeat(300) {
            val start = rng.nextInt(2_000_000_000).toLong()
            val duration = 1L + rng.nextInt(86_400).toLong()
            var prev = -1f
            for (step in -2..12) {
                val now = start + duration * step / 10L
                val p = ProgramOverlay.computeProgress(start, duration, now)
                assertTrue("progress out of range: $p", p in 0f..1f)
                assertTrue("progress must be monotonic: $prev -> $p", p >= prev)
                prev = p
            }
        }
    }

    @Test
    fun formatTimeRangeCoversNormalMidnightAndNegativeTimezones() {
        val utcPlus8 = 8 * 3600 * 1000
        // 1970-01-01 08:00 + 90 分钟 = 08:00 - 09:30
        assertEquals("08:00 - 09:30", ProgramOverlay.formatTimeRange(0L, 90 * 60L, utcPlus8))
        // 跨午夜：23:30 + 60 分钟 = 23:30 - 00:30
        assertEquals(
            "23:30 - 00:30",
            ProgramOverlay.formatTimeRange(15 * 3600L + 30 * 60L, 3600L, utcPlus8),
        )
        // 负时区
        val utcMinus5 = -5 * 3600 * 1000
        assertEquals("19:00 - 20:00", ProgramOverlay.formatTimeRange(0L, 3600L, utcMinus5))
        // 负数时长防御：起止相同不崩
        assertEquals("08:00 - 08:00", ProgramOverlay.formatTimeRange(0L, -60L, utcPlus8))
        // 溢出防御
        val rangeRegex = Regex("(?:[01][0-9]|2[0-3]):[0-5][0-9] - (?:[01][0-9]|2[0-3]):[0-5][0-9]")
        assertTrue(rangeRegex.matches(ProgramOverlay.formatTimeRange(Long.MAX_VALUE - 10L, 3600L, utcPlus8)))
    }

    @Test
    fun resolveCatchupProgramsKeepsNextAndAdvancesAcrossBoundary() {
        val programs = listOf(
            CatchupProgram("朝闻天下", 1000L, 600L, playable = true),
            CatchupProgram("新闻 30 分", 1600L, 600L, playable = true),
            CatchupProgram("今日说法", 2200L, 600L, playable = true),
        )
        // 播放停在第一档内：返回第一档 + 第二档作为下一档
        val (cur1, next1) = ProgramOverlay.resolveCatchupPrograms(
            programs = programs,
            fallbackTitle = "朝闻天下",
            fallbackStartAt = 1000L,
            fallbackDurationSec = 600L,
            playbackSec = 1200L,
            liveNowSec = 2500L,
            liveNextFallback = null,
        )
        assertEquals("朝闻天下", cur1?.title)
        assertEquals("新闻 30 分", next1?.title)

        // 播过第一档进入第二档：自动切到第二档 + 第三档
        val (cur2, next2) = ProgramOverlay.resolveCatchupPrograms(
            programs = programs,
            fallbackTitle = "朝闻天下",
            fallbackStartAt = 1000L,
            fallbackDurationSec = 600L,
            playbackSec = 1700L,
            liveNowSec = 2500L,
            liveNextFallback = null,
        )
        assertEquals("新闻 30 分", cur2?.title)
        assertEquals("今日说法", next2?.title)

        // 节目单尚未返回且正在回看当前直播档：回退到会话信息并借用直播下一档
        val liveNext = Program("晚间新闻", 2800L, 600L)
        val (cur3, next3) = ProgramOverlay.resolveCatchupPrograms(
            programs = emptyList(),
            fallbackTitle = "今日说法",
            fallbackStartAt = 2200L,
            fallbackDurationSec = 600L,
            playbackSec = 2300L,
            liveNowSec = 2500L,
            liveNextFallback = liveNext,
        )
        assertEquals("今日说法", cur3?.title)
        assertEquals("晚间新闻", next3?.title)

        // 无节目单且会话时长未知时返回空对
        val (cur4, next4) = ProgramOverlay.resolveCatchupPrograms(
            programs = emptyList(),
            fallbackTitle = "回看",
            fallbackStartAt = 1000L,
            fallbackDurationSec = 0L,
            playbackSec = 1050L,
            liveNowSec = 2500L,
            liveNextFallback = liveNext,
        )
        assertNull(cur4)
        assertNull(next4)
    }

    @Test
    fun catchupPanelDayGroupingDoesNotDoubleApplyTimezoneOffset() {
        val shanghai = TimeZone.getTimeZone("Asia/Shanghai")
        // 2026-12-08 08:00+08:00 (UTC 00:00) 与 2026-12-08 19:00+08:00 (UTC 11:00) 必须是同一天
        val morning = 1_796_688_000L
        val evening = morning + 11 * 3600L
        val yesterdayEvening = evening - 24 * 3600L
        val twoDaysAgo = evening - 48 * 3600L

        val cal = Calendar.getInstance(shanghai).apply { timeInMillis = morning * 1000L }
        val morningKey = CatchupPanel.calendarDayKey(cal)
        cal.timeInMillis = evening * 1000L
        val todayKey = CatchupPanel.calendarDayKey(cal)
        assertEquals(morningKey, todayKey)

        cal.add(Calendar.DAY_OF_YEAR, -1)
        val yesterdayKey = CatchupPanel.calendarDayKey(cal)
        fun labelFor(epochSec: Long): String {
            cal.timeInMillis = epochSec * 1000L
            return CatchupPanel.formatDayLabel(cal, CatchupPanel.calendarDayKey(cal), todayKey, yesterdayKey)
        }
        assertEquals("今天 · 12月8日", labelFor(evening))
        assertEquals("昨天 · 12月7日", labelFor(yesterdayEvening))
        assertEquals("12月6日 周日", labelFor(twoDaysAgo))
    }

    @Test
    fun seekLiveEdgeDetectionAndClockWithSeconds() {
        val now = 1_796_700_000L
        assertTrue(ProgramOverlay.isNearLiveEdge(now, now))
        assertTrue(ProgramOverlay.isNearLiveEdge(now - 59L, now))
        // 恰好落后 60 秒即为服务端允许的最近回看点，不再被吸附回直播
        assertFalse(ProgramOverlay.isNearLiveEdge(now - 60L, now))
        assertFalse(ProgramOverlay.isNearLiveEdge(now - 600L, now))

        val utcPlus8 = 8 * 3600 * 1000
        assertEquals("08:00:05", ProgramOverlay.formatClockWithSeconds(5L, utcPlus8))
        assertEquals("23:59:59", ProgramOverlay.formatClockWithSeconds(16 * 3600L - 1L, utcPlus8))

        assertEquals("10 秒", ProgramOverlay.formatRelativeDuration(10L))
        assertEquals("1 分钟", ProgramOverlay.formatRelativeDuration(60L))
        assertEquals("1 分 10 秒", ProgramOverlay.formatRelativeDuration(70L))
        assertEquals("1 小时", ProgramOverlay.formatRelativeDuration(3600L))
        assertEquals("1 小时 5 分钟", ProgramOverlay.formatRelativeDuration(3900L))
        assertEquals("1 小时 5 分 20 秒", ProgramOverlay.formatRelativeDuration(3920L))
    }

    @Test
    fun liveProgramSeekabilityRequiresPlayableChannelProgramAndMinLag() {
        val current = Program("新闻联播", 1000L, 1800L)
        val playable = listOf(CatchupProgram("新闻联播", 1000L, 1800L, playable = true))
        val unplayable = listOf(CatchupProgram("新闻联播", 1000L, 1800L, playable = false))

        // 频道可回看 + 节目可回看 + 已开播超过 60 秒 -> 可回看（显示圆球）
        assertTrue(ProgramOverlay.isLiveProgramSeekable(current, true, playable, nowSec = 1061L))
        // 开播不足或正好 60 秒 -> 无有效回看区间，不显示圆球
        assertFalse(ProgramOverlay.isLiveProgramSeekable(current, true, playable, nowSec = 1060L))
        // 节目不可回看 -> 不显示圆球
        assertFalse(ProgramOverlay.isLiveProgramSeekable(current, true, unplayable, nowSec = 1500L))
        // 频道不支持回看 -> 不显示圆球
        assertFalse(ProgramOverlay.isLiveProgramSeekable(current, false, playable, nowSec = 1500L))
        // 回看节目单尚未返回 -> 先不显示圆球
        assertFalse(ProgramOverlay.isLiveProgramSeekable(current, true, emptyList(), nowSec = 1500L))
    }

    @Test
    fun resolveSeekTargetForFractionHandlesPastShowsAndClockSkew() {
        // 复现线上崩溃场景：从今天节目切到昨天回看节目后立刻点进度条，绝不出现空区间 IllegalArgumentException
        val now = 1_797_575_578L
        val yesterdayShow = Program("昨日节目", startAt = 1_797_442_790L, durationSec = 3600L)
        assertEquals(
            1_797_444_590L,
            ProgramOverlay.resolveSeekTargetForFraction(yesterdayShow, 0.5f, now),
        )
        assertEquals(
            1_797_446_390L,
            ProgramOverlay.resolveSeekTargetForFraction(yesterdayShow, 1.2f, now),
        )
        assertEquals(
            1_797_442_790L,
            ProgramOverlay.resolveSeekTargetForFraction(yesterdayShow, -0.2f, now),
        )

        // 正在播出的节目：拖入距直播不足 60 秒吸附到直播当前时刻，其余落在节目范围内
        val liveShow = Program("今日直播", startAt = now - 1000L, durationSec = 3600L)
        assertEquals(now, ProgramOverlay.resolveSeekTargetForFraction(liveShow, 0.9f, now))
        assertEquals(now - 1000L + 360L, ProgramOverlay.resolveSeekTargetForFraction(liveShow, 0.1f, now))

        // 时钟轻微回拨导致 now < startAt 时安全夹在 startAt，不崩
        val futureEdge = Program("刚开播", startAt = now + 5L, durationSec = 1800L)
        assertEquals(now + 5L, ProgramOverlay.resolveSeekTargetForFraction(futureEdge, 0.5f, now))
    }

    @Test
    fun titleMaxWidthPreservesBadgesInNarrowDockedHeader() {
        // 窄停靠态：剩余空间 76px 低于旧 80px 下限但高于 40px 可读底线，应让位给右侧画质/回看标签
        assertEquals(76, ProgramOverlay.computeTitleMaxWidth(availPx = 232, reservedPx = 156, minTitlePx = 40))
        // 极端窄屏：守住最小可读宽度，且不超过总可用宽
        assertEquals(40, ProgramOverlay.computeTitleMaxWidth(availPx = 180, reservedPx = 156, minTitlePx = 40))
        assertEquals(30, ProgramOverlay.computeTitleMaxWidth(availPx = 30, reservedPx = 20, minTitlePx = 40))
        assertEquals(0, ProgramOverlay.computeTitleMaxWidth(availPx = 0, reservedPx = 20, minTitlePx = 40))
    }

    @Test
    fun dockedHorizontalPadsAlignToHeightClampedVideoOnWidePhonesAnd4By3Tv() {
        // 20:9 手机横屏（2400×1080 @3x）：左侧栏 916px，舞台对称基边距 48/48px，高度受限时浮层与视频左右严丝合缝
        val phoneW = 2400
        val phoneH = 1080
        val phonePanel = 916
        val phonePad = 48
        val phoneRect = PlayerActivity.computeShrunkVideoRect(
            totalWidth = phoneW,
            totalHeight = phoneH,
            leftInset = phonePanel,
            leftPadding = phonePad,
            rightPadding = phonePad,
            topReserved = 144,
            bottomReserved = 228,
            aspectRatio = 16f / 9f,
        )!!
        val (phonePadL, phonePadR) = ProgramOverlay.computeDockedHorizontalPads(
            totalWidthPx = phoneW,
            panelWidthPx = phonePanel,
            onRight = false,
            videoLeftPx = phoneRect.left,
            videoWidthPx = phoneRect.width,
            defaultLeftPadPx = phonePad,
            defaultRightPadPx = phonePad,
            minContentWidthPx = 720,
        )
        assertEquals(phoneRect.left, phonePanel + phonePadL)
        assertEquals(phoneRect.left + phoneRect.width, phoneW - phonePadR)
        assertTrue("wide phone stage should stay horizontally symmetric", kotlin.math.abs(phonePadL - phonePadR) <= 1)

        // 右侧节目单展开（DockEdge.RIGHT）镜像对称
        val rightRect = PlayerActivity.computeShrunkVideoRect(
            totalWidth = phoneW,
            totalHeight = phoneH,
            leftInset = 0,
            leftPadding = phonePad,
            rightPadding = phonePanel + phonePad,
            topReserved = 144,
            bottomReserved = 228,
            aspectRatio = 16f / 9f,
        )!!
        val (rightPadL, rightPadR) = ProgramOverlay.computeDockedHorizontalPads(
            totalWidthPx = phoneW,
            panelWidthPx = phonePanel,
            onRight = true,
            videoLeftPx = rightRect.left,
            videoWidthPx = rightRect.width,
            defaultLeftPadPx = phonePad,
            defaultRightPadPx = phonePad,
            minContentWidthPx = 720,
        )
        assertEquals(rightRect.left, rightPadL)
        assertEquals(rightRect.left + rightRect.width, (phoneW - phonePanel) - rightPadR)
        assertEquals(phonePadR, rightPadL)
        assertEquals(phonePadL, rightPadR)

        // 16:9 电视播 4:3 标清流：高度受限时同样对齐视频左右边缘
        val tvW = 1920
        val tvH = 1080
        val tvPanel = 733
        val tvPad = 40
        val tv43Rect = PlayerActivity.computeShrunkVideoRect(
            totalWidth = tvW,
            totalHeight = tvH,
            leftInset = tvPanel,
            leftPadding = tvPad,
            rightPadding = tvPad,
            topReserved = 120,
            bottomReserved = 176,
            aspectRatio = 4f / 3f,
        )!!
        val (tvPadL, tvPadR) = ProgramOverlay.computeDockedHorizontalPads(
            totalWidthPx = tvW,
            panelWidthPx = tvPanel,
            onRight = false,
            videoLeftPx = tv43Rect.left,
            videoWidthPx = tv43Rect.width,
            defaultLeftPadPx = tvPad,
            defaultRightPadPx = tvPad,
            minContentWidthPx = 480,
        )
        assertEquals(tv43Rect.left, tvPanel + tvPadL)
        assertEquals(tv43Rect.left + tv43Rect.width, tvW - tvPadR)

        // 极端竖屏/窄画面导致视频宽小于最小浮层可读宽时，按比例回退守住 minContentWidthPx
        val (clampedL, clampedR) = ProgramOverlay.computeDockedHorizontalPads(
            totalWidthPx = 1000,
            panelWidthPx = 382,
            onRight = false,
            videoLeftPx = 582,
            videoWidthPx = 218,
            defaultLeftPadPx = 32,
            defaultRightPadPx = 32,
            minContentWidthPx = 480,
        )
        assertEquals(480, (1000 - 382) - clampedL - clampedR)
    }

    @Test
    fun speedVerticalLayoutCentersOnClockInkAndPreservesRowGap() {
        // 典型手机度量：时钟墨迹 [10f, 45f]（capH = 35px），单行网速 topOffset = 14px、bottomOffset = 1px（rowCapH = 15px），minGap = 4.5px
        val (txBase, rxBase) = ProgramOverlay.computeSpeedVerticalLayout(
            clockInkTop = 10f,
            clockInkBottom = 45f,
            rowTopOffset = 14f,
            rowBottomOffset = 1f,
            minGapPx = 4.5f,
        )
        assertEquals(10f, txBase - 14f, 1e-4f)
        assertEquals(45f, rxBase + 1f, 1e-4f)
        assertTrue((rxBase - 14f) - (txBase + 1f) >= 4.5f)

        // 克制 15sp 时钟（capH ≈ 32px）配舒适 7.6sp 双行网速 + 1.8dp 行距时，按时钟中轴对称扩张守住行距
        val (txExpanded, rxExpanded) = ProgramOverlay.computeSpeedVerticalLayout(
            clockInkTop = 10f,
            clockInkBottom = 42f,
            rowTopOffset = 16f,
            rowBottomOffset = 0f,
            minGapPx = 5.4f,
        )
        assertEquals(5.4f, (rxExpanded - 16f) - txExpanded, 1e-4f)
        val midClock = (10f + 42f) * 0.5f
        val midRows = ((txExpanded - 16f) + rxExpanded) * 0.5f
        assertEquals(midClock, midRows, 1e-4f)
    }

    @Test
    fun speedHorizontalColumnsAndPersistenceMathHold() {
        // 固定右侧三角列 + 双行文字右对齐贴紧三角左缘 9.6px（3.2dp @3x），1 位数与 3 位数都零空洞且三角纵向齐平
        val viewW = 160f
        val endPad = 3f
        val triW = 13f
        val arrowGap = 9.6f
        val cols = ProgramOverlay.computeSpeedHorizontalColumns(
            viewWidthPx = viewW,
            endPadPx = endPad,
            triWidthPx = triW,
            arrowGapPx = arrowGap,
        )
        // 三角右缘距视图右缘恰好 == endPad
        assertEquals(endPad, viewW - (cols.triCenterX + triW * 0.5f), 1e-4f)
        // 文字右缘距三角左缘恰好 == arrowGap
        assertEquals(arrowGap, (cols.triCenterX - triW * 0.5f) - cols.textRightX, 1e-4f)
        assertEquals(150.5f, cols.triCenterX, 1e-4f)
        assertEquals(134.4f, cols.textRightX, 1e-4f)

        // 仅网速常显且时钟浮层档：浮层淡出到 0 时，网速右移距离 = 时钟宽 + 分隔线宽与两侧边距 + 速度 pad - 时钟 pad
        val margins = ProgramOverlay.computeHeaderDividerMargins(
            totalGapPx = 36,
            dividerWidthPx = ProgramOverlay.HEADER_DIVIDER_WIDTH_PX,
            speedOutlinePadPx = 3,
            clockOutlinePadPx = 4,
        )
        val slidePx = ProgramOverlay.computeSpeedSlideRightPx(
            clockWidthPx = 140,
            dividerWidthPx = ProgramOverlay.HEADER_DIVIDER_WIDTH_PX,
            dividerMarginStartPx = margins.startPx,
            dividerMarginEndPx = margins.endPx,
            speedOutlinePadPx = 3,
            clockOutlinePadPx = 4,
            infoAlpha = 0f,
        )
        // 总视觉间距 36px = (3 + startPx) + 1 + (endPx + 4)，右移 168px 后三角右缘与时钟墨迹右缘严格齐平
        assertEquals(168f, slidePx, 1e-4f)
        assertEquals(
            0f,
            ProgramOverlay.computeSpeedSlideRightPx(
                clockWidthPx = 140,
                dividerWidthPx = ProgramOverlay.HEADER_DIVIDER_WIDTH_PX,
                dividerMarginStartPx = margins.startPx,
                dividerMarginEndPx = margins.endPx,
                speedOutlinePadPx = 3,
                clockOutlinePadPx = 4,
                infoAlpha = 1f,
            ),
            1e-4f,
        )

        // 单项常显不透明度：全屏收起态保持 PERSISTENT_IDLE_ALPHA，停靠态保持 1f，非常显项跟随 infoAlpha
        assertEquals(
            ProgramOverlay.PERSISTENT_IDLE_ALPHA,
            ProgramOverlay.computeRightHeaderAlpha(persistent = true, docked = false, infoAlpha = 0f),
            1e-4f,
        )
        assertEquals(
            1f,
            ProgramOverlay.computeRightHeaderAlpha(persistent = true, docked = true, infoAlpha = 0f),
            1e-4f,
        )
        assertEquals(
            0.35f,
            ProgramOverlay.computeRightHeaderAlpha(persistent = false, docked = false, infoAlpha = 0.35f),
            1e-4f,
        )
    }

    @Test
    fun headerDividerVisibilityPersistenceGeometryAndColorsHold() {
        // 严格规则：仅网速与时钟同时开启可见时显示分隔线，其余任一关闭或两者均关一律 GONE
        assertEquals(
            View.VISIBLE,
            ProgramOverlay.computeHeaderDividerVisibility(speedVisible = true, clockVisible = true),
        )
        assertEquals(
            View.GONE,
            ProgramOverlay.computeHeaderDividerVisibility(speedVisible = false, clockVisible = true),
        )
        assertEquals(
            View.GONE,
            ProgramOverlay.computeHeaderDividerVisibility(speedVisible = true, clockVisible = false),
        )
        assertEquals(
            View.GONE,
            ProgramOverlay.computeHeaderDividerVisibility(speedVisible = false, clockVisible = false),
        )

        // 常显不透明度：仅两者均 ALWAYS 时在浮层隐藏后停留在 PERSISTENT_IDLE_ALPHA；仅一项 ALWAYS 时随浮层完全淡到 0
        assertEquals(
            ProgramOverlay.PERSISTENT_IDLE_ALPHA,
            ProgramOverlay.computeHeaderDividerAlpha(
                clockPersistent = true,
                speedPersistent = true,
                docked = false,
                infoAlpha = 0f,
            ),
            1e-4f,
        )
        assertEquals(
            1f,
            ProgramOverlay.computeHeaderDividerAlpha(
                clockPersistent = true,
                speedPersistent = true,
                docked = true,
                infoAlpha = 0f,
            ),
            1e-4f,
        )
        assertEquals(
            0f,
            ProgramOverlay.computeHeaderDividerAlpha(
                clockPersistent = true,
                speedPersistent = false,
                docked = false,
                infoAlpha = 0f,
            ),
            1e-4f,
        )
        assertEquals(
            0f,
            ProgramOverlay.computeHeaderDividerAlpha(
                clockPersistent = false,
                speedPersistent = true,
                docked = false,
                infoAlpha = 0f,
            ),
            1e-4f,
        )
        assertEquals(
            0.4f,
            ProgramOverlay.computeHeaderDividerAlpha(
                clockPersistent = false,
                speedPersistent = true,
                docked = false,
                infoAlpha = 0.4f,
            ),
            1e-4f,
        )

        // 纵向几何：60% 时钟数字字高，且光学居中在 clockInkTop..clockInkBottom 中轴
        val (top, bottom) = ProgramOverlay.computeHeaderDividerBounds(clockInkTop = 10f, clockInkBottom = 45f)
        assertEquals(21f, bottom - top, 1e-4f)
        assertEquals(27.5f, (top + bottom) * 0.5f, 1e-4f)

        // 水平对称间距：补偿速度右描边与时钟左描边，视觉左右距误差 <= 1px 且总视觉宽严格等于目标值
        for (totalGap in listOf(24, 32, 36, 37)) {
            val m = ProgramOverlay.computeHeaderDividerMargins(
                totalGapPx = totalGap,
                dividerWidthPx = ProgramOverlay.HEADER_DIVIDER_WIDTH_PX,
                speedOutlinePadPx = 3,
                clockOutlinePadPx = 4,
            )
            val visualLeft = 3 + m.startPx
            val visualRight = m.endPx + 4
            assertEquals(totalGap, visualLeft + ProgramOverlay.HEADER_DIVIDER_WIDTH_PX + visualRight)
            assertTrue("visual gap must be symmetric: $visualLeft vs $visualRight", kotlin.math.abs(visualLeft - visualRight) <= 1)
        }

        // 颜色插值：深色停靠取主字色 alpha 0x33，浅色停靠加强至 alpha 0x57 以保持暖石舞台清晰度，全屏态精确落到 0x47FFFFFF
        val darkDocked = ProgramOverlay.computeHeaderDividerColor(ThemePalette.DARK, dockFraction = 0f)
        assertEquals(0x33, (darkDocked ushr 24) and 0xFF)
        assertEquals(ThemePalette.DARK.textPrimary and 0x00FFFFFF, darkDocked and 0x00FFFFFF)
        val lightDocked = ProgramOverlay.computeHeaderDividerColor(ThemePalette.LIGHT, dockFraction = 0f)
        assertEquals(0x57, (lightDocked ushr 24) and 0xFF)
        assertEquals(ThemePalette.LIGHT.textPrimary and 0x00FFFFFF, lightDocked and 0x00FFFFFF)
        assertEquals(
            ProgramOverlay.FULLSCREEN_DIVIDER_COLOR,
            ProgramOverlay.computeHeaderDividerColor(ThemePalette.DARK, dockFraction = 1f),
        )
        assertEquals(
            ProgramOverlay.FULLSCREEN_DIVIDER_COLOR,
            ProgramOverlay.computeHeaderDividerColor(ThemePalette.LIGHT, dockFraction = 1f),
        )
    }
}
