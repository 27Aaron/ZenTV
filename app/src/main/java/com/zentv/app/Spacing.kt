package com.zentv.app

/**
 * 全应用 4dp 模数间距 Token 体系（编译期 `const val` 全内联，零运行时分配与方法开销）。
 *
 * 分为两层：
 * 1. **基础刻度（`S0`–`S108`）**：全部为 4dp 整数倍，禁止在布局中使用非 4 倍数魔数；
 * 2. **格式塔语义 Token**：按产品内各元素的逻辑关系与嵌套层级赋值——
 *    - 邻近性（Proximity）：同一逻辑单元内部间距 < 跨单元间距 < 跨区块间距 < 屏幕安全边距；
 *    - 共同区域与嵌套（Common Region）：外层容器内边距 ≥ 内部卡片/分组间距 > 卡片内边距 ≥ 行内元素间距 > 微距；
 *    - 对称与连续性（Symmetry & Continuity）：左右抽屉面板、停靠预览视频与停靠浮层共享同一套边界 Token，
 *      确保跨屏顶底基线与列表阅读线对齐。
 *
 * 注：字体/音浪的 `1dp` 光学基线补偿、微字号双行网速内部行距 `1.8dp` 以及组件固有尺寸
 * （如 `14×2dp` 底杠、`5dp` 进度圆球半径、16:9 缩略图尺寸）不属于布局间距，不纳入此表。
 */
internal object Spacing {

    // ---------- 第一层：4dp 基础原子刻度 ----------

    const val S0 = 0
    const val S4 = 4
    const val S8 = 8
    const val S12 = 12
    const val S16 = 16
    const val S20 = 20
    const val S24 = 24
    const val S28 = 28
    const val S32 = 32
    const val S36 = 36
    const val S40 = 40
    const val S44 = 44
    const val S48 = 48
    const val S52 = 52
    const val S56 = 56
    const val S60 = 60
    const val S72 = 72
    const val S76 = 76
    const val S80 = 80
    const val S84 = 84
    const val S88 = 88
    const val S96 = 96
    const val S104 = 104
    const val S108 = 108
    const val S144 = 144

    // ---------- 第二层：全屏视口与系统安全边界 ----------

    /** 手机全屏四边系统手势保护区（侧滑返回、通知栏、返回桌面） */
    const val SCREEN_EDGE_GESTURE_GUARD = S32

    /** 全屏信息浮层左右外边距：手机 32dp，电视 40dp（5% 过扫描安全区） */
    const val OVERLAY_FULL_H_PHONE = S32
    const val OVERLAY_FULL_H_TV = S40

    /** 全屏信息浮层上下外边距（顶底对称）：手机 20dp，电视 28dp */
    const val OVERLAY_FULL_V_PHONE = S20
    const val OVERLAY_FULL_V_TV = S28

    /** 全屏信息浮层顶部/底部羽化遮罩过渡尾长 */
    const val OVERLAY_SCRIM_TOP_TAIL = S56
    const val OVERLAY_SCRIM_BOTTOM_HEAD = S72

    // ---------- 分屏抽屉容器与停靠预览舞台（EdgeDrawerPanel / PreviewBoundsController / ProgramOverlay 共用） ----------

    /** 焦点卡片与列表行统一水平内边距（左选台栏 / 设置页 / 右回看节目单共用，跨面板 12dp 阅读线齐平） */
    const val FOCUS_CARD_H_PAD = S12

    /** 抽屉左右对称留白（手机 16dp，电视四边对称 20dp），与舞台内侧跨分隔线镜像对称；手机横屏较矮，顶底留白相应收紧 */
    const val PANEL_H_PHONE = S16
    const val PANEL_H_TV = S20
    const val PANEL_TOP_PHONE = S12
    const val PANEL_TOP_TV = S20
    const val PANEL_BOTTOM_PHONE = S4
    const val PANEL_BOTTOM_TV = S20

    /** 停靠态缩小视频与停靠浮层共用水平基准边距：内侧（贴面板 1px 分隔线）与外缘（贴屏幕边）对称等距，避免左右黑边偏心 */
    const val STAGE_DOCKED_INNER_PHONE = S16
    const val STAGE_DOCKED_INNER_TV = S20
    const val STAGE_DOCKED_OUTER_PHONE = S16
    const val STAGE_DOCKED_OUTER_TV = S20

    /** 停靠浮层上下外边距：顶部抬升 4dp 与左右抽屉标签/标题栏齐平（手机 16dp，电视 24dp）；底部与抽屉底基线对齐（12/20dp） */
    const val OVERLAY_DOCKED_TOP_PHONE = S16
    const val OVERLAY_DOCKED_TOP_TV = S24
    const val OVERLAY_DOCKED_BOTTOM_PHONE = S12
    const val OVERLAY_DOCKED_BOTTOM_TV = S20
    const val OVERLAY_DOCKED_SCRIM_EDGE = S4

