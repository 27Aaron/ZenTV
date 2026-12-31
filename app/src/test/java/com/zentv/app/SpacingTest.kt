package com.zentv.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 4dp 全局间距 Token 网格合规性与格式塔嵌套层级/对称性不变量测试。 */
class SpacingTest {

    @Test
    fun allTokensAlignToFourDpGrid() {
        val allTokens = listOf(
            // 第一层：基础 4dp 原子刻度
            "S0" to Spacing.S0,
            "S4" to Spacing.S4,
            "S8" to Spacing.S8,
            "S12" to Spacing.S12,
            "S16" to Spacing.S16,
            "S20" to Spacing.S20,
            "S24" to Spacing.S24,
            "S28" to Spacing.S28,
            "S32" to Spacing.S32,
            "S36" to Spacing.S36,
            "S40" to Spacing.S40,
            "S44" to Spacing.S44,
            "S48" to Spacing.S48,
            "S52" to Spacing.S52,
            "S56" to Spacing.S56,
            "S60" to Spacing.S60,
            "S72" to Spacing.S72,
            "S76" to Spacing.S76,
            "S80" to Spacing.S80,
            "S84" to Spacing.S84,
            "S88" to Spacing.S88,
            "S96" to Spacing.S96,
            "S104" to Spacing.S104,
            "S108" to Spacing.S108,
            "S144" to Spacing.S144,
            // 全屏视口与系统安全边界
            "SCREEN_EDGE_GESTURE_GUARD" to Spacing.SCREEN_EDGE_GESTURE_GUARD,
            "OVERLAY_FULL_H_PHONE" to Spacing.OVERLAY_FULL_H_PHONE,
            "OVERLAY_FULL_H_TV" to Spacing.OVERLAY_FULL_H_TV,
            "OVERLAY_FULL_V_PHONE" to Spacing.OVERLAY_FULL_V_PHONE,
            "OVERLAY_FULL_V_TV" to Spacing.OVERLAY_FULL_V_TV,
            "OVERLAY_SCRIM_TOP_TAIL" to Spacing.OVERLAY_SCRIM_TOP_TAIL,
            "OVERLAY_SCRIM_BOTTOM_HEAD" to Spacing.OVERLAY_SCRIM_BOTTOM_HEAD,
            // 分屏抽屉与停靠预览舞台
            "FOCUS_CARD_H_PAD" to Spacing.FOCUS_CARD_H_PAD,
            "PANEL_H_PHONE" to Spacing.PANEL_H_PHONE,
            "PANEL_H_TV" to Spacing.PANEL_H_TV,
            "PANEL_TOP_PHONE" to Spacing.PANEL_TOP_PHONE,
            "PANEL_TOP_TV" to Spacing.PANEL_TOP_TV,
            "PANEL_BOTTOM_PHONE" to Spacing.PANEL_BOTTOM_PHONE,
            "PANEL_BOTTOM_TV" to Spacing.PANEL_BOTTOM_TV,
            "STAGE_DOCKED_INNER_PHONE" to Spacing.STAGE_DOCKED_INNER_PHONE,
            "STAGE_DOCKED_INNER_TV" to Spacing.STAGE_DOCKED_INNER_TV,
            "STAGE_DOCKED_OUTER_PHONE" to Spacing.STAGE_DOCKED_OUTER_PHONE,
            "STAGE_DOCKED_OUTER_TV" to Spacing.STAGE_DOCKED_OUTER_TV,
            "OVERLAY_DOCKED_TOP_PHONE" to Spacing.OVERLAY_DOCKED_TOP_PHONE,
            "OVERLAY_DOCKED_TOP_TV" to Spacing.OVERLAY_DOCKED_TOP_TV,
            "OVERLAY_DOCKED_BOTTOM_PHONE" to Spacing.OVERLAY_DOCKED_BOTTOM_PHONE,
            "OVERLAY_DOCKED_BOTTOM_TV" to Spacing.OVERLAY_DOCKED_BOTTOM_TV,
            "OVERLAY_DOCKED_SCRIM_EDGE" to Spacing.OVERLAY_DOCKED_SCRIM_EDGE,
            "STAGE_VIDEO_TOP_RESERVE_PHONE" to Spacing.STAGE_VIDEO_TOP_RESERVE_PHONE,
            "STAGE_VIDEO_TOP_RESERVE_TV" to Spacing.STAGE_VIDEO_TOP_RESERVE_TV,
            "STAGE_VIDEO_BOTTOM_RESERVE_PHONE" to Spacing.STAGE_VIDEO_BOTTOM_RESERVE_PHONE,
            "STAGE_VIDEO_BOTTOM_RESERVE_TV" to Spacing.STAGE_VIDEO_BOTTOM_RESERVE_TV,
            // 信息浮层内部嵌套层级
            "BADGE_DOT_GAP" to Spacing.BADGE_DOT_GAP,
            "BADGE_H_PAD" to Spacing.BADGE_H_PAD,
            "BADGE_SIBLING_GAP" to Spacing.BADGE_SIBLING_GAP,
            "CHANNEL_TRIGGER_ICON_GAP" to Spacing.CHANNEL_TRIGGER_ICON_GAP,
            "CHANNEL_TO_BADGES_GAP" to Spacing.CHANNEL_TO_BADGES_GAP,
            "SPEED_ARROW_GAP" to Spacing.SPEED_ARROW_GAP,
            "RIGHT_HEADER_SPEED_GAP_PHONE" to Spacing.RIGHT_HEADER_SPEED_GAP_PHONE,
            "RIGHT_HEADER_SPEED_GAP_TV" to Spacing.RIGHT_HEADER_SPEED_GAP_TV,
            "HEADER_REGIONS_GAP" to Spacing.HEADER_REGIONS_GAP,
            "PROGRESS_BAR_HEIGHT" to Spacing.PROGRESS_BAR_HEIGHT,
            "PROGRESS_HALO_EXPAND" to Spacing.PROGRESS_HALO_EXPAND,
            "PROGRESS_ORIGIN_TICK_GAP" to Spacing.PROGRESS_ORIGIN_TICK_GAP,
            "PROGRESS_TOUCH_HEIGHT" to Spacing.PROGRESS_TOUCH_HEIGHT,
            "PROGRAM_TO_PROGRESS_GAP" to Spacing.PROGRAM_TO_PROGRESS_GAP,
            "PROGRESS_TO_NEXT_GAP" to Spacing.PROGRESS_TO_NEXT_GAP,
            "TOP_TOUCH_EXPAND_H" to Spacing.TOP_TOUCH_EXPAND_H,
            "TOP_TOUCH_EXPAND_V" to Spacing.TOP_TOUCH_EXPAND_V,
            "LIVE_TOUCH_EXPAND_H" to Spacing.LIVE_TOUCH_EXPAND_H,
            "LIVE_TOUCH_EXPAND_BOTTOM" to Spacing.LIVE_TOUCH_EXPAND_BOTTOM,
            "BAR_THUMB_GRAB_SLOP" to Spacing.BAR_THUMB_GRAB_SLOP,
            "BAR_GRAB_DECAY" to Spacing.BAR_GRAB_DECAY,
            // 左侧选台栏与频道滚轮
            "TAB_TOP_PAD_TV" to Spacing.TAB_TOP_PAD_TV,
            "TAB_BOTTOM_PAD_TV" to Spacing.TAB_BOTTOM_PAD_TV,
            "TAB_INDICATOR_BOTTOM_TV" to Spacing.TAB_INDICATOR_BOTTOM_TV,
            "TAB_TOP_PAD_PHONE" to Spacing.TAB_TOP_PAD_PHONE,
            "TAB_BOTTOM_PAD_PHONE" to Spacing.TAB_BOTTOM_PAD_PHONE,
            "TAB_INDICATOR_BOTTOM_PHONE" to Spacing.TAB_INDICATOR_BOTTOM_PHONE,
            "TAB_BAR_BOTTOM_GAP" to Spacing.TAB_BAR_BOTTOM_GAP,
            "FOCUS_CARD_V_INSET" to Spacing.FOCUS_CARD_V_INSET,
            "CHANNEL_ROW_H_PAD_TV" to Spacing.CHANNEL_ROW_H_PAD_TV,
            "CHANNEL_ROW_START_PAD_PHONE" to Spacing.CHANNEL_ROW_START_PAD_PHONE,
            "CHANNEL_THUMB_TO_TEXT_GAP" to Spacing.CHANNEL_THUMB_TO_TEXT_GAP,
            "PLAYING_BARS_GAP" to Spacing.PLAYING_BARS_GAP,
            "CHANNEL_TEXT_STACK_GAP" to Spacing.CHANNEL_TEXT_STACK_GAP,
            "CHANNEL_STAR_GAP_TV" to Spacing.CHANNEL_STAR_GAP_TV,
            "CHANNEL_THUMB_SHADE_H" to Spacing.CHANNEL_THUMB_SHADE_H,
            "EMPTY_STATE_H_PAD" to Spacing.EMPTY_STATE_H_PAD,
            "EMPTY_STATE_ICON_GAP" to Spacing.EMPTY_STATE_ICON_GAP,
            "WHEEL_EDGE_FADE" to Spacing.WHEEL_EDGE_FADE,
            // 设置页分组层级
            "SETTINGS_CONTENT_TOP_PHONE" to Spacing.SETTINGS_CONTENT_TOP_PHONE,
            "SETTINGS_CONTENT_TOP_TV" to Spacing.SETTINGS_CONTENT_TOP_TV,
            "SETTINGS_CONTENT_BOTTOM_PHONE" to Spacing.SETTINGS_CONTENT_BOTTOM_PHONE,
            "SETTINGS_CONTENT_BOTTOM_TV" to Spacing.SETTINGS_CONTENT_BOTTOM_TV,
            "SETTINGS_FIRST_SECTION_TOP" to Spacing.SETTINGS_FIRST_SECTION_TOP,
            "SETTINGS_SECTION_GAP_PHONE" to Spacing.SETTINGS_SECTION_GAP_PHONE,
            "SETTINGS_SECTION_GAP_TV" to Spacing.SETTINGS_SECTION_GAP_TV,
            "SETTINGS_HEADER_TO_ROW_PHONE" to Spacing.SETTINGS_HEADER_TO_ROW_PHONE,
            "SETTINGS_HEADER_TO_ROW_TV" to Spacing.SETTINGS_HEADER_TO_ROW_TV,
            "SETTINGS_HEADER_H_PAD" to Spacing.SETTINGS_HEADER_H_PAD,
            "SETTINGS_HEADER_ICON_GAP" to Spacing.SETTINGS_HEADER_ICON_GAP,
            "SETTINGS_TIP_TOP_PAD" to Spacing.SETTINGS_TIP_TOP_PAD,
            "SETTINGS_TIP_BOTTOM_PAD" to Spacing.SETTINGS_TIP_BOTTOM_PAD,
            "SETTINGS_CELL_H_PAD" to Spacing.SETTINGS_CELL_H_PAD,
            "SETTINGS_CELL_V_PAD" to Spacing.SETTINGS_CELL_V_PAD,
            "SETTINGS_UPDATE_GAP" to Spacing.SETTINGS_UPDATE_GAP,
            "SETTINGS_FOOTER_H_PAD" to Spacing.SETTINGS_FOOTER_H_PAD,
            "SETTINGS_FOOTER_TOP_PHONE" to Spacing.SETTINGS_FOOTER_TOP_PHONE,
            "SETTINGS_FOOTER_TOP_TV" to Spacing.SETTINGS_FOOTER_TOP_TV,
            "SETTINGS_FOOTER_BOTTOM_PHONE" to Spacing.SETTINGS_FOOTER_BOTTOM_PHONE,
            "SETTINGS_SCROLL_BREATH" to Spacing.SETTINGS_SCROLL_BREATH,
            "SETTINGS_EDGE_FADE" to Spacing.SETTINGS_EDGE_FADE,
            // 右侧回看节目单
            "GUIDE_ROW_H_PAD" to Spacing.GUIDE_ROW_H_PAD,
            "GUIDE_HEADER_TOP_TV" to Spacing.GUIDE_HEADER_TOP_TV,
            "GUIDE_HEADER_BOTTOM" to Spacing.GUIDE_HEADER_BOTTOM,
            "GUIDE_HEADER_ACTION_H_PAD" to Spacing.GUIDE_HEADER_ACTION_H_PAD,
            "GUIDE_HEADER_ACTION_V_PAD" to Spacing.GUIDE_HEADER_ACTION_V_PAD,
            "GUIDE_DAY_BAR_TOP_TV" to Spacing.GUIDE_DAY_BAR_TOP_TV,
            "GUIDE_DAY_BAR_BOTTOM_TV" to Spacing.GUIDE_DAY_BAR_BOTTOM_TV,
            "GUIDE_DAY_BAR_BOTTOM_PHONE" to Spacing.GUIDE_DAY_BAR_BOTTOM_PHONE,
            "GUIDE_DAY_ARROW_V_PAD_PHONE" to Spacing.GUIDE_DAY_ARROW_V_PAD_PHONE,
            "GUIDE_DAY_ARROW_OPTICAL_INSET" to Spacing.GUIDE_DAY_ARROW_OPTICAL_INSET,
            "GUIDE_DAY_ARROW_H_PAD_PHONE" to Spacing.GUIDE_DAY_ARROW_H_PAD_PHONE,
            "GUIDE_DAY_LABEL_TO_ARROWS_TV" to Spacing.GUIDE_DAY_LABEL_TO_ARROWS_TV,
            "GUIDE_DAY_ARROW_GAP_TV" to Spacing.GUIDE_DAY_ARROW_GAP_TV,
            "GUIDE_LIST_TOP_PAD" to Spacing.GUIDE_LIST_TOP_PAD,
            "GUIDE_LIST_BOTTOM_PAD" to Spacing.GUIDE_LIST_BOTTOM_PAD,
            "GUIDE_TIP_TOP_PAD" to Spacing.GUIDE_TIP_TOP_PAD,
            "GUIDE_TIP_BOTTOM_PAD" to Spacing.GUIDE_TIP_BOTTOM_PAD,
            "GUIDE_ROW_V_PAD" to Spacing.GUIDE_ROW_V_PAD,
            "GUIDE_ROW_V_PAD_COMPACT" to Spacing.GUIDE_ROW_V_PAD_COMPACT,
            "GUIDE_TIME_SAFETY_PAD" to Spacing.GUIDE_TIME_SAFETY_PAD,
            "GUIDE_TIME_TO_TITLE_GAP" to Spacing.GUIDE_TIME_TO_TITLE_GAP,
            "GUIDE_TITLE_TO_STATUS_GAP" to Spacing.GUIDE_TITLE_TO_STATUS_GAP,
            "GUIDE_BARS_TO_STATUS_GAP" to Spacing.GUIDE_BARS_TO_STATUS_GAP,
            "GUIDE_EDGE_FADE" to Spacing.GUIDE_EDGE_FADE,
            // 悬浮胶囊、封面遮罩与微动效位移
            "HUD_SIDE_PAD" to Spacing.HUD_SIDE_PAD,
            "HUD_INNER_GAP" to Spacing.HUD_INNER_GAP,
            "HUD_TEXT_V_BREATH" to Spacing.HUD_TEXT_V_BREATH,
            "HUD_TOP_MARGIN" to Spacing.HUD_TOP_MARGIN,
            "COVER_H_PAD" to Spacing.COVER_H_PAD,
            "COVER_V_PAD" to Spacing.COVER_V_PAD,
            "COVER_ACCENT_TO_TITLE_GAP" to Spacing.COVER_ACCENT_TO_TITLE_GAP,
            "COVER_TITLE_TO_SUBTITLE_GAP" to Spacing.COVER_TITLE_TO_SUBTITLE_GAP,
            "PILL_H_PAD_TV" to Spacing.PILL_H_PAD_TV,
            "PILL_V_PAD_TV" to Spacing.PILL_V_PAD_TV,
            "PILL_H_PAD_PHONE" to Spacing.PILL_H_PAD_PHONE,
            "PILL_V_PAD_PHONE" to Spacing.PILL_V_PAD_PHONE,
            "PILL_ICON_GAP" to Spacing.PILL_ICON_GAP,
            "PILL_RADIUS" to Spacing.PILL_RADIUS,
            "CARD_BOTTOM_FULL" to Spacing.CARD_BOTTOM_FULL,
            "CARD_BOTTOM_DOCKED_PHONE" to Spacing.CARD_BOTTOM_DOCKED_PHONE,
            "CARD_BOTTOM_DOCKED_TV" to Spacing.CARD_BOTTOM_DOCKED_TV,
            "CARD_SAFE_H_MARGIN" to Spacing.CARD_SAFE_H_MARGIN,
            "TOUCH_GUIDE_SAFE_H_MARGIN" to Spacing.TOUCH_GUIDE_SAFE_H_MARGIN,
            "MOTION_BOUNDARY_BUMP" to Spacing.MOTION_BOUNDARY_BUMP,
            "MOTION_HUD_EXIT_SHIFT" to Spacing.MOTION_HUD_EXIT_SHIFT,
            "MOTION_FLOAT_SHIFT" to Spacing.MOTION_FLOAT_SHIFT,
            "MOTION_PANEL_PARALLAX" to Spacing.MOTION_PANEL_PARALLAX,
            "MOTION_PAGE_SHIFT" to Spacing.MOTION_PAGE_SHIFT,
        )
        for ((name, value) in allTokens) {
            assertOnFourDpGrid(name, value)
        }

        // 底栏进度条触控内缩与负边距补偿还原出的视觉间距必须精准落回 8dp / 12dp
        assertOnFourDpGrid("PROGRESS_TOUCH_INSET_DP", ProgramOverlay.PROGRESS_TOUCH_INSET_DP)
        assertEqualTokens(
            "programRow -> progressBar visual gap",
            Spacing.PROGRAM_TO_PROGRESS_GAP,
            sum(ProgramOverlay.PROGRESS_TOUCH_INSET_DP, ProgramOverlay.PROGRESS_TOP_MARGIN_DP),
        )
        assertEqualTokens(
            "progressBar -> subBarSlot visual gap",
            Spacing.PROGRESS_TO_NEXT_GAP,
            sum(ProgramOverlay.PROGRESS_TOUCH_INSET_DP, ProgramOverlay.SUB_BAR_TOP_MARGIN_DP),
        )
    }

