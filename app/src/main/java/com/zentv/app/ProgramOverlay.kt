package com.zentv.app

import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.text.Layout
import android.text.SpannableString
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.ReplacementSpan
import android.text.style.StyleSpan
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.TouchDelegate
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.zentv.app.data.CatchupGuides
import com.zentv.app.data.CatchupPolicy
import com.zentv.app.data.CatchupProgram
import com.zentv.app.data.Channel
import com.zentv.app.data.ClockMode
import com.zentv.app.data.NetSpeedMeter
import com.zentv.app.data.NetSpeedMode
import com.zentv.app.data.Program
import com.zentv.app.data.ProgramGuide
import com.zentv.app.data.formatClock
import com.zentv.app.data.formatTimeRange as formatDataTimeRange
import com.zentv.app.data.safeAdd
import com.zentv.app.player.IntentSanitizer
import java.util.TimeZone
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.roundToInt

/**
 * 播放页信息浮层（TV 与手机横屏通用）：
 * - 顶部羽化半透遮罩：左上「频道名 + 画质标签（以及慢换台状态）」，右上「服务器校对时钟」；
 * - 底部羽化半透遮罩：当前节目名 + 起止时间、央视红细进度条（支持回看定位与拖动）、
 *   下一档预告。
 *
 * 用多段缓动曲线渐变（无硬边框、无悬浮黑块），老旧设备的 SurfaceView 硬解画面上也是虚化暗角。
 * 浮层不拦截触摸和焦点，选台侧边栏展开时自动避让停靠到右侧。
 */
class ProgramOverlay(private val context: Context) {

    private val handler = Handler(Looper.getMainLooper())
    private val autoHideRunnable = Runnable { hide() }
    private val tickRunnable = object : Runnable {
        override fun run() {
            if (!isShown) return
            render()
            handler.postDelayed(this, TICK_INTERVAL_MS)
        }
    }

    private val isTvDevice: Boolean = context.isTv()
    private val channelTextSp: Float = if (isTvDevice) CHANNEL_TEXT_SP else PHONE_CHANNEL_TEXT_SP
    private val clockTextSp: Float = if (isTvDevice) CLOCK_TEXT_SP else PHONE_CLOCK_TEXT_SP
    private val badgeTextSp: Float = if (isTvDevice) BADGE_TEXT_SP else PHONE_BADGE_TEXT_SP
    private val badgeHeightDp: Int = if (isTvDevice) BADGE_HEIGHT_DP else PHONE_BADGE_HEIGHT_DP
    private val programTextSp: Float = if (isTvDevice) PROGRAM_TEXT_SP else PHONE_PROGRAM_TEXT_SP
    private val timeTextSp: Float = if (isTvDevice) TIME_TEXT_SP else PHONE_TIME_TEXT_SP
    private val nextTextSp: Float = if (isTvDevice) NEXT_TEXT_SP else PHONE_NEXT_TEXT_SP
    private val subRowMinHeightDp: Int = if (isTvDevice) SUB_ROW_MIN_HEIGHT_DP else PHONE_SUB_ROW_MIN_HEIGHT_DP