    /** 停靠缩小视频上下预留区：使视频在停靠顶栏与底栏之间保持上下均衡留白（手机 48/76dp，电视 60/88dp） */
    const val STAGE_VIDEO_TOP_RESERVE_PHONE = S48
    const val STAGE_VIDEO_TOP_RESERVE_TV = S60
    const val STAGE_VIDEO_BOTTOM_RESERVE_PHONE = S76
    const val STAGE_VIDEO_BOTTOM_RESERVE_TV = S88

    // ---------- 信息浮层内部嵌套层级（ProgramOverlay / ProgramOverlayViews） ----------

    /** 状态徽标内圆点 ↔ 文字微距（4dp） < 徽标内边距/同级徽标间距（8dp） < 频道名与徽标组间距（12dp） < 左右区块间距（16dp） */
    const val BADGE_DOT_GAP = S4
    const val BADGE_H_PAD = S8
    const val BADGE_SIBLING_GAP = S8
    const val CHANNEL_TRIGGER_ICON_GAP = S8
    const val CHANNEL_TO_BADGES_GAP = S12
    const val SPEED_ARROW_GAP = S4
    const val RIGHT_HEADER_SPEED_GAP_PHONE = S8
    const val RIGHT_HEADER_SPEED_GAP_TV = S12
    const val HEADER_REGIONS_GAP = S16

    /** 底栏进度条：36dp 触控区居中绘 4dp 轨道（上下各 16dp）；双端统一 4/4dp 布局间距，叠字框余白后呈紧凑黄金比 */
    const val PROGRESS_BAR_HEIGHT = S4
    const val PROGRESS_HALO_EXPAND = S4
    const val PROGRESS_ORIGIN_TICK_GAP = S4
    const val PROGRESS_TOUCH_HEIGHT = S36
    const val PROGRAM_TO_PROGRESS_GAP = S4
    const val PROGRESS_TO_NEXT_GAP = S4

    /** 手机端浮层触控热区扩展与拖动抓取容差 */
    const val TOP_TOUCH_EXPAND_H = S4
    const val TOP_TOUCH_EXPAND_V = S12
    const val LIVE_TOUCH_EXPAND_H = S12
    const val LIVE_TOUCH_EXPAND_BOTTOM = S16
    const val BAR_THUMB_GRAB_SLOP = S20
    const val BAR_GRAB_DECAY = S48

    // ---------- 左侧选台栏与频道滚轮（ChannelDrawer / PlayingBarsView） ----------

    /** 顶部分组标签栏内边距与底部短底杠定位（保证双端文字到底杠视觉间距一致，手机横屏不再多占纵高） */
    const val TAB_TOP_PAD_TV = S4
    const val TAB_BOTTOM_PAD_TV = S12
    const val TAB_INDICATOR_BOTTOM_TV = S4
    const val TAB_TOP_PAD_PHONE = S4
    const val TAB_BOTTOM_PAD_PHONE = S12
    const val TAB_INDICATOR_BOTTOM_PHONE = S4
    const val TAB_BAR_BOTTOM_GAP = S8

    /** 频道滚轮行嵌套：行内文案堆叠 4dp < 音浪/手机行内距 8dp < 电视焦点卡四边内距 / 缩略图↔文案 12dp < 抽屉左右留白 16/20dp */
    const val FOCUS_CARD_V_INSET = S8
    const val CHANNEL_ROW_H_PAD_TV = FOCUS_CARD_H_PAD
    const val CHANNEL_ROW_START_PAD_PHONE = S8
    const val CHANNEL_THUMB_TO_TEXT_GAP = S12
    const val PLAYING_BARS_GAP = S8
    const val CHANNEL_TEXT_STACK_GAP = S4
    const val CHANNEL_STAR_GAP_TV = S4
    const val CHANNEL_THUMB_SHADE_H = S16
    const val EMPTY_STATE_H_PAD = S16
    const val EMPTY_STATE_ICON_GAP = S12
    const val WHEEL_EDGE_FADE = S28

    // ---------- 设置页分组层级（SettingsPanel） ----------