    @Test
    fun gestaltProximityAndNestingInvariantsHold() {
        // 顶栏嵌套：徽标圆点↔文字 < 徽标内边距/同级间距 < 频道触发器↔徽标组 < 左右区块 < 屏幕安全边距
        assertStrictlyIncreasing(
            "overlay topBar hierarchy",
            Spacing.BADGE_DOT_GAP,
            Spacing.BADGE_H_PAD,
            Spacing.CHANNEL_TO_BADGES_GAP,
            Spacing.HEADER_REGIONS_GAP,
            Spacing.OVERLAY_FULL_H_PHONE,
            Spacing.OVERLAY_FULL_H_TV,
        )
        assertStrictlyIncreasing(
            "channel trigger internal vs external gap",
            Spacing.CHANNEL_TRIGGER_ICON_GAP,
            Spacing.CHANNEL_TO_BADGES_GAP,
        )

        // 底栏邻近性：底栏内部紧凑间距（4dp） < 停靠底边距（12/20dp） < 全屏底边距（20/28dp）
        assertEqualTokens("bottomBar symmetric progress gaps", Spacing.PROGRAM_TO_PROGRESS_GAP, Spacing.PROGRESS_TO_NEXT_GAP)
        assertStrictlyIncreasing(
            "overlay bottomBar proximity",
            Spacing.PROGRESS_TO_NEXT_GAP,
            Spacing.OVERLAY_DOCKED_BOTTOM_PHONE,
            Spacing.OVERLAY_FULL_V_PHONE,
            Spacing.OVERLAY_FULL_V_TV,
        )

        // 频道滚轮行嵌套：行内文案堆叠 < 音浪间距 < 焦点卡内距 / 缩略图↔文案列 < 抽屉左右留白
        assertStrictlyIncreasing(
            "channel wheel row nesting",
            Spacing.CHANNEL_TEXT_STACK_GAP,
            Spacing.PLAYING_BARS_GAP,
            Spacing.CHANNEL_ROW_H_PAD_TV,
            Spacing.PANEL_H_PHONE,
            Spacing.PANEL_H_TV,
        )
        assertEqualTokens(
            "TV focus card pad & thumb-to-text gap",
            Spacing.CHANNEL_ROW_H_PAD_TV,
            Spacing.CHANNEL_THUMB_TO_TEXT_GAP,
        )

        // 设置页分组邻近性：组内标题↔选项行 < 选项格纵内距 < 跨分组间距
        assertStrictlyIncreasing(
            "settings phone section proximity",
            Spacing.SETTINGS_HEADER_TO_ROW_PHONE,
            Spacing.SETTINGS_CELL_V_PAD,
            Spacing.SETTINGS_SECTION_GAP_PHONE,
        )
        assertStrictlyIncreasing(
            "settings TV section proximity",
            Spacing.SETTINGS_HEADER_TO_ROW_TV,
            Spacing.SETTINGS_CELL_V_PAD,
            Spacing.SETTINGS_SECTION_GAP_TV,
        )

        // 回看节目单行嵌套：音浪↔状态字 < 时间↔标题 < 行水平内距 < 抽屉左右留白
        assertStrictlyIncreasing(
            "guide row nesting",
            Spacing.GUIDE_BARS_TO_STATUS_GAP,
            Spacing.GUIDE_TIME_TO_TITLE_GAP,
            Spacing.GUIDE_ROW_H_PAD,
            Spacing.PANEL_H_PHONE,
            Spacing.PANEL_H_TV,
        )
        assertEqualTokens("guide time gap & title-status gap", Spacing.GUIDE_TIME_TO_TITLE_GAP, Spacing.GUIDE_TITLE_TO_STATUS_GAP)

        // 封面遮罩与亮度/音量药丸：外容器内边距 > 区块间距 > 内部子元素间距
        assertStrictlyIncreasing(
            "cover nesting",
            Spacing.COVER_TITLE_TO_SUBTITLE_GAP,
            Spacing.COVER_ACCENT_TO_TITLE_GAP,
            Spacing.COVER_V_PAD,
            Spacing.COVER_H_PAD,
        )
        assertStrictlyIncreasing(
            "HUD pill enclosure",
            Spacing.HUD_INNER_GAP,
            Spacing.HUD_SIDE_PAD,
        )
    }