    private val qualityBadgeBackground = createBadgeBackground()
    private val statusBadgeBackground = createBadgeBackground()
    private val liveActionBackground = createBadgeBackground()
    private val statusDotBackground = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(OklchTheme.palette.brand)
    }
    private var lastBadgeFill: Int = OklchTheme.palette.badgeFullFill
    private var lastBadgeStroke: Int = OklchTheme.palette.badgeFullStroke
    private var lastBadgeText: Int = OklchTheme.palette.badgeFullText
    private var lastBadgeAccent: Int = OklchTheme.palette.brand
    private var lastOverlayShadowColor: Int = Int.MIN_VALUE
    private val nextTagColorSpan = DynamicColorSpan(FULLSCREEN_MUTED)

    private fun createBadgeBackground(): ContinuousRoundedDrawable {
        val palette = OklchTheme.palette
        return roundedFill(palette.badgeFullFill, context.dp(BADGE_RADIUS_DP).toFloat()).apply {
            setStroke(1, palette.badgeFullStroke)
        }
    }
    private val root: FrameLayout = FrameLayout(context).apply {
        isClickable = false
        isFocusable = false
        visibility = View.GONE
        alpha = 0f
    }
    private val leftHeader: LinearLayout
    private val topBar: LinearLayout
    private val bottomBar: LinearLayout
    /** 手机端全屏顶栏左上角「☰ 频道名」点击区；电视端仅包裹频道名、不可点 */
    private val channelTrigger: LinearLayout
    /** 手机端全屏顶栏左上角「☰」图标（紧贴频道名左侧，点击「☰ 频道名」展开选台栏）；停靠态和电视端不显示 */
    private val menuIconView: MenuIconView?
    private val topScrim = FeatheredScrimDrawable(TOP_SCRIM_COLORS, SCRIM_STOPS, topToBottom = true)
    private val bottomScrim = FeatheredScrimDrawable(BOTTOM_SCRIM_COLORS, SCRIM_STOPS, topToBottom = false)
    private val channelNameView: TextView = context.singleLineText(
        channelTextSp,
        FULLSCREEN_PRIMARY,
        ellipsizeEnd = true,
    ).apply {
        setShadowLayer(SHADOW_RADIUS, 0f, SHADOW_DY, SHADOW_COLOR)
        lockCjkSingleLineMinHeight()
        // 中文字体 ascent 顶留白大于底留白，按实测字面中心上提微调，与右侧几何居中的画质胶囊严格同轴
        translationY = -cjkInkCenterOffsetPx()
    }
    private val qualityBadgeView: TextView = context.singleLineText(badgeTextSp, OklchTheme.palette.badgeFullText).apply {
        gravity = Gravity.CENTER
        setPadding(context.dp(Spacing.BADGE_H_PAD), 0, context.dp(Spacing.BADGE_H_PAD), 0)
        background = qualityBadgeBackground
        visibility = View.GONE
    }
    private val statusDotView: View = View(context).apply {
        background = statusDotBackground
        visibility = View.GONE
    }
    private val statusLabelView: TextView = context.singleLineText(badgeTextSp, OklchTheme.palette.badgeFullText).apply {
        gravity = Gravity.CENTER
    }
    private val statusBadgeView: LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER
        isBaselineAligned = false
        setPadding(context.dp(Spacing.BADGE_H_PAD), 0, context.dp(Spacing.BADGE_H_PAD), 0)
        background = statusBadgeBackground
        visibility = View.GONE
        val dotSize = context.dp(STATUS_DOT_DP)
        addView(
            statusDotView,
            LinearLayout.LayoutParams(dotSize, dotSize).apply {
                marginEnd = context.dp(Spacing.BADGE_DOT_GAP)
            },
        )
        addView(
            statusLabelView,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )
    }
    private val rightHeader: LinearLayout
    private val clockView: OutlinedClockTextView
    private val headerDividerView: HeaderDividerView
    private val speedView: NetSpeedView
    private val dividerMarginStartPx: Int
    private val dividerMarginEndPx: Int
    private val programRow: LinearLayout
    private val programTitleView: TextView
    private val programTimeView: TextView
    private val progressBar: ProgramProgressBar
    private val nextProgramView: TextView

    /** 进度条下面那条「副行」：左「下一档预告 / 回看进度标签」，右「回到直播 / 按返回回直播」 */
    private val subBarSlot: LinearLayout
    private val seekLabelView: TextView
    private val liveActionView: TextView

    private var currentChannel: Channel? = null
    private var qualityName: String = ""
    private var loadingHint: String? = null

    /** 回看会话：非空时底部节目块改用这档节目（进度按播放位置走），顶部挂「回看」胶囊 */
    private var catchup: CatchupSession? = null

    private class CatchupSession(
        val title: String,
        val startAt: Long,
        val durationSec: Long,
        /** 此刻放到的节目时刻（秒），由页面按播放位置折算 */
        val positionSec: () -> Long,
    )

    /** 当前展示的节目是否支持回看拖动（决定圆球是否显示、是否响应拖动/左右回看） */
    var isSeekable: Boolean = false
        private set

    /** 进度条此刻代表的那档节目（回看时是回看档，直播时是正在播档），seek 的一致性依据它 */
    private var displayedProgramCache: Program? = null

    /** seek（回看进度）模式：圆球变成大号、副行换成目标时刻标签，浮层暂停自动淡出 */
    private var seekActive: Boolean = false
    private var seekStartAtSec: Long = 0
    private var seekEndAtSec: Long = 0
    private var seekOriginAtSec: Long = 0
    private var seekTzOffsetMs: Int = 0
    private var lastSeekEffectiveSec: Long = Long.MIN_VALUE
    private var seekSnappedToLive: Boolean = false
    private var seekLabelCache: CharSequence = ""

    /** 避免 15 秒刷新 / 拖动期间对未变化的文案重复排版与 setText */
    private var renderedChannelName: String? = null
    private var renderedQualityName: String? = null
    private var renderedClockText: String? = null
    private var renderedRxText: String? = null
    private var renderedTxText: String? = null
    private var renderedProgramTitle: String? = null
    private var renderedProgramTime: String? = null
    private var renderedNextKey: String? = null
    private var renderedLiveActionText: String? = null

    /** 手机拖进度条用 */
    private var barTouchDownX: Float = 0f
    private var barGrabOffsetX: Float = 0f
    private var barDragging: Boolean = false
    private var barGrabbedThumb: Boolean = false
    private var barMoved: Boolean = false
    private var barAtLiveEdge: Boolean = false
    private var barAtStart: Boolean = false
    private var barLastTargetSec: Long = 0L
    private val barTouchSlop: Int = ViewConfiguration.get(context).scaledTouchSlop
    private val barThumbGrabSlop: Float = context.dp(Spacing.BAR_THUMB_GRAB_SLOP).toFloat()
    private val barGrabDecayPx: Float = context.dp(Spacing.BAR_GRAB_DECAY).toFloat()

    /** 全面屏挖孔安全区，避免全屏或停靠态顶栏频道名/时钟与底栏节目信息被摄像头孔压住 */
    private var cutoutLeft: Int = 0
    private var cutoutTop: Int = 0
    private var cutoutRight: Int = 0
    private var cutoutBottom: Int = 0

    /** 手机拖动松手：从圆球位置起播 */
    var onSeekCommitted: ((Long) -> Unit)? = null

    /** 进度模式被闲置看门狗或浮层收起取消：通知播放页同步清掉按键态 */
    var onSeekCanceled: (() -> Unit)? = null

    /** 手机端左上角「☰ 频道名」被点击：打开选台侧边栏 */
    var onOpenDrawerTapped: (() -> Unit)? = null

    /** 手机端顶部画质标签被点击：直接打开侧边栏「设置」页 */
    var onOpenSettingsTapped: (() -> Unit)? = null

    /** 手机端顶部「● 回看中」标签被点击：直接打开右侧节目单面板 */
    var onOpenCatchupTapped: (() -> Unit)? = null

    /** 回看时右下角「回到直播」（手机可点；电视是安静的按键提示） */
    var onLivePillTapped: (() -> Unit)? = null

    /** 浮层停靠在哪一侧：左侧选台栏展开时靠右，右侧节目单展开时靠左 */
    enum class DockEdge { LEFT, RIGHT }

    private var dockedEdge: DockEdge = DockEdge.LEFT
    private var dockedInset: Int = 0
    private var docked: Boolean = false
    /** 停靠态缩小视频相对舞台左右缘的精确内边距（-1 = 未提供，回退基础舞台边距） */
    private var dockedVideoLeftPadPx: Int = -1
    private var dockedVideoRightPadPx: Int = -1

    /** 左滑收起正在跟手拖动：这期间别让首帧之类的回调把浮层拉回停靠位 */
    private var dockDragging: Boolean = false

    /** 侧边栏展开时浮层滑向停靠位；和画面过渡用同一条 200 ms 曲线 */
    private var dockAnimator: ValueAnimator? = null

    /** 停靠程度：0 = 完全停靠（紧凑字号、没有遮罩），1 = 全屏铺满。停靠和归位时逐帧插值 */
    private var dockFraction: Float = 1f

    /** 停靠进度决定的那层遮罩的不透明度（0 ~ 255）；实际绘制还要再乘 [infoAlpha] */
    private var dockScrimAlpha: Int = 255

    /**
     * 顶部文字条、底部节目块和顶部遮罩的不透明度。
     * 平常是 1；开了常显时钟后浮层收起时它淡到 0，只留右上角那个时钟，时钟的样式和位置始终不变。
     */
    private var infoAlpha: Float = 1f
    private var infoAnimator: ValueAnimator? = null
    private var statusPulse: ObjectAnimator? = null

    private val barSlidePx: Float = context.dp(Spacing.MOTION_PANEL_PARALLAX).toFloat()
    private val speedGapPx: Int = context.dp(
        if (isTvDevice) Spacing.RIGHT_HEADER_SPEED_GAP_TV else Spacing.RIGHT_HEADER_SPEED_GAP_PHONE,
    )
    private val speedMeter = NetSpeedMeter()
    private val speedSupported: Boolean = speedMeter.isSupported()

    /**
     * 顶栏右上角时钟与网速的三档显示策略：
     * - `OFF`：浮层与全屏都不显示且停采样/停计时；
     * - `OVERLAY`：仅在浮层或面板展开时显示；
     * - `ALWAYS`：浮层收起后只淡掉文字条和遮罩，右上角对应项继续以 85% 半透留驻。
     */
    private var clockMode: ClockMode = ClockMode.OVERLAY
    private var speedMode: NetSpeedMode = NetSpeedMode.OFF
    private val clockEnabled: Boolean
        get() = clockMode != ClockMode.OFF
    private val clockPersistent: Boolean
        get() = clockMode == ClockMode.ALWAYS
    private val speedEnabled: Boolean
        get() = speedSupported && speedMode != NetSpeedMode.OFF
    private val speedPersistent: Boolean
        get() = speedSupported && speedMode == NetSpeedMode.ALWAYS
    private val hasPersistentHeader: Boolean
        get() = clockPersistent || speedPersistent
    private val clockTickRunnable = Runnable {
        renderClock()
        scheduleMinuteClock()
    }
    private val speedTickRunnable = object : Runnable {
        override fun run() {
            if (!shouldSampleSpeed()) return
            renderSpeed()
            handler.postDelayed(this, speedMeter.nextDelayMs())
        }
    }

    var isShown: Boolean = false
        private set

    val view: View
        get() = root

    init {
        // ---- 顶部柔和羽化遮罩：左上「[☰] 频道名 + 画质标签 + 状态标签」，右上「时钟」 ----
        val menuIcon = if (isTvDevice) null else MenuIconView(context)
        menuIconView = menuIcon
        val channelTriggerMinHeight = maxOf(
            channelNameView.minimumHeight,
            if (menuIcon != null) context.dp(MENU_ICON_H_DP) else 0,
        )
        channelTrigger = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isBaselineAligned = false
            minimumHeight = channelTriggerMinHeight
            isFocusable = false
            clipChildren = false
            if (menuIcon != null) {
                isClickable = true
                attachTouchPressScale(0.95f)
                setOnClickListener {
                    if (!canHandleTopTap()) return@setOnClickListener
                    menuIcon.play()
                    onOpenDrawerTapped?.invoke()
                }
                addView(
                    menuIcon,
                    LinearLayout.LayoutParams(
                        context.dp(MENU_ICON_W_DP),
                        context.dp(MENU_ICON_H_DP),
                    ).apply {
                        marginEnd = context.dp(Spacing.CHANNEL_TRIGGER_ICON_GAP)
                    },
                )
            }
            addView(
                channelNameView,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ),
            )
        }
        if (!isTvDevice) {
            qualityBadgeView.isClickable = true
            qualityBadgeView.attachTouchPressScale(0.94f)
            qualityBadgeView.setOnClickListener {
                if (!canHandleTopTap()) return@setOnClickListener
                onOpenSettingsTapped?.invoke()
            }
            statusBadgeView.isClickable = true
            statusBadgeView.attachTouchPressScale(0.94f)
            statusBadgeView.setOnClickListener {
                if (!canHandleTopTap() || !loadingHint.isNullOrEmpty()) return@setOnClickListener
                if (catchup == null && !canShowPhoneGuideBadge()) return@setOnClickListener
                onOpenCatchupTapped?.invoke()
            }
        }
        // topBar 先量完右侧 clockView 再把剩余宽度交给 leftHeader.onMeasure，单遍同步约束 channelNameView.maxWidth，
        // 消除停靠/归位过渡期每帧二次 measure+layout
        leftHeader = object : LinearLayout(context) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val avail = MeasureSpec.getSize(widthMeasureSpec)
                if (MeasureSpec.getMode(widthMeasureSpec) != MeasureSpec.UNSPECIFIED && avail > 0) {
                    var reserved = if (menuIconView?.visibility == View.VISIBLE) {
                        context.dp(MENU_ICON_W_DP + Spacing.CHANNEL_TRIGGER_ICON_GAP)
                    } else {
                        0
                    }
                    if (qualityBadgeView.visibility == View.VISIBLE) {
                        measureChildWithMargins(qualityBadgeView, widthMeasureSpec, 0, heightMeasureSpec, 0)
                        reserved += qualityBadgeView.measuredWidth + context.dp(Spacing.CHANNEL_TO_BADGES_GAP)
                    }
                    if (statusBadgeView.visibility == View.VISIBLE) {
                        measureChildWithMargins(statusBadgeView, widthMeasureSpec, 0, heightMeasureSpec, 0)
                        reserved += statusBadgeView.measuredWidth + context.dp(Spacing.BADGE_SIBLING_GAP)
                    }
                    val cap = computeTitleMaxWidth(avail, reserved, context.dp(MIN_TITLE_WIDTH_DP))
                    if (channelNameView.maxWidth != cap) channelNameView.maxWidth = cap
                }
                super.onMeasure(widthMeasureSpec, heightMeasureSpec)
            }
        }.apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isBaselineAligned = false
            clipChildren = false
            val badgeHeight = context.dp(badgeHeightDp)
            addView(
                channelTrigger,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ),
            )
            addView(
                qualityBadgeView,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    badgeHeight,
                ).apply {
                    marginStart = context.dp(Spacing.CHANNEL_TO_BADGES_GAP)
                },
            )
            addView(
                statusBadgeView,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    badgeHeight,
                ).apply {
                    marginStart = context.dp(Spacing.BADGE_SIBLING_GAP)
                },
            )
        }

        // 无外框极简双行叠排网速（上行在上、下行在下，右对齐数值 + 右侧固定列细巧实心三角 ▲/▼），
        // 纵向与时钟字面严格居中，预留常规带宽防速率每秒跳动时左右晃动
        speedView = NetSpeedView(
            context = context,
            clockSp = clockTextSp,
            speedSp = if (isTvDevice) TV_SPEED_TEXT_SP else PHONE_SPEED_TEXT_SP,
            rowGapDp = if (isTvDevice) TV_SPEED_ROW_GAP_DP else PHONE_SPEED_ROW_GAP_DP,
        ).apply {
            visibility = View.GONE
        }

        clockView = OutlinedClockTextView(context, clockTextSp).apply {
            addOnLayoutChangeListener { _, left, _, right, _, oldLeft, _, oldRight, _ ->
                if (right - left != oldRight - oldLeft &&
                    speedPersistent &&
                    clockMode == ClockMode.OVERLAY &&
                    infoAlpha < 1f
                ) {
                    applyInfoAlpha(infoAlpha)
                }
            }
        }
        headerDividerView = HeaderDividerView(
            context = context,
            viewHeightPx = speedView.fixedHeightPx,
            clockInkTopPx = speedView.clockInkTopPx,
            clockInkBottomPx = speedView.clockInkBottomPx,
        ).apply {
            visibility = View.GONE
        }
        val dividerMargins = computeHeaderDividerMargins(
            totalGapPx = speedGapPx,
            dividerWidthPx = HEADER_DIVIDER_WIDTH_PX,
            speedOutlinePadPx = speedView.outlinePadPx,
            clockOutlinePadPx = clockView.outlinePadPx,
        )
        dividerMarginStartPx = dividerMargins.startPx
        dividerMarginEndPx = dividerMargins.endPx
        // 锁定顶栏左区（无纵内边距且常驻可见）的统一最小行高，防止纯英文台名（如 CCTV1/CGTN）
        // 与中英/中文台名（如 CGTN 法语频道/北京卫视）或右侧时钟网速显隐切换时整行纵向跳动
        leftHeader.minimumHeight = maxOf(
            channelTriggerMinHeight,
            context.dp(badgeHeightDp),
            speedView.fixedHeightPx,
            clockView.cjkSingleLineHeight(),
        )

        rightHeader = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isBaselineAligned = false
            clipChildren = false
            addView(
                speedView,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ),
            )
            addView(
                headerDividerView,
                LinearLayout.LayoutParams(
                    HEADER_DIVIDER_WIDTH_PX,
                    speedView.fixedHeightPx,
                ).apply {
                    marginStart = dividerMarginStartPx
                    marginEnd = dividerMarginEndPx
                },
            )
            addView(
                clockView,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply {
                    marginEnd = -clockView.outlinePadPx
                },
            )
        }

        topBar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isBaselineAligned = false
            clipChildren = false
            background = topScrim
            addView(
                leftHeader,
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
            )
            addView(
                rightHeader,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply {
                    marginStart = context.dp(Spacing.HEADER_REGIONS_GAP)
                },
            )
        }

        // 手机端全屏顶栏「☰ 频道名 / 画质 / 节目单」视觉高 22~25dp，挂多目标 TouchDelegate 扩到 ~48dp 触控区
        if (!isTvDevice) {
            val topDelegate = MultiTouchDelegate(topBar, arrayOf(channelTrigger, qualityBadgeView, statusBadgeView))
            topBar.touchDelegate = topDelegate
            val topExpandH = context.dp(Spacing.TOP_TOUCH_EXPAND_H)
            val topExpandV = context.dp(Spacing.TOP_TOUCH_EXPAND_V)
            topBar.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
                fun sync(slot: Int, target: View) {
                    if (target.visibility != View.VISIBLE || target.width <= 0 || target.height <= 0) {
                        topDelegate.clearSlot(slot)
                        return
                    }
                    val l = leftHeader.left + target.left
                    val t = leftHeader.top + target.top
                    topDelegate.updateSlot(
                        slot,
                        l - topExpandH,
                        t - topExpandV,
                        l + target.width + topExpandH,
                        t + target.height + topExpandV,
                    )
                }
                sync(0, channelTrigger)
                sync(1, qualityBadgeView)
                sync(2, statusBadgeView)
            }
        }

        // ---- 底部柔和羽化遮罩：当前节目 + 起止时间、进度条、下一档 ----
        programTitleView = context.singleLineText(programTextSp, FULLSCREEN_PRIMARY, ellipsizeEnd = true).apply {
            setShadowLayer(SHADOW_RADIUS, 0f, SHADOW_DY, SHADOW_COLOR)
            lockCjkSingleLineMinHeight()
        }

        programTimeView = context.singleLineText(timeTextSp, FULLSCREEN_SECONDARY).apply {
            fontFeatureSettings = "tnum"
            // 纯数字时间段无下伸部，微调 +1dp 视觉下沉与左侧中文节目名光学居中齐平
            translationY = context.dpF(1f)
            setShadowLayer(SHADOW_RADIUS, 0f, SHADOW_DY, SHADOW_COLOR)
        }

        programRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            // 显式关闭基线对齐并按设备真实 CJK 行高锁定最小高度，防止纯英文/数字与中文节目名切换时行高和纵向对齐跳动
            isBaselineAligned = false
            minimumHeight = maxOf(programTitleView.minimumHeight, programTimeView.cjkSingleLineHeight())
            addView(
                programTitleView,
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
            )
            addView(
                programTimeView,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply {
                    marginStart = context.dp(Spacing.HEADER_REGIONS_GAP)
                },
            )
        }

        progressBar = ProgramProgressBar(context).apply {
            // 圆球/进度条要接得住拖动（点击性同时让它进触摸命中测试）
            isClickable = true
            isFocusable = false
            setOnTouchListener { v, ev -> handleBarTouch(v, ev) }
        }

        seekLabelView = context.singleLineText(nextTextSp, FULLSCREEN_SECONDARY, ellipsizeEnd = true).apply {
            fontFeatureSettings = "tnum"
            setShadowLayer(SHADOW_RADIUS, 0f, SHADOW_DY, SHADOW_COLOR)
            lockCjkSingleLineMinHeight()
            visibility = View.GONE
        }

        liveActionView = context.singleLineText(
            if (isTvDevice) LIVE_HINT_TV_SP else badgeTextSp,
            if (isTvDevice) FULLSCREEN_MUTED else OklchTheme.palette.badgeFullText,
        ).apply {
            text = if (isTvDevice) formatTvHintArrows(LIVE_HINT_TV) else LIVE_ACTION_TOUCH
            gravity = Gravity.CENTER
            isFocusable = false
            visibility = View.GONE
            if (isTvDevice) {
                setShadowLayer(SHADOW_RADIUS, 0f, SHADOW_DY, SHADOW_COLOR)
            } else {
                // 手机端采用与顶部画质/回看标签统一的胶囊圆角描边样式，任何亮暗画面都清晰可点
                setPadding(context.dp(Spacing.BADGE_H_PAD), 0, context.dp(Spacing.BADGE_H_PAD), 0)
                background = liveActionBackground
                isClickable = true
                attachTouchPressScale(0.94f)
                setOnClickListener { onLivePillTapped?.invoke() }
            }
        }

        nextProgramView = context.singleLineText(nextTextSp, FULLSCREEN_SECONDARY, ellipsizeEnd = true).apply {
            minLines = 1
            setShadowLayer(SHADOW_RADIUS, 0f, SHADOW_DY, SHADOW_COLOR)
            lockCjkSingleLineMinHeight()
        }

        val subLeftSlot = FrameLayout(context).apply {
            addView(
                nextProgramView,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.CENTER_VERTICAL,
                ),
            )
            addView(
                seekLabelView,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.CENTER_VERTICAL,
                ),
            )
        }

        val liveActionMinHeight = maxOf(context.dp(subRowMinHeightDp), liveActionView.cjkSingleLineHeight())
        val subRowHeight = maxOf(liveActionMinHeight, nextProgramView.minimumHeight)
        subBarSlot = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isBaselineAligned = false
            minimumHeight = subRowHeight
            clipChildren = false
            addView(
                subLeftSlot,
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
            )
            addView(
                liveActionView,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    if (isTvDevice) ViewGroup.LayoutParams.WRAP_CONTENT else liveActionMinHeight,
                ).apply {
                    marginStart = context.dp(Spacing.HEADER_REGIONS_GAP)
                },
            )
        }

        bottomBar = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = bottomScrim
            // 圆球与进度条触控热区需要完整保留，不裁剪子视图
            clipChildren = false
            addView(
                programRow,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ),
            )
            // 进度条视图保持 36dp 真实触控高度（4dp 细条居中绘制，上下各 16dp），用负边距精确还原 4dp / 4dp 紧凑间距；
            // 避免用 TouchDelegate 扩大滑条热区——AOSP TouchDelegate 会把热区内的 event.x 改写为中点坐标导致无法拖动
            addView(
                progressBar,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    context.dp(Spacing.PROGRESS_TOUCH_HEIGHT),
                ).apply {
                    topMargin = context.dp(PROGRESS_TOP_MARGIN_DP)
                },
            )
            addView(
                subBarSlot,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply {
                    topMargin = context.dp(SUB_BAR_TOP_MARGIN_DP)
                },
            )
            visibility = View.GONE
        }

        // 手机上「回到直播」自身仅 22dp 高；把 TouchDelegate 挂在带上下/右侧内边距的 bottomBar 上，
        // 才能真正向外扩出 ~44dp 点击热区（挂在 22dp 同高的 subBarSlot 上超出边界的区域收不到事件）
        if (!isTvDevice) {
            var lastLiveL = Int.MIN_VALUE
            var lastLiveT = Int.MIN_VALUE
            var lastLiveR = Int.MIN_VALUE
            var lastLiveB = Int.MIN_VALUE
            bottomBar.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
                val l = subBarSlot.left + liveActionView.left
                val t = subBarSlot.top + liveActionView.top
                val r = subBarSlot.left + liveActionView.right
                val b = subBarSlot.top + liveActionView.bottom
                val visible = liveActionView.visibility == View.VISIBLE && r > l
                val hasDelegate = bottomBar.touchDelegate != null
                if (visible == hasDelegate && l == lastLiveL && t == lastLiveT && r == lastLiveR && b == lastLiveB) {
                    return@addOnLayoutChangeListener
                }
                lastLiveL = l
                lastLiveT = t
                lastLiveR = r
                lastLiveB = b
                if (visible) {
                    val hPad = context.dp(Spacing.LIVE_TOUCH_EXPAND_H)
                    // 仅向下/左右扩出热区，上方保持 0dp 避让进度条 36dp 触控区，防止误触拖进度条
                    val vPadBottom = context.dp(Spacing.LIVE_TOUCH_EXPAND_BOTTOM)
                    bottomBar.touchDelegate = TouchDelegate(
                        Rect(l - hPad, t, r + hPad, b + vPadBottom),
                        liveActionView,
                    )
                } else {
                    bottomBar.touchDelegate = null
                }
            }
        }

        root.addView(
            topBar,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP,
            ),
        )
        root.addView(
            bottomBar,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM,
            ),
        )
        syncRightHeaderViews()
        applyLayoutDensity(1f)
    }

    private fun canShowPhoneGuideBadge(): Boolean =
        !isTvDevice &&
            loadingHint.isNullOrEmpty() &&
            catchup == null &&
            currentChannel?.let { CatchupPolicy.canCatchup(it.pid) } == true

    /** 隐藏态、停靠态或慢换台加载提示期关闭顶栏/底栏按钮的 clickable，避免透明或非交互控件吞掉点击手势 */
    private fun updateTouchInteractivity() {
        if (isTvDevice) return
        val topInteractive = infoAlpha >= 0.5f && dockFraction >= 0.5f
        channelTrigger.isClickable = topInteractive
        qualityBadgeView.isClickable = topInteractive
        statusBadgeView.isClickable = topInteractive &&
            loadingHint.isNullOrEmpty() &&
            (catchup != null || canShowPhoneGuideBadge())
        val liveInteractive = dockedEdge != DockEdge.RIGHT || dockFraction >= 0.5f
        liveActionView.isClickable = infoAlpha >= 0.5f && liveInteractive
    }

    /** 手机全屏浮层顶栏控件是否可响应点击（收起态与停靠预览态不抢点） */
    private fun canHandleTopTap(): Boolean =
        isShown && !docked && (!hasPersistentHeader || infoAlpha >= 0.5f)

    /**
     * 展示浮层。
     * @param durationMs > 0 时到点自动淡出；<= 0 时常驻（例如慢换台或与侧边栏联动期间）。
     */
    fun show(
        channel: Channel,
        qualityLabel: String = qualityName,
        loading: String? = null,
        durationMs: Long = DEFAULT_DURATION_MS,
    ) {
        currentChannel = channel
        qualityName = qualityLabel
        loadingHint = loading
        if (!docked && dockAnimator?.isRunning != true) applyDockingLayout()
        render()
        if (docked && !hasRoomWhenDocked()) {
            hide(immediate = true)
            return
        }
        reveal()
        scheduleAutoHide(durationMs)
    }

    fun setCutoutInsets(left: Int, top: Int, right: Int, bottom: Int) {
        if (left == cutoutLeft && top == cutoutTop && right == cutoutRight && bottom == cutoutBottom) return
        cutoutLeft = left
        cutoutTop = top
        cutoutRight = right
        cutoutBottom = bottom
        applyLayoutDensity(dockFraction)
    }

    /**
     * 设置里的「时间显示」：关闭 / 显示（仅浮层）/ 常显（浮层收起后右上角时钟继续留着）。
     *
     * 时钟还是浮层自己那一个（同一个视图、同样的字号和位置，停靠时照样跟着缩小挪位），
     * 所以不会出现两只钟，浮层收放时也不会有跳一下的问题。
     */
    fun setClockMode(mode: ClockMode) {
        if (mode == clockMode) return
        syncHeaderModes(clock = mode, speed = speedMode)
    }

    /** 设置里的「网速显示」：关闭（不显示不采样）/ 显示（仅浮层）/ 常显（浮层收起后留驻右上角） */
    fun setNetSpeedMode(mode: NetSpeedMode) {
        if (mode == speedMode) return
        syncHeaderModes(clock = clockMode, speed = mode)
    }

    /** 退出画中画等从整层隐藏回到全屏时，恢复仍处于开启状态的常显时钟或常显网速 */
    fun restorePersistentHeaderIfNeeded() {
        if (!hasPersistentHeader || isShown || root.visibility == View.VISIBLE) return
        syncHeaderModes(clock = clockMode, speed = speedMode)
    }

    private fun syncRightHeaderViews() {
        val showClock = clockEnabled
        val showSpeed = speedEnabled
        clockView.visibility = if (showClock) View.VISIBLE else View.GONE
        speedView.visibility = if (showSpeed) View.VISIBLE else View.GONE
        headerDividerView.visibility = computeHeaderDividerVisibility(
            speedVisible = showSpeed,
            clockVisible = showClock,
        )
        (speedView.layoutParams as? LinearLayout.LayoutParams)?.let { lp ->
            val marginEnd = if (showClock) 0 else -speedView.outlinePadPx
            if (lp.marginEnd != marginEnd) {
                lp.marginEnd = marginEnd
                speedView.layoutParams = lp
            }
        }
        rightHeader.visibility = if (showClock || showSpeed) View.VISIBLE else View.GONE
    }

    private fun resetBarTranslations() {
        topBar.animate().cancel()
        bottomBar.animate().cancel()
        topBar.translationY = 0f
        leftHeader.translationY = 0f
        bottomBar.translationY = 0f
        clockView.translationY = 0f
        headerDividerView.translationY = 0f
        speedView.translationY = 0f
        speedView.translationX = 0f
    }

    private fun syncHeaderModes(clock: ClockMode, speed: NetSpeedMode) {
        cancelInfoAnimation()
        // 切换显示模式前先把旧的位移/滑出动画全部归零，避免 topBar/leftHeader/bottomBar 停在 ±barSlidePx 位置
        resetBarTranslations()
        clockMode = clock
        speedMode = speed
        syncRightHeaderViews()
        if (hasPersistentHeader) {
            if (clockEnabled) renderClock()
            if (!clockPersistent) handler.removeCallbacks(clockTickRunnable)
            root.animate().cancel()
            root.visibility = View.VISIBLE
            root.alpha = 1f
            if (isShown) {
                applyInfoAlpha(1f)
                if (speedEnabled) startSpeedSampling() else stopSpeedSampling(resetBaseline = true)
            } else {
                // 浮层此刻是收起的：只把开了常显的右上角项亮出来，别的保持隐藏
                applyInfoAlpha(0f)
                if (clockPersistent) scheduleMinuteClock()
                if (speedPersistent) startSpeedSampling() else stopSpeedSampling(resetBaseline = !speedEnabled)
            }
        } else {
            handler.removeCallbacks(clockTickRunnable)
            if (isShown && speedEnabled) {
                startSpeedSampling()
            } else {
                stopSpeedSampling(resetBaseline = !speedEnabled)
            }
            if (isShown && clockEnabled) renderClock()
            // 关掉常显时浮层还开着的话，文字条可能正淡到一半：直接补满，别停在半透明
            applyInfoAlpha(1f)
            if (!isShown) {
                root.animate().cancel()
                root.alpha = 0f
                root.visibility = View.GONE
            }
        }
    }

    /** 仅更新当前画质标签；若浮层正在显示，立刻刷新 */
    fun updateQuality(qualityLabel: String) {
        qualityName = qualityLabel
        if (isShown) render()
    }

    /** 慢换台提示：在频道名旁挂一个柔和的加载胶囊并暂不自动收起 */
    fun showLoading(channel: Channel, hint: String) {
        show(channel, qualityLabel = qualityName, loading = hint, durationMs = 0L)
    }

    /**
     * 进入回看：底部节目块换成这档节目（进度条按播放位置走，不按服务器时间），
     * 频道名旁常驻一个「回看」胶囊。`durationSec <= 0`（外部 intent 只带 playbacktime、
     * 节目名还没查到）时只挂胶囊，不摆节目块。
     */
    fun setCatchupSession(
        title: String,
        startAt: Long,
        durationSec: Long,
        positionSec: () -> Long,
    ) {
        catchup = CatchupSession(title, startAt, durationSec, positionSec)
        if (isShown) render()
    }

    /** 回看结束（追上直播 / 手动回到直播 / 换台）：浮层回到普通直播的样子 */
    fun clearCatchupSession() {
        if (catchup == null) return
        catchup = null
        // 回看会话没了，提交 seek 钉着的圆球也就没了参照，一起清
        handler.removeCallbacks(seekPreviewExpiryRunnable)
        progressBar.setSeekPreview(null)
        if (isShown) render()
    }

    // ---------- 回看进度模式（遥控器左右键 / 手机拖动圆球共用一套） ----------

    /** 进度条此刻代表的那档节目；seek 的范围和拖动换算都依据它。节目块没摆出来时返回 null */
    fun displayedProgram(): Program? = displayedProgramCache

    /**
     * 进入进度模式：副行换成目标时刻标签，浮层暂停自动淡出。
     * 可拖范围是这档节目的 [片头, min(节目尾, 现在)]；拉到直播边缘（距直播不足 60 秒）即视为回到正常直播。
     */
    fun beginSeek(targetSec: Long, originSec: Long? = null, animate: Boolean = false) {
        if (!isSeekable) return
        val prog = displayedProgramCache ?: return
        val now = ProgramGuide.nowSec()
        seekStartAtSec = prog.startAt
        seekEndAtSec = seekEndSec(prog, now)
        if (seekEndAtSec <= seekStartAtSec) return
        seekOriginAtSec = (originSec ?: catchup?.positionSec() ?: now).coerceIn(seekStartAtSec, seekEndAtSec)
        seekTzOffsetMs = TimeZone.getDefault().getOffset(seekStartAtSec * 1000L)
        seekSnappedToLive = isNearLiveEdge(seekOriginAtSec, now)
        seekActive = true
        // 移动/拖动期间浮层不能自己淡掉；进度模式也不许无限期挂着，球冻在旧位置太久会被误提交
        handler.removeCallbacks(autoHideRunnable)
        armSeekIdleTimer()
        applySeek(targetSec, animate = animate)
        render()
    }

    /** 移动圆球（遥控器左右键或拖动途中），目标时刻夹在可拖范围里 */
    fun previewSeek(targetSec: Long, animate: Boolean = false) {
        if (!seekActive) return
        armSeekIdleTimer()
        applySeek(targetSec, animate = animate)
    }

    /**
     * 结束进度模式：[committed] 时圆球钉在提交处，盖住旧流还没让位的进度残值，
     * 新流首帧（[dropSeekPreview]）或超时后让位给实际进度；未提交则平滑弹回。
     */
    fun endSeek(committed: Boolean) {
        if (!seekActive) return
        seekActive = false
        handler.removeCallbacks(seekPreviewExpiryRunnable)
        handler.removeCallbacks(seekIdleRunnable)
        if (committed) {
            handler.postDelayed(seekPreviewExpiryRunnable, SEEK_PREVIEW_MAX_MS)
        } else {
            progressBar.setSeekPreview(null, animate = true)
        }
        lastSeekEffectiveSec = Long.MIN_VALUE
        seekSnappedToLive = false
        if (isShown) {
            scheduleAutoHide(MANUAL_DURATION_MS)
            render()
        }
    }

    /**
     * 新流出画或窗口内跳转就位：把钉在提交处的圆球无缝接管为真实进度，不弹回旧位置。
     * 没 seek 提交过时是空操作。
     */
    fun dropSeekPreview() {
        handler.removeCallbacks(seekPreviewExpiryRunnable)
        if (!progressBar.hasSeekPreview) return
        progressBar.finishSeekAtPreview()
        if (isShown) render(animateProgress = false)
    }

    /** 圆球钉在提交处的最长时限：正常起播 0.2~1.3 秒，超时是起播一直不来的兜底 */
    private val seekPreviewExpiryRunnable = Runnable {
        progressBar.setSeekPreview(null)
        if (isShown) render()
    }

    /**
     * 进度模式闲置看门狗：进度模式挂着时浮层不自动淡出，人走开了球就冻在原地，
     * 之后误按确定会跳到几分钟前的位置。60 秒没人动就当取消，浮层再按节奏淡出。
     */
    private val seekIdleRunnable = Runnable {
        val wasSeeking = seekActive
        endSeek(committed = false)
        if (wasSeeking) onSeekCanceled?.invoke()
    }

    private fun armSeekIdleTimer() {
        handler.reschedule(seekIdleRunnable, SEEK_IDLE_TIMEOUT_MS)
    }

    private fun applySeek(targetSec: Long, animate: Boolean = false) {
        val prog = displayedProgramCache ?: return
        val now = ProgramGuide.nowSec()
        seekStartAtSec = prog.startAt
        seekEndAtSec = seekEndSec(prog, now)
        val clamped = targetSec.coerceIn(seekStartAtSec, seekEndAtSec)
        // 快进/拖动进入直播边缘（距直播不足 60 秒）时直接吸附到直播位置，明确提示回到正常直播
        val nearLive = isNearLiveEdge(clamped, now)
        if (nearLive && !seekSnappedToLive) {
            progressBar.pulseLiveSnap()
        }
        seekSnappedToLive = nearLive
        val effective = if (nearLive) seekEndAtSec else clamped
        val fraction = ((effective - prog.startAt).toFloat() / prog.durationSec.coerceAtLeast(1L))
            .coerceIn(0f, 1f)
        progressBar.setSeekPreview(fraction, animate = animate)
        if (effective != lastSeekEffectiveSec) {
            lastSeekEffectiveSec = effective
            seekLabelCache = buildSeekLabel(effective, seekOriginAtSec, now)
            seekLabelView.text = seekLabelCache
        }
    }

    /** 圆球位置换算回节目时刻，夹进当前节目自身的可拖范围（不依赖上次 seek 残留的 [seekStartAtSec]） */
    private fun seekTargetForFraction(fraction: Float): Long {
        val prog = displayedProgramCache ?: return seekStartAtSec
        val now = ProgramGuide.nowSec()
        seekStartAtSec = prog.startAt
        seekEndAtSec = seekEndSec(prog, now)
        return resolveSeekTargetForFraction(prog, fraction, now)
    }

    /** 目标时刻标签：到直播边提示「回到直播 · 实时画面」，回看区间显示红字时刻 + 精确相对偏移 */
    private fun buildSeekLabel(targetSec: Long, originSec: Long, nowSec: Long): CharSequence {
        val accentRed = OklchTheme.palette.onDarkMediaBrand
        if (isNearLiveEdge(targetSec, nowSec)) {
            val sb = SpannableStringBuilder("回到直播")
            sb.setSpan(ForegroundColorSpan(accentRed), 0, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            sb.setSpan(StyleSpan(Typeface.BOLD), 0, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            sb.append("  ")
            val textStart = sb.length
            sb.append("实时画面")
            sb.setSpan(ForegroundColorSpan(FULLSCREEN_SECONDARY), textStart, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            return sb
        }
        val sb = SpannableStringBuilder(formatClockWithSeconds(targetSec, seekTzOffsetMs))
        sb.setSpan(ForegroundColorSpan(accentRed), 0, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        sb.setSpan(StyleSpan(Typeface.BOLD), 0, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        val lag = (nowSec - targetSec).coerceAtLeast(0L)
        sb.append("  ")
        val textStart = sb.length
        if (isNearLiveEdge(originSec, nowSec)) {
            sb.append("回退 ").append(formatRelativeDuration(lag))
        } else {
            val delta = targetSec - originSec
            when {
                delta < 0L -> sb.append("快退 ").append(formatRelativeDuration(-delta))
                delta > 0L -> sb.append("快进 ").append(formatRelativeDuration(delta))
                else -> sb.append("当前位置")
            }
            sb.append(" · 落后直播 ").append(formatLagDuration(lag))
        }
        sb.setSpan(ForegroundColorSpan(FULLSCREEN_SECONDARY), textStart, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        return sb
    }

    /**
     * 手机拖动/点选进度条：
     * - 按在圆球附近时立刻放大并保留抓取偏移（随拖动平滑消融），绝不反向突跳；原地轻触松手不误重载；
     * - 点在进度条其他位置时圆球立刻落到指尖、1:1 跟手预览，松手按画面当前显示的目标时刻提交（无抬手偏移）；
     * - 不可回看或停靠/隐藏态直接放行，不拦截全屏手势。
     */
    private fun handleBarTouch(v: View, ev: MotionEvent): Boolean {
        if (!isShown || docked || (hasPersistentHeader && infoAlpha < 0.5f)) return false
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (!isSeekable || v.width <= 0) return false
                val prog = displayedProgramCache ?: return false
                if (prog.durationSec <= 0L) return false
                val now = ProgramGuide.nowSec()
                val maxSec = seekEndSec(prog, now)
                if (maxSec <= prog.startAt) return false
                val originSec = (catchup?.positionSec() ?: now).coerceIn(prog.startAt, maxSec)
                val originFraction = ((originSec - prog.startAt).toFloat() / prog.durationSec).coerceIn(0f, 1f)
                val thumbX = originFraction * v.width.toFloat()
                val grabbedThumb = abs(ev.x - thumbX) <= barThumbGrabSlop
                barTouchDownX = ev.x
                barGrabOffsetX = if (grabbedThumb) thumbX - ev.x else 0f
                barGrabbedThumb = grabbedThumb
                barMoved = !grabbedThumb
                val initialTarget = if (grabbedThumb) {
                    originSec
                } else {
                    seekTargetForFraction((ev.x / v.width.toFloat()).coerceIn(0f, 1f))
                }
                barLastTargetSec = initialTarget
                beginSeek(initialTarget, originSec = originSec, animate = false)
                if (!seekActive) {
                    resetBarTouchState()
                    return false
                }
                barDragging = true
                barAtLiveEdge = isNearLiveEdge(initialTarget, now)
                barAtStart = initialTarget <= seekStartAtSec
                v.parent?.requestDisallowInterceptTouchEvent(true)
                v.hapticTick()
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (!barDragging || v.width <= 0) return true
                val travel = abs(ev.x - barTouchDownX)
                if (!barMoved && travel > barTouchSlop) {
                    barMoved = true
                }
                if (barMoved) {
                    val decay = if (barGrabOffsetX != 0f) {
                        (1f - travel / barGrabDecayPx).coerceIn(0f, 1f)
                    } else {
                        0f
                    }
                    val effectiveX = ev.x + barGrabOffsetX * decay
                    val fraction = (effectiveX / v.width.toFloat()).coerceIn(0f, 1f)
                    val target = seekTargetForFraction(fraction)
                    val now = ProgramGuide.nowSec()
                    val nearLive = isNearLiveEdge(target, now)
                    val atStart = target <= seekStartAtSec
                    val crossedLiveEdge = nearLive != barAtLiveEdge
                    if (crossedLiveEdge) {
                        barAtLiveEdge = nearLive
                        v.hapticTick()
                    } else if (atStart != barAtStart) {
                        barAtStart = atStart
                        if (atStart) v.hapticTick()
                    }
                    barLastTargetSec = target
                    // 正常拖动 1:1 瞬时跟手；仅跨越 60 秒直播吸附边界时走短缓动，避免硬跳
                    previewSeek(target, animate = crossedLiveEdge)
                }
                return true
            }
            MotionEvent.ACTION_UP -> {
                v.parent?.requestDisallowInterceptTouchEvent(false)
                if (barDragging) {
                    val shouldCommit = barMoved || !barGrabbedThumb
                    // 直接提交抬手前屏幕上已瞄准的目标时刻，避免手指离屏瞬间的微小滚动导致回弹偏移
                    val target = barLastTargetSec
                    resetBarTouchState()
                    if (shouldCommit) {
                        // 先结束 seek 态再立刻提交，进度条与圆球钉在松手位置并马上切流
                        endSeek(committed = true)
                        onSeekCommitted?.invoke(target)
                    } else {
                        endSeek(committed = false)
                    }
                }
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                v.parent?.requestDisallowInterceptTouchEvent(false)
                if (barDragging) endSeek(committed = false)
                resetBarTouchState()
                return true
            }
        }
        return true
    }

    private fun resetBarTouchState() {
        barDragging = false
        barGrabOffsetX = 0f
        barGrabbedThumb = false
        barMoved = false
        barAtLiveEdge = false
        barAtStart = false
    }

    /** 清除慢换台状态；若浮层正在显示，刷新并恢复自动隐藏 */
    fun clearLoading(durationMs: Long = DEFAULT_DURATION_MS) {
        if (loadingHint == null) return
        loadingHint = null
        if (isShown) {
            render()
            if (!docked) scheduleAutoHide(durationMs)
        }
    }

    /** 节目单数据更新后刷新显示，不影响计时与可见态 */
    fun refresh() {
        if (isShown) render()
    }

    /** 主题切换后就地刷新徽标、停靠文字、时钟描边与进度条配色，零重建 */
    internal fun applyTheme(palette: ThemePalette) {
        lastBadgeFill = Int.MIN_VALUE
        lastBadgeStroke = Int.MIN_VALUE
        lastBadgeText = Int.MIN_VALUE
        lastBadgeAccent = Int.MIN_VALUE
        lastOverlayShadowColor = Int.MIN_VALUE
        applyLayoutDensity(dockFraction, palette)
        renderStatusBadge()
    }

    /**
     * 与播放页两侧面板联动：左侧选台栏展开时停靠在它右边（[DockEdge.LEFT]），
     * 右侧节目单展开时停靠在它左边（[DockEdge.RIGHT]）；面板收起时滑回全屏位置
     * （和画面一起「归位」），落位后按常驻时长淡出。
     */
    fun setDocked(
        isDocked: Boolean,
        insetPx: Int,
        channel: Channel?,
        edge: DockEdge = DockEdge.LEFT,
    ) {
        if (!isDocked) {
            // 收起面板：浮层跟着画面一起从停靠位滑回全屏位，字号、内边距和遮罩一并在 200 ms 里长回来。
            // 停靠时本来就是隐藏的（没有频道、或没地方停），直接恢复布局收掉，不用白滑一趟。
            val wasDocked = docked
            val morphHome = isShown && wasDocked
            docked = false
            dockedInset = 0
            dockDragging = false
            loadingHint = null
            if (morphHome) {
                // 慢换台的加载胶囊只属于停靠态；收起后清掉加载态，回看态则继续保留「回看中」标签
                renderStatusBadge()
                val animMs = animateDockingLayout(
                    targetInset = 0,
                    targetFraction = 1f,
                    durationMs = Motion.DRAWER_CLOSE_MS,
                )
                // 归位落位后再停 1 秒就淡出：面板里已经看过这些信息，不用再占着画面
                scheduleAutoHide(animMs + HOME_LINGER_MS)
            } else {
                cancelDockAnimation()
                applyDockingLayout()
                hide(immediate = false)
            }
            return
        }
        val wasDocked = docked && dockedInset == insetPx && dockedEdge == edge
        docked = true
        dockedInset = insetPx
        dockedEdge = edge
        if (wasDocked) {
            // 已经在停靠位：过渡途中被再要求一次（首帧回调常落在这段时间里）就不打断；
            // 但用户正跟手滑动时更不能把浮层拽回停靠位
            if (dockAnimator?.isRunning != true && !dockDragging) applyDockingLayout()
        } else {
            // 从全宽切到停靠：和画面收缩一起滑过去，别让浮层在滑动中跳一下
            animateDockingLayout(
                targetInset = insetPx,
                targetFraction = 0f,
                durationMs = Motion.DRAWER_OPEN_MS,
            )
        }
        if (channel != null && hasRoomWhenDocked()) {
            currentChannel = channel
            loadingHint = null
            render()
            reveal()
            scheduleAutoHide(0L)
        } else {
            hide(immediate = true)
        }
    }

    /**
     * 手机从屏幕边缘拉出面板起手：若另一侧留得下停靠浮层，先把内容准备好，
     * 随后的 [setDockDragProgress] 会把它从全屏位连续插值到停靠位。
     */
    fun beginPullDock(insetPx: Int, channel: Channel?, edge: DockEdge) {
        if (channel == null || !hasRoomWhenDocked(insetPx)) return
        dockedInset = insetPx
        dockedEdge = edge
        currentChannel = channel
        loadingHint = null
        docked = true
        dockDragging = true
        cancelDockAnimation()
        setDockLayout(0, 1f)
        render()
        reveal()
        scheduleAutoHide(0L)
    }

    /** 拉出面板没过线、松手退回全屏：浮层滑回全屏位并短暂停留后淡出 */
    fun cancelPullDock() {
        if (!docked) return
        docked = false
        dockedInset = 0
        dockDragging = false
        val animMs = animateDockingLayout(
            targetInset = 0,
            targetFraction = 1f,
            durationMs = Motion.DRAWER_SNAP_BACK_MS,
        )
        scheduleAutoHide(animMs + HOME_LINGER_MS)
    }

    /**
     * 手机跟手开合面板时，浮层跟着手指一起在停靠位与全屏位之间插值（progress 1 = 全屏位）。
     * 拖动期间不逐帧改字号，避免每帧触发文字重排掉帧。
     */
    fun setDockDragProgress(progress: Float) {
        if (!docked || !isShown) return
        val p = progress.coerceIn(0f, 1f)
        dockDragging = true
        cancelDockAnimation()
        setDockLayout((dockedInset * (1f - p)).roundToInt(), p)
    }

    /**
     * 跟手拉出面板并提交后调用：结束拖动态，把浮层跟着面板一起平滑落位到停靠位。
     * 拖动中途的首帧回调不能代替这一步——那时候手指还按着，浮层必须跟着手走。
     */
    fun finishDockDrag() {
        if (!dockDragging) return
        dockDragging = false
        if (!docked) return
        animateDockingLayout(
            targetInset = dockedInset,
            targetFraction = 0f,
            durationMs = Motion.DRAWER_OPEN_MS,
        )
    }

    /** 跟手没到收起线、松手退回：浮层跟着画面一起滑回停靠位 */
    fun cancelDockDrag() {
        dockDragging = false
        if (!docked) return
        animateDockingLayout(
            targetInset = dockedInset,
            targetFraction = 0f,
            durationMs = Motion.DRAWER_SNAP_BACK_MS,
        )
    }

    fun hide(immediate: Boolean = false) {
        handler.removeCallbacks(autoHideRunnable)
        handler.removeCallbacks(tickRunnable)
        // seek 模式跟着浮层一起收：按键状态和界面不能各留半截；
        // 提交后还钉着的圆球预览也一并清掉，别把旧档的球位带到下一次显示
        val wasSeeking = seekActive
        seekActive = false
        seekSnappedToLive = false
        handler.removeCallbacks(seekPreviewExpiryRunnable)
        handler.removeCallbacks(seekIdleRunnable)
        progressBar.setSeekPreview(null)
        if (wasSeeking) onSeekCanceled?.invoke()
        val alreadyHidden = if (hasPersistentHeader) infoAlpha == 0f else root.visibility == View.GONE
        // immediate 是「整层收掉」，常显时钟与网速也要停；不能被上面的 alreadyHidden 提前挡回去
        if (!immediate && !isShown && alreadyHidden) return
        isShown = false
        stopStatusPulse()
        if (immediate) {
            // 页面退后台、停靠位放不下：整层收掉，常显时钟与网速也一起（窗口都看不见了，不留后台计时）
            dockDragging = false
            cancelDockAnimation()
            cancelInfoAnimation()
            progressBar.cancelAnimation()
            handler.removeCallbacks(clockTickRunnable)
            stopSpeedSampling(resetBaseline = true)
            if (!docked) setDockLayout(0, 1f)
            applyInfoAlpha(1f)
            resetBarTranslations()
            root.animate().cancel()
            root.alpha = 0f
            root.visibility = View.GONE
            return
        }
        if (hasPersistentHeader) {
            // 只淡掉文字条和遮罩，右上角开了常显的时钟/网速留着；根布局一直是可见的
            root.animate().cancel()
            topBar.animate().cancel()
            topBar.translationY = 0f
            root.alpha = 1f
            root.visibility = View.VISIBLE
            animateInfoAlpha(0f)
            if (clockPersistent) scheduleMinuteClock() else handler.removeCallbacks(clockTickRunnable)
            if (speedPersistent) startSpeedSampling() else stopSpeedSampling()
        } else {
            stopSpeedSampling()
            animateBars(enter = false)
        }
    }

    fun destroy() {
        handler.removeCallbacksAndMessages(null)
        speedMeter.reset()
        cancelDockAnimation()
        cancelInfoAnimation()
        stopStatusPulse()
        menuIconView?.stopAnimation()
        progressBar.cancelAnimation()
        topBar.animate().cancel()
        bottomBar.animate().cancel()
        root.animate().cancel()
        isShown = false
    }

    private fun reveal() {
        val wasShown = isShown
        isShown = true
        root.animate().cancel()
        if (root.visibility != View.VISIBLE) {
            root.alpha = 0f
            root.visibility = View.VISIBLE
        }
        if (hasPersistentHeader) {
            // 根布局里有常显项，不能再整层淡入；只有从「整层收掉」（退后台、停靠位放不下）回来时才补一次淡入
            topBar.animate().cancel()
            topBar.translationY = 0f
            if (root.alpha < 1f) {
                root.animate()
                    .alpha(1f)
                    .setDuration(Motion.OVERLAY_FADE_IN_MS)
                    .setInterpolator(Motion.FLUID_OUT)
                    .start()
            }
            animateInfoAlpha(1f)
        } else if (!wasShown || root.alpha < 1f || topBar.translationY != 0f || bottomBar.translationY != 0f) {
            leftHeader.translationY = 0f
            clockView.translationY = 0f
            headerDividerView.translationY = 0f
            speedView.translationY = 0f
            speedView.translationX = 0f
            // 仅从完全隐藏态进场时摆到起点；淡出半途切台直接从当前位移顺滑折返，避免瞬间外跳
            if (!wasShown && root.alpha <= 0.01f) {
                topBar.translationY = -barSlidePx
                bottomBar.translationY = barSlidePx
            }
            animateBars(enter = true)
        }
        handler.removeCallbacks(clockTickRunnable)
        handler.reschedule(tickRunnable, TICK_INTERVAL_MS)
        startSpeedSampling()
    }

    private fun animateBars(enter: Boolean) {
        val baseMs = if (enter) Motion.OVERLAY_FADE_IN_MS else Motion.OVERLAY_FADE_OUT_MS
        val remaining = if (enter) 1f - root.alpha else root.alpha
        val durationMs = if (remaining >= 0.99f) baseMs else Motion.scaledDuration(baseMs, remaining.coerceIn(0f, 1f))
        val interpolator = if (enter) Motion.FLUID_OUT else Motion.FLUID_IN_OUT
        root.animate().cancel()
        topBar.animate().cancel()
        bottomBar.animate().cancel()
        topBar.animate()
            .translationY(if (enter) 0f else -barSlidePx)
            .setDuration(durationMs)
            .setInterpolator(interpolator)
            .start()
        bottomBar.animate()
            .translationY(if (enter) 0f else barSlidePx)
            .setDuration(durationMs)
            .setInterpolator(interpolator)
            .start()
        root.animate()
            .alpha(if (enter) 1f else 0f)
            .setDuration(durationMs)
            .setInterpolator(interpolator)
            .withEndAction(
                if (enter) {
                    null
                } else {
                    Runnable {
                        if (!isShown) {
                            root.visibility = View.GONE
                            topBar.translationY = 0f
                            bottomBar.translationY = 0f
                        }
                    }
                },
            )
            .start()
    }

    private fun scheduleAutoHide(durationMs: Long) {
        if (durationMs > 0L) {
            handler.reschedule(autoHideRunnable, durationMs)
        } else {
            handler.removeCallbacks(autoHideRunnable)
        }
    }

    /** 顶部/底部文字和遮罩的不透明度；常显时钟/网速在浮层收起后平滑降至 85% 融入画面 */
    private fun applyInfoAlpha(alpha: Float) {
        infoAlpha = alpha
        leftHeader.alpha = alpha
        bottomBar.alpha = alpha
        val dividerEnabled = clockEnabled && speedEnabled
        val dividerPersistent = clockPersistent && speedPersistent
        if (clockEnabled) {
            clockView.alpha = computeRightHeaderAlpha(clockPersistent, docked, alpha)
        }
        if (speedEnabled) {
            speedView.alpha = computeRightHeaderAlpha(speedPersistent, docked, alpha)
        }
        if (dividerEnabled) {
            headerDividerView.alpha = computeHeaderDividerAlpha(
                clockPersistent = clockPersistent,
                speedPersistent = speedPersistent,
                docked = docked,
                infoAlpha = alpha,
            )
        }
        updateTouchInteractivity()
        if (hasPersistentHeader) {
            val shift = barSlidePx * (1f - alpha)
            leftHeader.translationY = -shift
            bottomBar.translationY = shift
            clockView.translationY = if (clockPersistent) 0f else -shift
            headerDividerView.translationY = if (dividerEnabled && !dividerPersistent) -shift else 0f
            if (speedEnabled) {
                speedView.translationY = if (speedPersistent) 0f else -shift
                // 仅开网速常显且时间处于「显示」档时，浮层淡出过程把网速平滑滑到最右上角时钟位，不悬空留白；
                // 时间关闭时网速本身已贴右缘，时间常显时两者并排留驻，均无需横向位移
                speedView.translationX = if (speedPersistent && clockMode == ClockMode.OVERLAY) {
                    computeSpeedSlideRightPx(
                        clockWidthPx = clockView.width,
                        dividerWidthPx = HEADER_DIVIDER_WIDTH_PX,
                        dividerMarginStartPx = dividerMarginStartPx,
                        dividerMarginEndPx = dividerMarginEndPx,
                        speedOutlinePadPx = speedView.outlinePadPx,
                        clockOutlinePadPx = clockView.outlinePadPx,
                        infoAlpha = alpha,
                    )
                } else {
                    0f
                }
            } else {
                speedView.translationY = 0f
                speedView.translationX = 0f
            }
        } else {
            leftHeader.translationY = 0f
            clockView.translationY = 0f
            headerDividerView.translationY = 0f
            speedView.translationY = 0f
            speedView.translationX = 0f
        }
        if (topBar.background === topScrim) {
            topScrim.alpha = (dockScrimAlpha * alpha).roundToInt()
        }
        if (bottomBar.background === bottomScrim) {
            bottomScrim.alpha = (dockScrimAlpha * alpha).roundToInt()
        }
    }

    private fun animateInfoAlpha(target: Float) {
        cancelInfoAnimation()
        if (infoAlpha == target) {
            applyInfoAlpha(target)
            return
        }
        val from = infoAlpha
        val entering = target > from
        infoAnimator = Motion.startFractionAnimator(
            durationMs = if (entering) Motion.OVERLAY_FADE_IN_MS else Motion.OVERLAY_FADE_OUT_MS,
            interpolator = if (entering) Motion.FLUID_OUT else Motion.FLUID_IN_OUT,
            onFraction = { f -> applyInfoAlpha(from + (target - from) * f) },
        )
    }

    private fun cancelInfoAnimation() {
        infoAnimator?.cancel()
        infoAnimator = null
    }

    /** 浮层收起后每分钟整点对一次表（用服务器时间），不用一直跑 15 秒的整层刷新 */
    private fun scheduleMinuteClock() {
        if (!clockPersistent) {
            handler.removeCallbacks(clockTickRunnable)
            return
        }
        val nowSec = ProgramGuide.nowSec()
        val toNextMinute = MINUTE_MS - nowSec * 1000L % MINUTE_MS + CLOCK_TICK_SLACK_MS
        handler.reschedule(clockTickRunnable, toNextMinute)
    }

    private fun hasRoomWhenDocked(insetPx: Int = dockedInset): Boolean {
        val containerWidth = (root.parent as? View)?.width?.takeIf { it > 0 }
            ?: context.resources.displayMetrics.widthPixels
        return containerWidth - insetPx >= context.dp(MIN_DOCKED_WIDTH_DP)
    }

    private fun applyDockingLayout() {
        cancelDockAnimation()
        setDockLayout(if (docked) dockedInset else 0, if (docked) 0f else 1f)
    }

    /**
     * 停靠和归位共用：左边距和停靠程度（内边距、遮罩、胶囊底色）一起按同一条丝滑曲线走；
     * 停靠与全屏保持统一字号，过渡期间不改字号、零闪烁零重排。
     */
    private fun animateDockingLayout(
        targetInset: Int,
        targetFraction: Float,
        durationMs: Long,
    ): Long {
        cancelDockAnimation()
        val lp = root.layoutParams as? FrameLayout.LayoutParams ?: return 0L
        val startInset = when (dockedEdge) {
            DockEdge.LEFT -> lp.leftMargin
            DockEdge.RIGHT -> lp.rightMargin
        }
        val startFraction = dockFraction
        if (startInset == targetInset && startFraction == targetFraction) {
            applyDockingLayout()
            return 0L
        }
        val scaledMs = Motion.scaledDuration(durationMs, abs(targetFraction - startFraction))
        dockAnimator = Motion.startFractionAnimator(
            durationMs = scaledMs,
            interpolator = Motion.FLUID_OUT,
            onFraction = { t ->
                setDockLayout(
                    (startInset + (targetInset - startInset) * t).roundToInt(),
                    startFraction + (targetFraction - startFraction) * t,
                )
            },
            onEnd = { animation ->
                if (dockAnimator === animation) {
                    dockAnimator = null
                    applyDockingLayout()
                }
            },
        )
        return scaledMs
    }

    private fun cancelDockAnimation() {
        val animator = dockAnimator ?: return
        dockAnimator = null
        animator.cancel()
    }

    /** 一处同时改两侧边距和停靠程度：逐帧调用时不会出现位置和内边距各走各的 */
    private fun setDockLayout(insetPx: Int, fraction: Float) {
        val lp = root.layoutParams as? FrameLayout.LayoutParams
        if (lp != null) {
            val left = if (dockedEdge == DockEdge.LEFT) insetPx else 0
            val right = if (dockedEdge == DockEdge.RIGHT) insetPx else 0
            if (lp.leftMargin != left || lp.rightMargin != right) {
                lp.leftMargin = left
                lp.rightMargin = right
                root.layoutParams = lp
            }
        }
        applyLayoutDensity(fraction)
    }

    /**
     * 同步停靠态缩小视频的左右边界，使顶栏频道名/时钟与底栏节目块/进度条在超宽屏或 4:3 画面高度受限时
     * 仍与视频预览左右边缘像素级齐平，同时守住最小停靠可读宽度。
     */
    internal fun setDockedVideoBounds(
        videoRect: PlayerActivity.VideoRect?,
        totalWidthPx: Int,
        panelWidthPx: Int,
        edge: DockEdge,
    ) {
        if (videoRect == null || totalWidthPx <= panelWidthPx) {
            if (dockedVideoLeftPadPx != -1 || dockedVideoRightPadPx != -1) {
                dockedVideoLeftPadPx = -1
                dockedVideoRightPadPx = -1
                if (docked || dockFraction < 1f) applyLayoutDensity(dockFraction)
            }
            return
        }
        val innerPx = context.dp(if (isTvDevice) Spacing.STAGE_DOCKED_INNER_TV else Spacing.STAGE_DOCKED_INNER_PHONE)
        val outerPx = context.dp(if (isTvDevice) Spacing.STAGE_DOCKED_OUTER_TV else Spacing.STAGE_DOCKED_OUTER_PHONE)
        val defaultLeft = if (edge == DockEdge.RIGHT) outerPx + cutoutLeft else innerPx
        val defaultRight = if (edge == DockEdge.RIGHT) innerPx else outerPx + cutoutRight
        val pads = computeDockedHorizontalPads(
            totalWidthPx = totalWidthPx,
            panelWidthPx = panelWidthPx,
            onRight = edge == DockEdge.RIGHT,
            videoLeftPx = videoRect.left,
            videoWidthPx = videoRect.width,
            defaultLeftPadPx = defaultLeft,
            defaultRightPadPx = defaultRight,
            minContentWidthPx = context.dp(MIN_DOCKED_WIDTH_DP),
        )
        if (dockedVideoLeftPadPx == pads.first && dockedVideoRightPadPx == pads.second) return
        dockedVideoLeftPadPx = pads.first
        dockedVideoRightPadPx = pads.second
        if (docked || dockFraction < 1f) applyLayoutDensity(dockFraction)
    }

    /**
     * @param fraction 0 = 停靠（贴右侧、不要遮罩），1 = 全屏铺满；中间值用于停靠和归位的过渡。
     */
    private fun applyLayoutDensity(
        fraction: Float,
        palette: ThemePalette = OklchTheme.palette,
    ) {
        val f = fraction.coerceIn(0f, 1f)
        dockFraction = f
        val fullHDp = if (isTvDevice) Spacing.OVERLAY_FULL_H_TV else Spacing.OVERLAY_FULL_H_PHONE
        val fullVDp = if (isTvDevice) Spacing.OVERLAY_FULL_V_TV else Spacing.OVERLAY_FULL_V_PHONE
        val compactInnerDp = if (isTvDevice) Spacing.STAGE_DOCKED_INNER_TV else Spacing.STAGE_DOCKED_INNER_PHONE
        val compactOuterDp = if (isTvDevice) Spacing.STAGE_DOCKED_OUTER_TV else Spacing.STAGE_DOCKED_OUTER_PHONE
        val compactTopDp = if (isTvDevice) Spacing.OVERLAY_DOCKED_TOP_TV else Spacing.OVERLAY_DOCKED_TOP_PHONE
        val compactBottomDp = if (isTvDevice) {
            Spacing.OVERLAY_DOCKED_BOTTOM_TV
        } else {
            Spacing.OVERLAY_DOCKED_BOTTOM_PHONE
        }
        val compactLeftDp = if (dockedEdge == DockEdge.RIGHT) compactOuterDp else compactInnerDp
        val compactRightDp = if (dockedEdge == DockEdge.RIGHT) compactInnerDp else compactOuterDp
        val dockedPadL = if (dockedVideoLeftPadPx >= 0) {
            dockedVideoLeftPadPx
        } else {
            context.dp(compactLeftDp) + if (dockedEdge == DockEdge.RIGHT) cutoutLeft else 0
        }
        val dockedPadR = if (dockedVideoRightPadPx >= 0) {
            dockedVideoRightPadPx
        } else {
            context.dp(compactRightDp) + if (dockedEdge == DockEdge.LEFT) cutoutRight else 0
        }
        val fullPadL = context.dp(fullHDp) + cutoutLeft
        val fullPadR = context.dp(fullHDp) + cutoutRight
        val padL = (dockedPadL + (fullPadL - dockedPadL) * f).roundToInt()
        val padR = (dockedPadR + (fullPadR - dockedPadR) * f).roundToInt()
        val topPad = lerpDp(compactTopDp, fullVDp, f)
        val topTail = lerpDp(Spacing.OVERLAY_DOCKED_SCRIM_EDGE, Spacing.OVERLAY_SCRIM_TOP_TAIL, f)
        val bottomHead = lerpDp(Spacing.OVERLAY_DOCKED_SCRIM_EDGE, Spacing.OVERLAY_SCRIM_BOTTOM_HEAD, f)
        val bottomPad = lerpDp(compactBottomDp, fullVDp, f)
        // 始终保留遮罩对象只调 alpha，避免停靠/归位首尾帧反复切换 background 造成闪动
        dockScrimAlpha = (f * 255f).roundToInt()
        applyInfoAlpha(infoAlpha)
        val badgeFill = Oklch.lerp(palette.badgeDockedFill, palette.badgeFullFill, f)
        if (badgeFill != lastBadgeFill) {
            lastBadgeFill = badgeFill
            qualityBadgeBackground.setColor(badgeFill)
            statusBadgeBackground.setColor(badgeFill)
            liveActionBackground.setColor(badgeFill)
        }
        val badgeStroke = Oklch.lerp(palette.badgeDockedStroke, palette.badgeFullStroke, f)
        if (badgeStroke != lastBadgeStroke) {
            lastBadgeStroke = badgeStroke
            qualityBadgeBackground.setStroke(1, badgeStroke)
            statusBadgeBackground.setStroke(1, badgeStroke)
            liveActionBackground.setStroke(1, badgeStroke)
        }
        val badgeText = Oklch.lerp(palette.badgeDockedText, palette.badgeFullText, f)
        if (badgeText != lastBadgeText) {
            lastBadgeText = badgeText
            qualityBadgeView.setTextColor(badgeText)
            if (!isTvDevice) liveActionView.setTextColor(badgeText)
            if (loadingHint.isNullOrEmpty()) statusLabelView.setTextColor(badgeText)
        }
        val badgeAccent = palette.brand
        if (badgeAccent != lastBadgeAccent) {
            lastBadgeAccent = badgeAccent
            statusDotBackground.setColor(badgeAccent)
            if (!loadingHint.isNullOrEmpty()) statusLabelView.setTextColor(badgeAccent)
        }
        progressBar.setTrackColor(Oklch.lerp(palette.trackDocked, palette.trackFull, f))
        progressBar.setAccentColors(
            Oklch.lerp(palette.brand, palette.onDarkMediaBrand, f),
            Oklch.lerp(palette.brandGhostDocked, palette.brandGhostFullscreen, f),
        )
        applyDockedTextColors(palette, f)
        // 停靠预览态收起顶部「☰」图标、「节目单」入口胶囊（抽屉已展开）与进度条常驻圆球，保持预览简洁无假按钮
        menuIconView?.let { icon ->
            icon.visibility = if (f >= 0.5f) View.VISIBLE else View.GONE
            icon.alpha = ((f - 0.5f) * 2f).coerceIn(0f, 1f)
        }
        syncPhoneGuideBadgeDockVisibility(f)
        updateLiveActionVisibility()
        progressBar.setIdleThumbVisible(f >= 0.5f)
        val topP = topPad + cutoutTop
        val botP = bottomPad + cutoutBottom
        if (topBar.paddingLeft != padL || topBar.paddingTop != topP ||
            topBar.paddingRight != padR || topBar.paddingBottom != topTail
        ) {
            topBar.setPadding(padL, topP, padR, topTail)
        }
        if (bottomBar.paddingLeft != padL || bottomBar.paddingTop != bottomHead ||
            bottomBar.paddingRight != padR || bottomBar.paddingBottom != botP
        ) {
            bottomBar.setPadding(padL, bottomHead, padR, botP)
        }
    }

    /** 按停靠比例 [f]（0 = 停靠舞台，1 = 全屏视频暗幕）同步过渡文字色、广电描边与阴影 */
    private fun applyDockedTextColors(palette: ThemePalette, f: Float) {
        val shadowAlphaFactor = if (palette.isLight) f else 0.35f + 0.65f * f
        val shadowColor = Oklch.scaleAlpha(SHADOW_COLOR, shadowAlphaFactor)
        val clockOutlineColor = Oklch.scaleAlpha(CLOCK_OUTLINE_COLOR, f)
        val speedOutlineColor = Oklch.scaleAlpha(SPEED_OUTLINE_COLOR, f)
        val primaryColor = Oklch.lerp(palette.textPrimary, FULLSCREEN_PRIMARY, f)
        val secondaryColor = Oklch.lerp(palette.textSecondary, FULLSCREEN_SECONDARY, f)
        val mutedColor = Oklch.lerp(palette.textMuted, FULLSCREEN_MUTED, f)

        if (channelNameView.currentTextColor != primaryColor) channelNameView.setTextColor(primaryColor)
        if (programTitleView.currentTextColor != primaryColor) programTitleView.setTextColor(primaryColor)
        if (programTimeView.currentTextColor != secondaryColor) programTimeView.setTextColor(secondaryColor)
        if (nextProgramView.currentTextColor != secondaryColor) nextProgramView.setTextColor(secondaryColor)
        if (nextTagColorSpan.color != mutedColor) {
            nextTagColorSpan.color = mutedColor
            nextProgramView.invalidate()
        }
        val speedRxColor = Oklch.lerp(palette.textSecondary, FULLSCREEN_SPEED_RX, f)
        val speedTxColor = Oklch.lerp(palette.textMuted, FULLSCREEN_SPEED_TX, f)
        clockView.setColors(primaryColor, clockOutlineColor)
        headerDividerView.setColor(computeHeaderDividerColor(palette, f))
        speedView.setColors(txFill = speedTxColor, rxFill = speedRxColor, outline = speedOutlineColor)
        if (shadowColor != lastOverlayShadowColor) {
            lastOverlayShadowColor = shadowColor
            val radius = if (Color.alpha(shadowColor) > 0) SHADOW_RADIUS else 0f
            channelNameView.setShadowLayer(radius, 0f, SHADOW_DY, shadowColor)
            programTitleView.setShadowLayer(radius, 0f, SHADOW_DY, shadowColor)
            programTimeView.setShadowLayer(radius, 0f, SHADOW_DY, shadowColor)
            nextProgramView.setShadowLayer(radius, 0f, SHADOW_DY, shadowColor)
            if (isTvDevice) liveActionView.setShadowLayer(radius, 0f, SHADOW_DY, shadowColor)
        }
    }

    private fun lerpDp(compact: Int, full: Int, fraction: Float): Int =
        (context.dp(compact) + (context.dp(full) - context.dp(compact)) * fraction).roundToInt()

    private fun render(animateProgress: Boolean = true) {
        val channel = currentChannel ?: return
        val now = ProgramGuide.nowSec()
        val timeZone = TimeZone.getDefault()
        val tzOffsetMs = timeZone.getOffset(now * 1000L)

        if (renderedChannelName != channel.name) {
            renderedChannelName = channel.name
            channelNameView.text = Typography.format(channel.name)
        }
        if (clockEnabled) renderClock(now, tzOffsetMs)

        if (qualityName.isNotEmpty()) {
            if (renderedQualityName != qualityName) {
                renderedQualityName = qualityName
                qualityBadgeView.text = Typography.format(qualityName)
            }
            qualityBadgeView.visibility = View.VISIBLE
        } else {
            renderedQualityName = ""
            qualityBadgeView.visibility = View.GONE
        }

        renderStatusBadge()

        val session = catchup
        val seekAllowed = CatchupPolicy.canSeek(channel.pid)
        val current: Program?
        val next: Program?
        val nowForProgress: Long
        val seekable: Boolean
        if (session != null) {
            // 回看：优先按当前播放时刻在回看节目单里匹配本档和下一档（跨档自动推进），
            // 节目单还没回来时回退到会话自带档位和直播下一档，「下一档」始终保留
            nowForProgress = session.startAt + session.positionSec()
            val guidePrograms = CatchupGuides.guide(channel.pid)?.programs.orEmpty()
            val liveNext = ProgramGuide.next(channel.pid, now)
            val resolved = resolveCatchupPrograms(
                programs = guidePrograms,
                fallbackTitle = session.title,
                fallbackStartAt = session.startAt,
                fallbackDurationSec = session.durationSec,
                playbackSec = nowForProgress,
                liveNowSec = now,
                liveNextFallback = liveNext,
            )
            current = resolved.first
            next = resolved.second
            seekable = seekAllowed && current != null && current.durationSec > 0L
        } else {
            current = ProgramGuide.current(channel.pid, now)
            next = ProgramGuide.next(channel.pid, now)
            if (next == null) ProgramGuide.ensureNextProgram(channel.pid, now)
            nowForProgress = now
            val guide = CatchupGuides.guide(channel.pid)
            seekable = seekAllowed &&
                isLiveProgramSeekable(current, guide?.channelPlayable == true, guide?.programs.orEmpty(), now)
        }
        isSeekable = seekable
        progressBar.setSeekable(seekable)
        renderPrograms(
            current = current,
            next = next,
            nowSec = nowForProgress,
            liveNowSec = now,
            timeZone = timeZone,
            tzOffsetMs = tzOffsetMs,
            allowProgressAnimation = animateProgress,
        )
    }

    private fun renderStatusBadge() {
        val hint = loadingHint
        if (!hint.isNullOrEmpty()) {
            statusDotView.visibility = View.GONE
            statusLabelView.setTextColor(lastBadgeAccent)
            statusLabelView.text = hint
            statusBadgeView.visibility = View.VISIBLE
            startStatusPulse()
        } else if (catchup != null) {
            // 回看标签与画质标签同高、同圆角、同底色，仅靠红点区分状态，常驻不呼吸
            stopStatusPulse()
            statusDotView.visibility = View.VISIBLE
            statusLabelView.setTextColor(lastBadgeText)
            statusLabelView.text = CATCHUP_BADGE_TEXT
            statusBadgeView.visibility = View.VISIBLE
        } else if (canShowPhoneGuideBadge()) {
            // 手机可回看频道直播态复用同一胶囊展示「节目单」入口，进回看后原位切为「● 回看中」；停靠态随「☰」自动淡隐
            stopStatusPulse()
            statusDotView.visibility = View.GONE
            statusLabelView.setTextColor(lastBadgeText)
            statusLabelView.text = GUIDE_BADGE_TEXT
            syncPhoneGuideBadgeDockVisibility(dockFraction)
        } else {
            stopStatusPulse()
            statusBadgeView.visibility = View.GONE
        }
        updateTouchInteractivity()
    }

    private fun syncPhoneGuideBadgeDockVisibility(f: Float) {
        if (!canShowPhoneGuideBadge()) return
        statusBadgeView.visibility = if (f >= 0.5f) View.VISIBLE else View.GONE
        statusBadgeView.alpha = ((f - 0.5f) * 2f).coerceIn(0f, 1f)
    }

    /** 与加载封面红杠同节拍的轻量呼吸，并同步在底部进度条扫过柔光流光 */
    private fun startStatusPulse() {
        progressBar.setLoadingShimmer(true)
        val animator = statusPulse ?: Motion.createAlphaPulse(statusBadgeView, minAlpha = 0.45f)
            .also { statusPulse = it }
        if (!animator.isRunning) {
            statusBadgeView.alpha = 1f
            animator.start()
        }
    }

    private fun stopStatusPulse() {
        progressBar.setLoadingShimmer(false)
        statusPulse?.cancel()
        statusBadgeView.alpha = 1f
    }

    /** 只刷新右上角的时间（服务器校对过的），浮层收起后常显时钟靠它每分钟走一格 */
    private fun renderClock(
        now: Long = ProgramGuide.nowSec(),
        tzOffsetMs: Int = TimeZone.getDefault().getOffset(now * 1000L),
    ) {
        val formatted = formatClock(now, tzOffsetMs)
        if (renderedClockText != formatted) {
            renderedClockText = formatted
            clockView.text = formatted
        }
    }

    private fun shouldSampleSpeed(): Boolean =
        speedEnabled && root.visibility == View.VISIBLE && (isShown || speedPersistent)

    private fun startSpeedSampling() {
        if (!shouldSampleSpeed()) return
        renderSpeed()
        handler.reschedule(speedTickRunnable, speedMeter.nextDelayMs())
    }

    private fun stopSpeedSampling(resetBaseline: Boolean = false) {
        handler.removeCallbacks(speedTickRunnable)
        if (resetBaseline) speedMeter.reset()
    }

    private fun renderSpeed() {
        if (!speedEnabled) return
        if (!speedMeter.sampleRates()) {
            speedView.visibility = View.GONE
            headerDividerView.visibility = View.GONE
            if (!clockEnabled) rightHeader.visibility = View.GONE
            return
        }
        if (rightHeader.visibility != View.VISIBLE) rightHeader.visibility = View.VISIBLE
        if (speedView.visibility != View.VISIBLE) speedView.visibility = View.VISIBLE
        val expectedDividerVis = computeHeaderDividerVisibility(speedVisible = true, clockVisible = clockEnabled)
        if (headerDividerView.visibility != expectedDividerVis) {
            headerDividerView.visibility = expectedDividerVis
        }
        val txText = NetSpeedMeter.formatRate(speedMeter.txBytesPerSec)
        val rxText = NetSpeedMeter.formatRate(speedMeter.rxBytesPerSec)
        if (renderedTxText != txText || renderedRxText != rxText) {
            renderedTxText = txText
            renderedRxText = rxText
            speedView.setSpeeds(txText, rxText)
        }
    }

    private fun renderPrograms(
        current: Program?,
        next: Program?,
        nowSec: Long,
        liveNowSec: Long,
        timeZone: TimeZone,
        tzOffsetMs: Int,
        allowProgressAnimation: Boolean = true,
    ) {
        if (current == null && next == null) {
            bottomBar.visibility = View.GONE
            progressBar.setLiveProgress(null)
            displayedProgramCache = null
            return
        }
        bottomBar.visibility = View.VISIBLE
        (subBarSlot.layoutParams as? LinearLayout.LayoutParams)?.let { lp ->
            val expectedTop = if (current != null) context.dp(SUB_BAR_TOP_MARGIN_DP) else 0
            if (lp.topMargin != expectedTop) {
                lp.topMargin = expectedTop
                subBarSlot.layoutParams = lp
            }
        }

        if (current != null) {
            val animateProgress = allowProgressAnimation &&
                isShown &&
                bottomBar.visibility == View.VISIBLE &&
                progressBar.visibility == View.VISIBLE
            programRow.visibility = View.VISIBLE
            progressBar.visibility = View.VISIBLE
            displayedProgramCache = current
            if (renderedProgramTitle != current.title) {
                renderedProgramTitle = current.title
                programTitleView.text = Typography.format(current.title)
            }
            val timeText = formatTimeRange(current.startAt, current.durationSec, tzOffsetMs)
            if (renderedProgramTime != timeText) {
                renderedProgramTime = timeText
                programTimeView.text = timeText
            }
            val liveFraction = if (
                catchup != null &&
                current.durationSec > 0L &&
                liveNowSec > current.startAt &&
                liveNowSec < current.startAt + current.durationSec
            ) {
                computeProgress(current.startAt, current.durationSec, liveNowSec)
            } else {
                null
            }
            progressBar.setLiveProgress(liveFraction)
            progressBar.setProgress(
                computeProgress(current.startAt, current.durationSec, nowSec),
                animate = animateProgress && !seekActive && !progressBar.hasSeekPreview,
            )
        } else {
            progressBar.cancelAnimation()
            progressBar.setLiveProgress(null)
            programRow.visibility = View.GONE
            progressBar.visibility = View.GONE
            displayedProgramCache = null
            renderedProgramTitle = null
            renderedProgramTime = null
        }

        if (seekActive) {
            // seek 中：左侧换成目标时刻，nextProgramView 保持 INVISIBLE 锁死单行高度，进度条不跳动
            seekLabelView.text = seekLabelCache
            seekLabelView.visibility = View.VISIBLE
            nextProgramView.visibility = View.INVISIBLE
        } else {
            seekLabelView.visibility = View.GONE
            if (next != null) {
                val nextTzOffsetMs = timeZone.getOffset(next.startAt * 1000L)
                val nextClock = formatClock(next.startAt, nextTzOffsetMs)
                val nextKey = "$nextClock|${next.title}"
                if (renderedNextKey != nextKey) {
                    renderedNextKey = nextKey
                    nextProgramView.text = buildNextLabel(nextClock, next.title)
                }
                nextProgramView.visibility = View.VISIBLE
            } else {
                // 没有下一档时占位留白而不 GONE，避免切台/回看切换时进度条上下跳动
                renderedNextKey = null
                nextProgramView.visibility = View.INVISIBLE
            }
        }
        updateLiveActionVisibility()
    }

    /**
     * - 进度模式：电视端原位切换为回看进度操作提示（保持上方节目起止时间静止不动），手机端隐藏以免与拖动标签争宽；
     * - 回看态：手机端右侧节目单展开时隐藏底部重复入口，其余保留「回到直播」；电视端常显回看操作提示；
     * - 直播态：电视全屏非停靠时复用右侧位显示静谧暗灰遥控微提示（零新增 View），随浮层淡出。
     */
    private fun updateLiveActionVisibility() {
        val palette = OklchTheme.palette
        val tvMuted = Oklch.lerp(palette.textMuted, FULLSCREEN_MUTED, dockFraction)
        val tvCue = Oklch.lerp(palette.textMuted, FULLSCREEN_TV_CUE, dockFraction)
        if (seekActive) {
            if (isTvDevice) {
                applyTvLiveActionText(SEEK_HINT_TV, LIVE_HINT_TV_SP, tvMuted)
                liveActionView.visibility = View.VISIBLE
                liveActionView.alpha = 1f
            } else {
                liveActionView.visibility = View.GONE
                liveActionView.alpha = 1f
                bottomBar.touchDelegate = null
            }
            return
        }
        if (catchup == null) {
            if (isTvDevice) {
                val visible = dockFraction >= 0.5f
                if (visible) {
                    val canCatchup = currentChannel?.let { CatchupPolicy.canCatchup(it.pid) } == true
                    val cue = if (canCatchup) TV_LIVE_CUE_CATCHUP else TV_LIVE_CUE_BASIC
                    applyTvLiveActionText(cue, TV_LIVE_CUE_SP, tvCue)
                    liveActionView.visibility = View.VISIBLE
                    liveActionView.alpha = ((dockFraction - 0.5f) * 2f).coerceIn(0f, 1f)
                } else {
                    liveActionView.visibility = View.GONE
                    liveActionView.alpha = 1f
                }
            } else {
                liveActionView.visibility = View.GONE
                liveActionView.alpha = 1f
                bottomBar.touchDelegate = null
            }
            return
        }
        if (isTvDevice) {
            applyTvLiveActionText(LIVE_HINT_TV, LIVE_HINT_TV_SP, tvMuted)
            liveActionView.visibility = View.VISIBLE
            liveActionView.alpha = 1f
        } else if (dockedEdge == DockEdge.RIGHT) {
            val visible = dockFraction >= 0.5f
            liveActionView.visibility = if (visible) View.VISIBLE else View.GONE
            liveActionView.alpha = ((dockFraction - 0.5f) * 2f).coerceIn(0f, 1f)
            if (!visible) bottomBar.touchDelegate = null
        } else {
            liveActionView.visibility = View.VISIBLE
            liveActionView.alpha = 1f
        }
    }

    private fun applyTvLiveActionText(text: String, sizeSp: Float, color: Int) {
        if (renderedLiveActionText != text) {
            renderedLiveActionText = text
            liveActionView.setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp)
            liveActionView.text = formatTvHintArrows(text)
        }
        if (liveActionView.currentTextColor != color) {
            liveActionView.setTextColor(color)
        }
    }

    private fun formatTvHintArrows(raw: String): CharSequence {
        val ss = SpannableString(raw)
        for (i in raw.indices) {
            val dir = arrowDirection(raw[i]) ?: continue
            val prevIsArrow = i > 0 && arrowDirection(raw[i - 1]) != null
            val nextIsArrow = i + 1 < raw.length && arrowDirection(raw[i + 1]) != null
            ss.setSpan(
                TriangleArrowSpan(
                    direction = dir,
                    padStartRatio = if (prevIsArrow) HINT_TRI_PAIR_HALF_GAP_RATIO else 0f,
                    padEndRatio = if (nextIsArrow) HINT_TRI_PAIR_HALF_GAP_RATIO else 0f,
                ),
                i,
                i + 1,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
            )
        }
        return ss
    }

    private fun arrowDirection(ch: Char): Int? = when (ch) {
        '←' -> TriangleArrowSpan.DIR_LEFT
        '→' -> TriangleArrowSpan.DIR_RIGHT
        '↑' -> TriangleArrowSpan.DIR_UP
        '↓' -> TriangleArrowSpan.DIR_DOWN
        else -> null
    }

    private fun buildNextLabel(clock: String, title: String): CharSequence {
        val sb = SpannableStringBuilder("下一档  ")
        sb.setSpan(nextTagColorSpan, 0, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        sb.append(clock).append(' ').append(Typography.format(title))
        return sb
    }

    /**
     * 电视端底栏遥控提示的实心等腰三角 Span：与顶栏 [NetSpeedView] 的 `▲`/`▼` 共享同一几何比例
     * （高/底 = 0.70），按当前字号汉字墨迹高度等比缩放并居中对齐汉字光学中轴，自动继承字色与阴影，绘制期零分配。
     */
    private class TriangleArrowSpan(
        private val direction: Int,
        private val padStartRatio: Float = 0f,
        private val padEndRatio: Float = 0f,
    ) : ReplacementSpan() {
        private val path = Path()
        private val bounds = Rect()
        private var cachedTextSize = -1f
        private var inkCenterOffset = 0f
        private var drawW = 0f
        private var padStart = 0f
        private var padEnd = 0f

        private fun ensureGeometry(paint: Paint) {
            val size = paint.textSize
            if (size == cachedTextSize) return
            cachedTextSize = size
            paint.getTextBounds("国", 0, 1, bounds)
            val inkH = bounds.height().toFloat().coerceAtLeast(size * 0.75f)
            inkCenterOffset = (bounds.top + bounds.bottom) * 0.5f
            val base = inkH * HINT_TRI_BASE_RATIO
            val alt = base * HINT_TRI_ALTITUDE_RATIO
            padStart = size * padStartRatio
            padEnd = size * padEndRatio
            path.reset()
            when (direction) {
                DIR_LEFT -> {
                    val halfH = base * 0.5f
                    drawW = alt
                    path.moveTo(0f, 0f)
                    path.lineTo(alt, -halfH)
                    path.lineTo(alt, halfH)
                }

                DIR_RIGHT -> {
                    val halfH = base * 0.5f
                    drawW = alt
                    path.moveTo(alt, 0f)
                    path.lineTo(0f, -halfH)
                    path.lineTo(0f, halfH)
                }

                DIR_UP -> {
                    val halfW = base * 0.5f
                    val halfH = alt * 0.5f
                    drawW = base
                    path.moveTo(halfW, -halfH)
                    path.lineTo(0f, halfH)
                    path.lineTo(base, halfH)
                }

                else -> {
                    val halfW = base * 0.5f
                    val halfH = alt * 0.5f
                    drawW = base
                    path.moveTo(halfW, halfH)
                    path.lineTo(0f, -halfH)
                    path.lineTo(base, -halfH)
                }
            }
            path.close()
        }

        override fun getSize(
            paint: Paint,
            text: CharSequence,
            start: Int,
            end: Int,
            fm: Paint.FontMetricsInt?,
        ): Int {
            ensureGeometry(paint)
            if (fm != null) paint.getFontMetricsInt(fm)
            return ceil(padStart + drawW + padEnd).toInt()
        }

        override fun draw(
            canvas: Canvas,
            text: CharSequence,
            start: Int,
            end: Int,
            x: Float,
            top: Int,
            y: Int,
            bottom: Int,
            paint: Paint,
        ) {
            ensureGeometry(paint)
            val savedStyle = paint.style
            val savedAa = paint.isAntiAlias
            paint.style = Paint.Style.FILL
            paint.isAntiAlias = true
            val save = canvas.save()
            canvas.translate(x + padStart, y + inkCenterOffset)
            canvas.drawPath(path, paint)
            canvas.restoreToCount(save)
            paint.style = savedStyle
            paint.isAntiAlias = savedAa
        }

        companion object {
            const val DIR_LEFT = 0
            const val DIR_RIGHT = 1
            const val DIR_UP = 2
            const val DIR_DOWN = 3
        }
    }

    /** 轻量多目标 TouchDelegate：让手机顶栏三个相邻短按钮共享同一父容器的扩展点击区，仅在坐标变化时刷新避免打断按压 */
    private class MultiTouchDelegate(
        host: View,
        private val targets: Array<View>,
    ) : TouchDelegate(Rect(), host) {
        private val bounds = Array(targets.size) { Rect() }
        private val delegates = arrayOfNulls<TouchDelegate>(targets.size)
        private var activeSlot = -1

        fun clearSlot(slot: Int) {
            if (delegates[slot] == null) return
            delegates[slot] = null
            bounds[slot].setEmpty()
            if (activeSlot == slot) activeSlot = -1
        }

        fun updateSlot(slot: Int, left: Int, top: Int, right: Int, bottom: Int) {
            val rect = bounds[slot]
            if (delegates[slot] != null &&
                rect.left == left &&
                rect.top == top &&
                rect.right == right &&
                rect.bottom == bottom
            ) {
                return
            }
            rect.set(left, top, right, bottom)
            delegates[slot] = TouchDelegate(Rect(rect), targets[slot])
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            return when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    activeSlot = -1
                    for (i in targets.indices) {
                        val target = targets[i]
                        val delegate = delegates[i] ?: continue
                        if (target.visibility == View.VISIBLE &&
                            target.isClickable &&
                            delegate.onTouchEvent(event)
                        ) {
                            activeSlot = i
                            return true
                        }
                    }
                    false
                }

                MotionEvent.ACTION_MOVE -> {
                    val slot = activeSlot
                    slot >= 0 && delegates[slot]?.onTouchEvent(event) == true
                }

                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    val slot = activeSlot
                    activeSlot = -1
                    slot >= 0 && delegates[slot]?.onTouchEvent(event) == true
                }

                else -> false
            }
        }
    }

    /**
     * 广电字幕风极细黑边时钟视图：轻盈 Regular 字重、冒号按实测数字字高光学居中微提，
     * 双遍「先柔细黑边、再盖纯白字芯」直绘，显式声明 [hasOverlappingRendering] 为真，
     * 确保常显半透态先在离屏层用纯白盖住内半圈黑边再调透明度，彻底杜绝黑边透底染灰；绘制期零分配。
     */
    private class OutlinedClockTextView(
        context: Context,
        sizeSp: Float,
    ) : TextView(context) {
        private val strokeWidthPx = context.dpF(CLOCK_OUTLINE_STROKE_DP)
        val outlinePadPx: Int = ceil(strokeWidthPx * 0.5f + context.dpF(0.5f)).toInt()
        private var outlineColor: Int = CLOCK_OUTLINE_COLOR
        private val colonOffsetY: Float

        init {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp)
            setTextColor(FULLSCREEN_PRIMARY)
            includeFontPadding = false
            maxLines = 1
            fontFeatureSettings = "tnum"
            setPadding(outlinePadPx, 0, outlinePadPx, 0)
            val digitBounds = Rect()
            val colonBounds = Rect()
            paint.getTextBounds("88", 0, 2, digitBounds)
            paint.getTextBounds(":", 0, 1, colonBounds)
            val digitMidY = (digitBounds.top + digitBounds.bottom) * 0.5f
            val colonMidY = (colonBounds.top + colonBounds.bottom) * 0.5f
            val maxShift = digitBounds.height() * 0.25f
            colonOffsetY = (digitMidY - colonMidY).coerceIn(-maxShift, maxShift)
        }

        fun setColors(fill: Int, outline: Int) {
            var changed = false
            if (currentTextColor != fill) {
                setTextColor(fill)
                changed = true
            }
            if (outlineColor != outline) {
                outlineColor = outline
                changed = true
            }
            if (changed) invalidate()
        }

        override fun hasOverlappingRendering(): Boolean = true

        override fun onDraw(canvas: Canvas) {
            val textLayout = layout ?: return
            val save = canvas.save()
            canvas.translate(compoundPaddingLeft.toFloat(), extendedPaddingTop.toFloat())
            val tp = paint
            val cs = textLayout.text
            val colonIdx = indexOfColon(cs)
            val shiftColon = colonIdx >= 0 && colonOffsetY != 0f
            val baseline = textLayout.getLineBaseline(0).toFloat()
            val x0 = if (shiftColon) textLayout.getPrimaryHorizontal(0) else 0f
            val xColon = if (shiftColon) textLayout.getPrimaryHorizontal(colonIdx) else 0f
            val xAfter = if (shiftColon) textLayout.getPrimaryHorizontal(colonIdx + 1) else 0f
            if (Color.alpha(outlineColor) > 0) {
                tp.style = Paint.Style.STROKE
                tp.strokeJoin = Paint.Join.ROUND
                tp.strokeCap = Paint.Cap.ROUND
                tp.strokeWidth = strokeWidthPx
                tp.color = outlineColor
                drawClockText(canvas, textLayout, cs, colonIdx, shiftColon, baseline, x0, xColon, xAfter, tp)
            }

            tp.style = Paint.Style.FILL
            tp.strokeWidth = 0f
            tp.color = currentTextColor
            drawClockText(canvas, textLayout, cs, colonIdx, shiftColon, baseline, x0, xColon, xAfter, tp)
            canvas.restoreToCount(save)
        }

        private fun indexOfColon(cs: CharSequence): Int {
            for (i in cs.indices) {
                if (cs[i] == ':') return i
            }
            return -1
        }

        private fun drawClockText(
            canvas: Canvas,
            textLayout: Layout,
            cs: CharSequence,
            colonIdx: Int,
            shiftColon: Boolean,
            baseline: Float,
            x0: Float,
            xColon: Float,
            xAfter: Float,
            tp: Paint,
        ) {
            if (!shiftColon) {
                textLayout.draw(canvas)
                return
            }
            val len = cs.length
            if (colonIdx > 0) canvas.drawText(cs, 0, colonIdx, x0, baseline, tp)
            canvas.drawText(cs, colonIdx, colonIdx + 1, xColon, baseline + colonOffsetY, tp)
            if (colonIdx + 1 < len) canvas.drawText(cs, colonIdx + 1, len, xAfter, baseline, tp)
        }
    }

    /**
     * 无外框极简双行网速视图（上行在上、下行在下，右对齐数值 + 右侧固定列细巧实心三角 `▲`/`▼`）：
     * - 两行速率右对齐紧贴右侧固定三角列（微距 3.2dp），无论 1 位还是 3 位数都与 `▲`/`▼` 零空洞，
     *   且 `▲` 与 `▼` 严格纵向齐平不晃动；
     * - 纵向与右侧 Regular 时钟共用同一套行高和数字中轴，全屏下用极轻柔细边保亮画面可读性，
     *   停靠舞台下描边彻底透明、回归纯语义字色；
     * - 预留 `888 KB/s` / `88.8 MB/s` 常规带宽，速率波动不触发重排，绘制期零分配。
     */
    private class NetSpeedView(
        context: Context,
        clockSp: Float,
        speedSp: Float,
        rowGapDp: Float,
    ) : View(context) {
        private val speedTextSizePx = context.spPx(speedSp)
        private val textOutlineStrokePx = context.dpF(SPEED_OUTLINE_STROKE_DP)
        val outlinePadPx: Int = ceil(textOutlineStrokePx * 0.5f + context.dpF(0.5f)).toInt()
        private val arrowGapPx = context.dpF(SPEED_ARROW_GAP_DP)

        private val textOutlinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = speedTextSizePx
            typeface = Typeface.DEFAULT
            fontFeatureSettings = "tnum"
            textAlign = Paint.Align.RIGHT
            style = Paint.Style.STROKE
            strokeJoin = Paint.Join.ROUND
            strokeCap = Paint.Cap.ROUND
            strokeWidth = textOutlineStrokePx
            color = SPEED_OUTLINE_COLOR
        }
        private val textFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = speedTextSizePx
            typeface = Typeface.DEFAULT
            fontFeatureSettings = "tnum"
            textAlign = Paint.Align.RIGHT
            style = Paint.Style.FILL
            color = FULLSCREEN_SPEED_RX
        }
        private val triOutlinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeJoin = Paint.Join.ROUND
            strokeCap = Paint.Cap.ROUND
            strokeWidth = textOutlineStrokePx
            color = SPEED_OUTLINE_COLOR
        }
        private val triFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = FULLSCREEN_SPEED_RX
        }
        private val upTriPath = Path()
        private val downTriPath = Path()

        private val viewHeightPx: Int
        val fixedHeightPx: Int
            get() = viewHeightPx
        val clockInkTopPx: Float
        val clockInkBottomPx: Float
        private val txBaselineY: Float
        private val rxBaselineY: Float
        private val txTriCy: Float
        private val rxTriCy: Float
        private val triWidthPx: Float
        private val reservedValueWidth: Float

        private var txFillColor: Int = FULLSCREEN_SPEED_TX
        private var rxFillColor: Int = FULLSCREEN_SPEED_RX
        private var txText: String = "0 KB/s"
        private var rxText: String = "0 KB/s"
        private var txTextWidth: Float = 0f
        private var rxTextWidth: Float = 0f
        private var desiredWidthPx: Int = 0
        private var textRightX: Float = 0f
        private var triCenterX: Float = 0f

        init {
            val clockPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                textSize = context.spPx(clockSp)
                typeface = Typeface.DEFAULT
                fontFeatureSettings = "tnum"
            }
            val clockFmi = clockPaint.fontMetricsInt
            val bounds = Rect()
            clockPaint.getTextBounds("88", 0, 2, bounds)
            viewHeightPx = (clockFmi.descent - clockFmi.ascent).coerceAtLeast(1)
            val clockBaseline = -clockFmi.ascent.toFloat()
            clockInkTopPx = clockBaseline + bounds.top
            clockInkBottomPx = clockBaseline + bounds.bottom

            textFillPaint.getTextBounds("88", 0, 2, bounds)
            val rowCapH = bounds.height().toFloat().coerceAtLeast(1f)
            val rowInkCenterOffset = (bounds.top + bounds.bottom) * 0.5f
            val baselines = computeSpeedVerticalLayout(
                clockInkTop = clockInkTopPx,
                clockInkBottom = clockInkBottomPx,
                rowTopOffset = -bounds.top.toFloat(),
                rowBottomOffset = bounds.bottom.toFloat(),
                minGapPx = context.dpF(rowGapDp),
            )
            txBaselineY = baselines.first
            rxBaselineY = baselines.second
            txTriCy = txBaselineY + rowInkCenterOffset
            rxTriCy = rxBaselineY + rowInkCenterOffset

            triWidthPx = rowCapH * SPEED_TRI_WIDTH_RATIO
            val triHalfW = triWidthPx * 0.5f
            val triHalfH = rowCapH * SPEED_TRI_HEIGHT_RATIO * 0.5f
            upTriPath.moveTo(0f, -triHalfH)
            upTriPath.lineTo(-triHalfW, triHalfH)
            upTriPath.lineTo(triHalfW, triHalfH)
            upTriPath.close()

            downTriPath.moveTo(0f, triHalfH)
            downTriPath.lineTo(-triHalfW, -triHalfH)
            downTriPath.lineTo(triHalfW, -triHalfH)
            downTriPath.close()

            reservedValueWidth = maxOf(
                textFillPaint.measureText("888 KB/s"),
                textFillPaint.measureText("88.8 MB/s"),
            )
            txTextWidth = textFillPaint.measureText(txText)
            rxTextWidth = textFillPaint.measureText(rxText)
            desiredWidthPx = computeWidth()
            updateHorizontalCols(desiredWidthPx.toFloat())
        }

        fun setColors(txFill: Int, rxFill: Int, outline: Int) {
            if (txFillColor == txFill && rxFillColor == rxFill && textOutlinePaint.color == outline) return
            txFillColor = txFill
            rxFillColor = rxFill
            textOutlinePaint.color = outline
            triOutlinePaint.color = outline
            invalidate()
        }

        fun setSpeeds(tx: String, rx: String) {
            if (txText == tx && rxText == rx) return
            txText = tx
            rxText = rx
            txTextWidth = textFillPaint.measureText(tx)
            rxTextWidth = textFillPaint.measureText(rx)
            val nextWidth = computeWidth()
            if (nextWidth != desiredWidthPx) {
                desiredWidthPx = nextWidth
                requestLayout()
            }
            invalidate()
        }

        private fun computeWidth(): Int {
            val valueW = maxOf(reservedValueWidth, txTextWidth, rxTextWidth)
            return ceil(outlinePadPx * 2f + valueW + arrowGapPx + triWidthPx).toInt()
        }

        private fun updateHorizontalCols(viewWidthPx: Float) {
            val cols = computeSpeedHorizontalColumns(
                viewWidthPx = viewWidthPx,
                endPadPx = outlinePadPx.toFloat(),
                triWidthPx = triWidthPx,
                arrowGapPx = arrowGapPx,
            )
            textRightX = cols.textRightX
            triCenterX = cols.triCenterX
        }

        override fun hasOverlappingRendering(): Boolean = true

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            super.onSizeChanged(w, h, oldw, oldh)
            updateHorizontalCols(w.toFloat())
        }

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            setMeasuredDimension(
                resolveSize(desiredWidthPx, widthMeasureSpec),
                resolveSize(viewHeightPx, heightMeasureSpec),
            )
        }

        override fun onDraw(canvas: Canvas) {
            val drawOutline = Color.alpha(textOutlinePaint.color) > 0

            if (drawOutline) canvas.drawText(txText, textRightX, txBaselineY, textOutlinePaint)
            textFillPaint.color = txFillColor
            canvas.drawText(txText, textRightX, txBaselineY, textFillPaint)
            triFillPaint.color = txFillColor
            drawTriangle(canvas, upTriPath, triCenterX, txTriCy, drawOutline)

            if (drawOutline) canvas.drawText(rxText, textRightX, rxBaselineY, textOutlinePaint)
            textFillPaint.color = rxFillColor
            canvas.drawText(rxText, textRightX, rxBaselineY, textFillPaint)
            triFillPaint.color = rxFillColor
            drawTriangle(canvas, downTriPath, triCenterX, rxTriCy, drawOutline)
        }

        private fun drawTriangle(canvas: Canvas, path: Path, cx: Float, cy: Float, drawOutline: Boolean) {
            val save = canvas.save()
            canvas.translate(cx, cy)
            if (drawOutline) canvas.drawPath(path, triOutlinePaint)
            canvas.drawPath(path, triFillPaint)
            canvas.restoreToCount(save)
        }
    }

    /**
     * 顶栏网速与时钟之间的极细 `1px` 竖向分隔线：
     * 高度取时钟数字字高的 60%，纵向严格居中在时钟数字墨迹中轴上，仅在网速与时钟同时开启可见时展示，绘制期零分配。
     */
    private class HeaderDividerView(
        context: Context,
        private val viewHeightPx: Int,
        clockInkTopPx: Float,
        clockInkBottomPx: Float,
    ) : View(context) {
        private val paint = Paint().apply {
            style = Paint.Style.FILL
            color = FULLSCREEN_DIVIDER_COLOR
        }
        private val lineTopPx: Float
        private val lineBottomPx: Float

        init {
            val bounds = computeHeaderDividerBounds(clockInkTopPx, clockInkBottomPx)
            lineTopPx = bounds.first
            lineBottomPx = bounds.second
        }

        fun setColor(color: Int) {
            if (paint.color == color) return
            paint.color = color
            invalidate()
        }

        override fun hasOverlappingRendering(): Boolean = false

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            setMeasuredDimension(
                resolveSize(HEADER_DIVIDER_WIDTH_PX, widthMeasureSpec),
                resolveSize(viewHeightPx, heightMeasureSpec),
            )
        }

        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat()
            if (w <= 0f || lineBottomPx <= lineTopPx) return
            canvas.drawRect(0f, lineTopPx, w, lineBottomPx, paint)
        }
    }

    companion object {
        const val DEFAULT_DURATION_MS = 4500L
        const val MANUAL_DURATION_MS = 5000L

        private const val CATCHUP_BADGE_TEXT = "回看中"
        private const val GUIDE_BADGE_TEXT = "节目单"
        private const val BADGE_HEIGHT_DP = 22
        private const val PHONE_BADGE_HEIGHT_DP = 20
        private const val BADGE_RADIUS_DP = 6
        private const val STATUS_DOT_DP = 5
        private const val SUB_ROW_MIN_HEIGHT_DP = 22
        private const val PHONE_SUB_ROW_MIN_HEIGHT_DP = 20
        private const val MENU_ICON_W_DP = 20
        private const val MENU_ICON_H_DP = 20

        private const val TICK_INTERVAL_MS = 15_000L
        private const val MINUTE_MS = 60_000L
        /** 对齐到下一分钟时多等一点点，免得刚好在整分前一瞬触发、显示上一分钟 */
        private const val CLOCK_TICK_SLACK_MS = 50L
        /** 侧边栏收起、浮层归位落位后还显示多久再淡出 */
        private const val HOME_LINGER_MS = 1000L

        private const val MIN_DOCKED_WIDTH_DP = 240
        private const val MIN_TITLE_WIDTH_DP = 40
        /** 36dp 触控视图内 4dp 细条居中（上下各 16dp），用负边距还原双端统一的 4dp / 4dp 紧凑底栏间距 */
        internal const val PROGRESS_TOUCH_INSET_DP =
            (Spacing.PROGRESS_TOUCH_HEIGHT - Spacing.PROGRESS_BAR_HEIGHT) / 2
        internal const val PROGRESS_TOP_MARGIN_DP =
            Spacing.PROGRAM_TO_PROGRESS_GAP - PROGRESS_TOUCH_INSET_DP
        internal const val SUB_BAR_TOP_MARGIN_DP =
            Spacing.PROGRESS_TO_NEXT_GAP - PROGRESS_TOUCH_INSET_DP

        private const val CHANNEL_TEXT_SP = 19f
        private const val PHONE_CHANNEL_TEXT_SP = 16.5f
        private const val CLOCK_TEXT_SP = 17.5f
        private const val PHONE_CLOCK_TEXT_SP = 15f
        private const val TV_SPEED_TEXT_SP = 8.6f
        private const val PHONE_SPEED_TEXT_SP = 7.6f
        private const val TV_SPEED_ROW_GAP_DP = 2.0f
        private const val PHONE_SPEED_ROW_GAP_DP = 1.8f
        private const val SPEED_ARROW_GAP_DP = 3.2f
        private const val SPEED_TRI_WIDTH_RATIO = 0.80f
        private const val SPEED_TRI_HEIGHT_RATIO = 0.56f
        private const val HINT_TRI_BASE_RATIO = 0.64f
        private const val HINT_TRI_ALTITUDE_RATIO = SPEED_TRI_HEIGHT_RATIO / SPEED_TRI_WIDTH_RATIO
        private const val HINT_TRI_PAIR_HALF_GAP_RATIO = 0.12f
        private const val CLOCK_OUTLINE_STROKE_DP = 0.9f
        private const val SPEED_OUTLINE_STROKE_DP = 0.55f
        private const val CLOCK_OUTLINE_COLOR = 0x90000000.toInt()
        private const val SPEED_OUTLINE_COLOR = 0x80000000.toInt()
        internal const val HEADER_DIVIDER_WIDTH_PX = 1
        private const val HEADER_DIVIDER_HEIGHT_RATIO = 0.60f
        private const val DOCKED_DIVIDER_ALPHA = 0.20f
        private const val DOCKED_DIVIDER_ALPHA_LIGHT = 0.34f
        internal const val FULLSCREEN_DIVIDER_COLOR = 0x47FFFFFF
        internal const val PERSISTENT_IDLE_ALPHA = 0.85f
        private const val BADGE_TEXT_SP = 11.5f
        private const val PHONE_BADGE_TEXT_SP = 10.5f
        private const val PROGRAM_TEXT_SP = 18f
        private const val PHONE_PROGRAM_TEXT_SP = 15.5f
        private const val TIME_TEXT_SP = 15f
        private const val PHONE_TIME_TEXT_SP = 13f
        private const val NEXT_TEXT_SP = 15f
        private const val PHONE_NEXT_TEXT_SP = 13f

        private const val SHADOW_RADIUS = 8f
        private const val SHADOW_DY = 1.5f
        private const val SHADOW_COLOR = 0xD9000000.toInt()

        // 8 段缓动羽化曲线，只用严格四色体系里的纯黑 #000000
        private val SCRIM_STOPS = floatArrayOf(0f, 0.14f, 0.28f, 0.44f, 0.60f, 0.76f, 0.90f, 1f)
        private val TOP_SCRIM_COLORS = intArrayOf(
            0xE0000000.toInt(),
            0xC4000000.toInt(),
            0x99000000.toInt(),
            0x6B000000,
            0x40000000,
            0x1F000000,
            0x0A000000,
            0x00000000,
        )
        private val BOTTOM_SCRIM_COLORS = intArrayOf(
            0xF2000000.toInt(),
            0xD9000000.toInt(),
            0xB0000000.toInt(),
            0x80000000.toInt(),
            0x4D000000,
            0x26000000,
            0x0D000000,
            0x00000000,
        )

        /** 全屏视频暗幕上的固定高对比文字色（停靠到浅色/深色舞台时平滑插值回主题语义色） */
        private const val FULLSCREEN_PRIMARY = 0xFFFAFBFD.toInt()
        private const val FULLSCREEN_SPEED_RX = 0xFFF2F4F7.toInt()
        private const val FULLSCREEN_SPEED_TX = 0xFFD0D5DC.toInt()
        private const val FULLSCREEN_SECONDARY = 0xFFDCDEE2.toInt()
        private const val FULLSCREEN_MUTED = 0xFFB8BBC2.toInt()
        private const val FULLSCREEN_TV_CUE = 0xFFC0C3CA.toInt()
        private const val SEEK_HINT_TV = "←→ 调进度 · 确定 生效 · 返回 取消"

        /** 提交 seek 后圆球钉在提交处的最长时限（毫秒）：盖住旧流残值，首帧一到就由 [dropSeekPreview] 接管 */
        private const val SEEK_PREVIEW_MAX_MS = 5_000L

        /** 进度模式闲置超时（毫秒）：没人动球就当取消，免得球冻在旧位置被误提交 */
        private const val SEEK_IDLE_TIMEOUT_MS = 60_000L
        private const val LIVE_HINT_TV = "返回 回到直播 · 双击 → 节目单"
        private const val LIVE_ACTION_TOUCH = "回到直播"
        private const val LIVE_HINT_TV_SP = 14f
        private const val TV_LIVE_CUE_CATCHUP = "确定 选台 · ← 回退 · → 节目单"
        private const val TV_LIVE_CUE_BASIC = "确定 选台 · ↑↓ 换台"
        private const val TV_LIVE_CUE_SP = 13.5f

        /**
         * 直播态当前节目是否可回看（决定进度条是否展示圆球及响应回看拖动）：
         * 频道与该档节目均允许回看，且已开播超过 60 秒（存在有效回看区间）。
         */
        internal fun isLiveProgramSeekable(
            current: Program?,
            channelPlayable: Boolean,
            catchupPrograms: List<CatchupProgram>,
            nowSec: Long,
        ): Boolean {
            if (current == null || current.durationSec <= 0L || !channelPlayable) return false
            if (nowSec - current.startAt <= IntentSanitizer.CATCHUP_MIN_LAG_SEC) return false
            val matched = catchupPrograms.lastOrNull { it.covers(nowSec) } ?: return false
            return matched.playable
        }

        /** 目标时刻是否已经进入直播边缘（距直播不足 60 秒）：松手/确认即回到正常直播 */
        internal fun isNearLiveEdge(targetSec: Long, nowSec: Long): Boolean =
            targetSec > nowSec - IntentSanitizer.CATCHUP_MIN_LAG_SEC

        /** 当前节目在时刻 [nowSec] 下的可回看/可拖上界（不越过节目尾或当前时刻，饱和防溢出） */
        internal fun seekEndSec(program: Program, nowSec: Long): Long =
            minOf(safeAdd(program.startAt, program.durationSec.coerceAtLeast(0L)), nowSec)
                .coerceAtLeast(program.startAt)

        /** 按当前节目自身边界把比例换算回合法目标时刻，防止跨节目残留范围或时钟抖动导致空区间崩溃 */
        internal fun resolveSeekTargetForFraction(program: Program, fraction: Float, nowSec: Long): Long {
            val start = program.startAt
            val end = seekEndSec(program, nowSec)
            val clampedFraction = fraction.coerceIn(0f, 1f)
            val raw = safeAdd(start, (clampedFraction * program.durationSec.coerceAtLeast(0L)).toLong())
                .coerceIn(start, end)
            return if (isNearLiveEdge(raw, nowSec)) end else raw
        }

        /** 精确到秒的相对时长，单按 ±10 秒也能立刻看到变化 */
        internal fun formatRelativeDuration(seconds: Long): String {
            val s = seconds.coerceAtLeast(0L)
            val hours = s / 3600L
            val minutes = (s % 3600L) / 60L
            val secs = s % 60L
            return when {
                hours > 0L -> when {
                    minutes == 0L && secs == 0L -> "$hours 小时"
                    secs == 0L -> "$hours 小时 $minutes 分钟"
                    else -> "$hours 小时 $minutes 分 $secs 秒"
                }
                minutes > 0L -> if (secs == 0L) "$minutes 分钟" else "$minutes 分 $secs 秒"
                else -> "$secs 秒"
            }
        }

        private fun formatLagDuration(seconds: Long): String {
            val s = seconds.coerceAtLeast(0L)
            return if (s < 3600L) {
                "${(s / 60L).coerceAtLeast(1L)} 分钟"
            } else {
                val hours = s / 3600L
                val minutes = s % 3600L / 60L
                if (minutes == 0L) "$hours 小时" else "$hours 小时 $minutes 分钟"
            }
        }

        /** 本地时区的「时:分:秒」，seek 模式下每按一次 ±10 秒都能看清变化 */
        internal fun formatClockWithSeconds(epochSec: Long, tzOffsetMs: Int): String =
            formatClock(epochSec, tzOffsetMs, includeSeconds = true)

        /**
         * 回看时根据播放时刻匹配本档和下一档节目：
         * 1. 优先从回看节目单按播放时刻匹配（播过档界自动切到下一档，「下一档」也始终跟进）；
         * 2. 节目单尚未返回时回退到会话自带的档位信息，并在本档正是直播在播档时借用直播下一档。
         */
        internal fun resolveCatchupPrograms(
            programs: List<CatchupProgram>,
            fallbackTitle: String,
            fallbackStartAt: Long,
            fallbackDurationSec: Long,
            playbackSec: Long,
            liveNowSec: Long,
            liveNextFallback: Program?,
        ): Pair<Program?, Program?> {
            val coverIdx = programs.indexOfLast { it.covers(playbackSec) }
            if (coverIdx >= 0) {
                val cur = programs[coverIdx]
                val current = Program(cur.title, cur.startAt, cur.durationSec)
                val nextFromGuide = programs.getOrNull(coverIdx + 1)
                    ?.let { Program(it.title, it.startAt, it.durationSec) }
                val next = nextFromGuide ?: liveNextFallback.takeIf {
                    cur.covers(liveNowSec)
                }
                return current to next
            }
            if (fallbackDurationSec > 0L) {
                val current = Program(fallbackTitle, fallbackStartAt, fallbackDurationSec)
                val endAt = safeAdd(fallbackStartAt, fallbackDurationSec)
                val nextFromGuide = programs.firstOrNull { it.startAt >= endAt }
                    ?.let { Program(it.title, it.startAt, it.durationSec) }
                val next = nextFromGuide ?: liveNextFallback.takeIf {
                    liveNowSec in fallbackStartAt..<endAt
                }
                return current to next
            }
            return null to null
        }

        /** 当前节目的播出进度（0f..1f）。时长无效返回 0f，节目延时宽限期内稳定停在 1f。 */
        internal fun computeProgress(startAt: Long, durationSec: Long, nowSec: Long): Float {
            if (durationSec <= 0L) return 0f
            if (nowSec <= startAt) return 0f
            val elapsed = nowSec - startAt
            if (elapsed !in 0L..<durationSec) return 1f
            return (elapsed.toDouble() / durationSec.toDouble()).toFloat().coerceIn(0f, 1f)
        }

        /**
         * 计算停靠态信息浮层相对舞台左右缘的水平内边距：
         * 优先与缩小预览视频的左右边界严格对齐，若超窄视频使可用宽低于 [minContentWidthPx]，
         * 按比例回收到基础舞台边距，保证文案和进度条不被压扁。
         */
        internal fun computeDockedHorizontalPads(
            totalWidthPx: Int,
            panelWidthPx: Int,
            onRight: Boolean,
            videoLeftPx: Int,
            videoWidthPx: Int,
            defaultLeftPadPx: Int,
            defaultRightPadPx: Int,
            minContentWidthPx: Int,
        ): Pair<Int, Int> {
            val stageOrigin = if (onRight) 0 else panelWidthPx
            val stageEnd = if (onRight) totalWidthPx - panelWidthPx else totalWidthPx
            val stageW = stageEnd - stageOrigin
            if (stageW <= 0 || videoWidthPx <= 0) return defaultLeftPadPx to defaultRightPadPx
            val rawLeft = (videoLeftPx - stageOrigin).coerceAtLeast(defaultLeftPadPx)
            val rawRight = (stageEnd - (videoLeftPx + videoWidthPx)).coerceAtLeast(defaultRightPadPx)
            val extraL = (rawLeft - defaultLeftPadPx).coerceAtLeast(0)
            val extraR = (rawRight - defaultRightPadPx).coerceAtLeast(0)
            val extraSum = extraL + extraR
            val maxExtraTotal = (stageW - defaultLeftPadPx - defaultRightPadPx - minContentWidthPx).coerceAtLeast(0)
            if (extraSum <= maxExtraTotal || extraSum == 0) {
                return rawLeft to rawRight
            }
            val scale = maxExtraTotal.toFloat() / extraSum.toFloat()
            val adjL = (extraL * scale).roundToInt()
            val adjR = (maxExtraTotal - adjL).coerceAtLeast(0)
            return (defaultLeftPadPx + adjL) to (defaultRightPadPx + adjR)
        }

        /** 顶栏频道名上限：优先保住右侧画质/状态胶囊不被顶出视野，仅在极窄空间下守住最小可读宽度 */
        internal fun computeTitleMaxWidth(availPx: Int, reservedPx: Int, minTitlePx: Int): Int {
            if (availPx <= 0) return 0
            val remaining = availPx - reservedPx
            return remaining.coerceAtLeast(minOf(minTitlePx, availPx))
        }

        internal class SpeedHorizontalColumns(
            val textRightX: Float,
            val triCenterX: Float,
        )

        internal class HeaderDividerMargins(
            val startPx: Int,
            val endPx: Int,
        )

        /** 顶栏 `1px` 竖向分隔线的纵向绘制范围：取时钟数字字高 60%，居中对齐时钟数字光学中轴并贴合整像素边。 */
        internal fun computeHeaderDividerBounds(
            clockInkTop: Float,
            clockInkBottom: Float,
        ): Pair<Float, Float> {
            val capH = (clockInkBottom - clockInkTop).coerceAtLeast(1f)
            val lineH = (capH * HEADER_DIVIDER_HEIGHT_RATIO).roundToInt().coerceAtLeast(1)
            val midY = (clockInkTop + clockInkBottom) * 0.5f
            val top = (midY - lineH * 0.5f).roundToInt().toFloat()
            return top to (top + lineH)
        }

        /**
         * 将网速右缘（`▲`/`▼`）与时钟左缘（`15:46`）间的总视觉间距 [totalGapPx] 以 `1px` 分隔线为轴对称拆成两侧，
         * 分别扣掉网速右侧与时钟左侧描边内边距，保证视觉左距与视觉右距像素级对称且总视觉宽仍精确等于 [totalGapPx]。
         */
        internal fun computeHeaderDividerMargins(
            totalGapPx: Int,
            dividerWidthPx: Int,
            speedOutlinePadPx: Int,
            clockOutlinePadPx: Int,
        ): HeaderDividerMargins {
            val avail = (totalGapPx - dividerWidthPx).coerceAtLeast(0)
            val leftVisual = (avail + 1) / 2
            val rightVisual = avail - leftVisual
            return HeaderDividerMargins(
                startPx = leftVisual - speedOutlinePadPx,
                endPx = rightVisual - clockOutlinePadPx,
            )
        }

        /** 顶栏分隔线仅在网速与时钟同时开启且可见时显示，否则彻底隐藏不占位。 */
        internal fun computeHeaderDividerVisibility(
            speedVisible: Boolean,
            clockVisible: Boolean,
        ): Int = if (speedVisible && clockVisible) View.VISIBLE else View.GONE

        /** 顶栏分隔线颜色：深色停靠取主字色 20%（alpha `0x33`），浅色停靠取主字色 34%（alpha `0x57`），全屏视频上取 28% 白（`0x47FFFFFF`）。 */
        internal fun computeHeaderDividerColor(
            palette: ThemePalette,
            dockFraction: Float,
        ): Int = Oklch.lerp(
            Oklch.withAlpha(
                palette.textPrimary,
                if (palette.isLight) DOCKED_DIVIDER_ALPHA_LIGHT else DOCKED_DIVIDER_ALPHA,
            ),
            FULLSCREEN_DIVIDER_COLOR,
            dockFraction,
        )

        /** 顶栏分隔线在浮层显隐与停靠状态下的不透明度：仅当网速与时钟均为常显时留驻，其余随浮层同步淡出。 */
        internal fun computeHeaderDividerAlpha(
            clockPersistent: Boolean,
            speedPersistent: Boolean,
            docked: Boolean,
            infoAlpha: Float,
        ): Float = computeRightHeaderAlpha(
            persistent = clockPersistent && speedPersistent,
            docked = docked,
            infoAlpha = infoAlpha,
        )

        /**
         * 双行网速纵向基线定位：以右侧时钟数字中轴为中心对称排布，
         * 双行字高加最小行距超出时钟字高时对称扩张守住舒适行距。
         */
        internal fun computeSpeedVerticalLayout(
            clockInkTop: Float,
            clockInkBottom: Float,
            rowTopOffset: Float,
            rowBottomOffset: Float,
            minGapPx: Float,
        ): Pair<Float, Float> {
            val clockCapH = (clockInkBottom - clockInkTop).coerceAtLeast(1f)
            val rowCapH = (rowTopOffset + rowBottomOffset).coerceAtLeast(1f)
            val span = maxOf(clockCapH, rowCapH * 2f + minGapPx)
            val centerY = (clockInkTop + clockInkBottom) * 0.5f
            val txBaselineY = (centerY - span * 0.5f) + rowTopOffset
            val rxBaselineY = (centerY + span * 0.5f) - rowBottomOffset
            return txBaselineY to rxBaselineY
        }

        /**
         * 双行网速水平列定位：固定右侧三角列 [triCenterX]，上/下行文字统一右对齐至 [textRightX]，
         * 保证 `▲` 与 `▼` 严格纵向齐平且数值与三角间零空洞。
         */
        internal fun computeSpeedHorizontalColumns(
            viewWidthPx: Float,
            endPadPx: Float,
            triWidthPx: Float,
            arrowGapPx: Float,
        ): SpeedHorizontalColumns {
            val triCenterX = viewWidthPx - endPadPx - triWidthPx * 0.5f
            val textRightX = viewWidthPx - endPadPx - triWidthPx - arrowGapPx
            return SpeedHorizontalColumns(textRightX, triCenterX)
        }

        /** 顶栏右上角单项（时钟或网速）在浮层显隐与停靠状态下的不透明度。 */
        internal fun computeRightHeaderAlpha(
            persistent: Boolean,
            docked: Boolean,
            infoAlpha: Float,
        ): Float = when {
            persistent && !docked -> PERSISTENT_IDLE_ALPHA + (1f - PERSISTENT_IDLE_ALPHA) * infoAlpha
            persistent -> 1f
            else -> infoAlpha
        }

        /** 网速常显且时钟仅浮层显示时，浮层淡出期间网速向右滑补至最右缘的水平位移（px）。 */
        internal fun computeSpeedSlideRightPx(
            clockWidthPx: Int,
            dividerWidthPx: Int,
            dividerMarginStartPx: Int,
            dividerMarginEndPx: Int,
            speedOutlinePadPx: Int,
            clockOutlinePadPx: Int,
            infoAlpha: Float,
        ): Float = (
            clockWidthPx +
                dividerWidthPx +
                dividerMarginStartPx +
                dividerMarginEndPx +
                speedOutlinePadPx -
                clockOutlinePadPx
            ) * (1f - infoAlpha)

        /** 起止时间段，如 `20:30 - 22:00`。 */
        internal fun formatTimeRange(startAt: Long, durationSec: Long, tzOffsetMs: Int): String =
            formatDataTimeRange(startAt, durationSec, tzOffsetMs)
    }
}