    /** 设置页：组内标题↔选项行（4/8dp） << 选项格纵内边距（12dp） << 跨分组间距（20/24dp）；滚动余白 ≥ 渐隐带防止截断焦点 */
    const val SETTINGS_CONTENT_TOP_PHONE = S8
    const val SETTINGS_CONTENT_TOP_TV = S12
    const val SETTINGS_CONTENT_BOTTOM_PHONE = S16
    const val SETTINGS_CONTENT_BOTTOM_TV = S20
    const val SETTINGS_FIRST_SECTION_TOP = S0
    const val SETTINGS_SECTION_GAP_PHONE = S20
    const val SETTINGS_SECTION_GAP_TV = S24
    const val SETTINGS_HEADER_TO_ROW_PHONE = S4
    const val SETTINGS_HEADER_TO_ROW_TV = S8
    const val SETTINGS_HEADER_H_PAD = FOCUS_CARD_H_PAD
    const val SETTINGS_HEADER_ICON_GAP = S4
    const val SETTINGS_TIP_TOP_PAD = S8
    const val SETTINGS_TIP_BOTTOM_PAD = S12
    const val SETTINGS_CELL_H_PAD = S4
    const val SETTINGS_CELL_V_PAD = S12
    const val SETTINGS_UPDATE_GAP = S12
    const val SETTINGS_FOOTER_H_PAD = S12
    const val SETTINGS_FOOTER_TOP_PHONE = S8
    const val SETTINGS_FOOTER_TOP_TV = S12
    const val SETTINGS_FOOTER_BOTTOM_PHONE = S8
    const val SETTINGS_SCROLL_BREATH = S24
    const val SETTINGS_EDGE_FADE = S24

    // ---------- 右侧回看节目单（CatchupPanel） ----------

    /** 节目单行嵌套：音浪↔状态字 4dp < 时间↔标题 / 标题↔状态 8dp < 行左右内边距 12dp < 抽屉左右留白 16/20dp */
    const val GUIDE_ROW_H_PAD = FOCUS_CARD_H_PAD
    const val GUIDE_HEADER_TOP_TV = S4
    const val GUIDE_HEADER_BOTTOM = S4
    const val GUIDE_HEADER_ACTION_H_PAD = FOCUS_CARD_H_PAD
    const val GUIDE_HEADER_ACTION_V_PAD = S4
    const val GUIDE_DAY_BAR_TOP_TV = S4
    const val GUIDE_DAY_BAR_BOTTOM_TV = S8
    const val GUIDE_DAY_BAR_BOTTOM_PHONE = S4
    const val GUIDE_DAY_ARROW_V_PAD_PHONE = S12
    const val GUIDE_DAY_ARROW_OPTICAL_INSET = S4
    const val GUIDE_DAY_ARROW_H_PAD_PHONE = S8
    const val GUIDE_DAY_LABEL_TO_ARROWS_TV = S12
    const val GUIDE_DAY_ARROW_GAP_TV = S8
    const val GUIDE_LIST_TOP_PAD = S4
    const val GUIDE_LIST_BOTTOM_PAD = S16
    const val GUIDE_TIP_TOP_PAD = S16
    const val GUIDE_TIP_BOTTOM_PAD = S8
    const val GUIDE_ROW_V_PAD = S12
    const val GUIDE_ROW_V_PAD_COMPACT = S8
    const val GUIDE_TIME_SAFETY_PAD = S4
    const val GUIDE_TIME_TO_TITLE_GAP = S8
    const val GUIDE_TITLE_TO_STATUS_GAP = S8
    const val GUIDE_BARS_TO_STATUS_GAP = S4
    const val GUIDE_EDGE_FADE = S24

    // ---------- 悬浮胶囊、封面遮罩与统一微动效位移 ----------

    /** 亮度/音量药丸：端帽外侧内边距 16dp > 内部图标↔槽↔数值间距 8dp */
    const val HUD_SIDE_PAD = S16
    const val HUD_INNER_GAP = S8
    const val HUD_TEXT_V_BREATH = S16
    const val HUD_TOP_MARGIN = S56

    /** 加载/断流封面：容器内边距 32×24dp > 装饰红杠↔标题块 16dp > 标题↔副标题 8dp */
    const val COVER_H_PAD = S32
    const val COVER_V_PAD = S24
    const val COVER_ACCENT_TO_TITLE_GAP = S16
    const val COVER_TITLE_TO_SUBTITLE_GAP = S8

    /** 底部状态提示胶囊与首次手势引导胶囊 */
    const val PILL_H_PAD_TV = S24
    const val PILL_V_PAD_TV = S12
    const val PILL_H_PAD_PHONE = S20
    const val PILL_V_PAD_PHONE = S8
    const val PILL_ICON_GAP = S8
    const val PILL_RADIUS = S24
    const val CARD_BOTTOM_FULL = S40
    const val CARD_BOTTOM_DOCKED_PHONE = S84
    const val CARD_BOTTOM_DOCKED_TV = S144
    const val CARD_SAFE_H_MARGIN = S16
    const val TOUCH_GUIDE_SAFE_H_MARGIN = S24

    /** 统一 4dp 刻度动效位移：边界轻弹 4dp / HUD 退场 4dp / 浮现位移 8dp / 面板视差与浮层滑移 12dp / 翻页切组 16dp */
    const val MOTION_BOUNDARY_BUMP = S4
    const val MOTION_HUD_EXIT_SHIFT = S4
    const val MOTION_FLOAT_SHIFT = S8
    const val MOTION_PANEL_PARALLAX = S12
    const val MOTION_PAGE_SHIFT = S16
}