    @Test
    fun splitScreenSymmetryAndSmallScreenBudgetHold() {
        // 抽屉与停靠舞台共同区域：抽屉左右留白与停靠舞台内外两侧镜像对称等距，避免左右黑边偏心
        assertEqualTokens("phone drawer & stage inner symmetry", Spacing.PANEL_H_PHONE, Spacing.STAGE_DOCKED_INNER_PHONE)
        assertEqualTokens("TV drawer & stage inner symmetry", Spacing.PANEL_H_TV, Spacing.STAGE_DOCKED_INNER_TV)
        assertEqualTokens("phone stage inner == outer", Spacing.STAGE_DOCKED_INNER_PHONE, Spacing.STAGE_DOCKED_OUTER_PHONE)
        assertEqualTokens("TV stage inner == outer", Spacing.STAGE_DOCKED_INNER_TV, Spacing.STAGE_DOCKED_OUTER_TV)

        // 跨屏顶底基线：停靠顶栏对齐抽屉标签/标题栏（含子视图 4dp 顶内边距），底栏对齐抽屉底基线
        assertEqualTokens(
            "phone docked top aligns with drawer tab",
            Spacing.OVERLAY_DOCKED_TOP_PHONE,
            sum(Spacing.PANEL_TOP_PHONE, Spacing.TAB_TOP_PAD_PHONE),
        )
        assertEqualTokens(
            "phone docked top aligns with guide header",
            Spacing.OVERLAY_DOCKED_TOP_PHONE,
            sum(Spacing.PANEL_TOP_PHONE, Spacing.GUIDE_HEADER_ACTION_V_PAD),
        )
        assertEqualTokens(
            "TV docked top aligns with drawer tab",
            Spacing.OVERLAY_DOCKED_TOP_TV,
            sum(Spacing.PANEL_TOP_TV, Spacing.TAB_TOP_PAD_TV),
        )
        assertEqualTokens(
            "TV docked top aligns with guide header",
            Spacing.OVERLAY_DOCKED_TOP_TV,
            sum(Spacing.PANEL_TOP_TV, Spacing.GUIDE_HEADER_TOP_TV),
        )
        assertEqualTokens(
            "phone docked bottom baseline",
            Spacing.OVERLAY_DOCKED_BOTTOM_PHONE,
            sum(Spacing.PANEL_BOTTOM_PHONE, Spacing.SETTINGS_FOOTER_BOTTOM_PHONE),
        )
        assertEqualTokens("TV docked bottom baseline", Spacing.OVERLAY_DOCKED_BOTTOM_TV, Spacing.PANEL_BOTTOM_TV)

        // 左/右列表与设置页水平阅读线及右侧操作按钮共用 FOCUS_CARD_H_PAD（12dp）
        assertEqualTokens("drawer TV row vs shared focus pad", Spacing.FOCUS_CARD_H_PAD, Spacing.CHANNEL_ROW_H_PAD_TV)
        assertEqualTokens("settings header vs shared focus pad", Spacing.FOCUS_CARD_H_PAD, Spacing.SETTINGS_HEADER_H_PAD)
        assertEqualTokens("guide row vs shared focus pad", Spacing.FOCUS_CARD_H_PAD, Spacing.GUIDE_ROW_H_PAD)
        assertEqualTokens("guide action vs shared focus pad", Spacing.FOCUS_CARD_H_PAD, Spacing.GUIDE_HEADER_ACTION_H_PAD)

        // 设置页滚动呼吸留白不得小于上下渐隐带，防止聚焦分组标题或焦点胶囊被渐隐遮罩吃掉
        assertLessOrEqual(
            "settings edge fade <= scroll breath",
            Spacing.SETTINGS_EDGE_FADE,
            Spacing.SETTINGS_SCROLL_BREATH,
        )

        // 停靠态提示胶囊浮起高度必须严格高于底栏视频预留区
        assertStrictlyIncreasing(
            "phone docked card above reserve",
            Spacing.STAGE_VIDEO_BOTTOM_RESERVE_PHONE,
            Spacing.CARD_BOTTOM_DOCKED_PHONE,
        )
        assertStrictlyIncreasing(
            "TV docked card above reserve",
            Spacing.STAGE_VIDEO_BOTTOM_RESERVE_TV,
            Spacing.CARD_BOTTOM_DOCKED_TV,
        )

        // 手机顶栏 MultiTouchDelegate 水平扩展热区两倍不超出相邻按钮间距，避免误触抢点
        assertLessOrEqual(
            "top touch expand vs sibling badges",
            sum(Spacing.TOP_TOUCH_EXPAND_H, Spacing.TOP_TOUCH_EXPAND_H),
            Spacing.BADGE_SIBLING_GAP,
        )
        assertLessOrEqual(
            "top touch expand vs trigger-badge gap",
            sum(Spacing.TOP_TOUCH_EXPAND_H, Spacing.TOP_TOUCH_EXPAND_H),
            Spacing.CHANNEL_TO_BADGES_GAP,
        )

        // 640×360dp 小屏横屏（黄金分割侧栏 38.2% = 244dp）停靠态缩小预览仍保持完整 16:9 且不裁切
        val rect = PlayerActivity.computeShrunkVideoRect(
            totalWidth = 640,
            totalHeight = 360,
            leftInset = 244,
            leftPadding = Spacing.STAGE_DOCKED_INNER_PHONE,
            rightPadding = Spacing.STAGE_DOCKED_OUTER_PHONE,
            topReserved = Spacing.STAGE_VIDEO_TOP_RESERVE_PHONE,
            bottomReserved = Spacing.STAGE_VIDEO_BOTTOM_RESERVE_PHONE,
            aspectRatio = 16f / 9f,
        )
        assertNotNull(rect)
        val preview = rect!!
        assertTrue("small-screen preview width ${preview.width} should be >= 360", preview.width >= 360)
        assertTrue("small-screen preview height ${preview.height} should be >= 200", preview.height >= 200)
        assertEquals(16f / 9f, preview.width.toFloat() / preview.height.toFloat(), 0.02f)
    }

    private fun sum(vararg parts: Int): Int = parts.sum()

    private fun assertOnFourDpGrid(name: String, value: Int) {
        assertTrue("$name ($value) must be >= 0", value >= 0)
        assertEquals("$name ($value) must be a multiple of 4", 0, value % 4)
    }

    private fun assertEqualTokens(label: String, expected: Int, actual: Int) {
        assertEquals(label, expected, actual)
    }

    private fun assertLessOrEqual(label: String, left: Int, right: Int) {
        assertTrue("$label: expected $left <= $right", left <= right)
    }

    private fun assertStrictlyIncreasing(chainLabel: String, vararg values: Int) {
        for ((idx, curr) in values.withIndex()) {
            if (idx > 0) {
                val prev = values[idx - 1]
                assertTrue("$chainLabel[$idx]: expected $prev < $curr", prev < curr)
            }
        }
    }
}
