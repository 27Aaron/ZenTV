package com.zentv.app

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextUtils
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.TouchDelegate
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.animation.AccelerateDecelerateInterpolator
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.zentv.app.data.CatchupGuides
import com.zentv.app.data.CatchupPolicy
import com.zentv.app.data.CatchupProgram
import com.zentv.app.data.Channel
import com.zentv.app.data.Program
import com.zentv.app.data.ProgramGuide
import com.zentv.app.player.IntentSanitizer
import java.util.TimeZone
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * 播放页信息浮层（TV 与手机横屏通用）：
 * - 顶部羽化半透遮罩：左上「频道名 + 画质标签（以及慢换台状态）」，右上「服务器校对时钟」；
 * - 底部羽化半透遮罩：当前节目名 + 起止时间、央视红微渐变细进度条（纯展示不可拖动）、
 *   下一档预告。
 *
 * 用多段缓动曲线渐变（无硬边框、无悬浮黑块），老旧设备的 SurfaceView 硬解画面上也是虚化暗角。
 * 浮层不拦截触摸和焦点，选台侧边栏展开时自动避让停靠到右侧。
 */
class ProgramOverlay(private val context: Context) {

    private val handler = Handler(Looper.getMainLooper())
    private val autoHideRunnable = Runnable { hide() }
    private val headerReflowRunnable = Runnable { updateChannelNameMaxWidth() }
    private val tickRunnable = object : Runnable {
        override fun run() {
            if (!isShown) return
            render()
            handler.postDelayed(this, TICK_INTERVAL_MS)
        }
    }

    private val qualityBadgeBackground = GradientDrawable().apply {
        setColor(QUALITY_BADGE_FILL)
        cornerRadius = context.dp(5).toFloat()
    }
    private val statusBadgeBackground = GradientDrawable().apply {
        setColor(QUALITY_BADGE_FILL)
        cornerRadius = context.dp(5).toFloat()
    }
    private val liveActionBackground = GradientDrawable().apply {
        setColor(QUALITY_BADGE_FILL)
        cornerRadius = context.dp(5).toFloat()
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
    private val menuIconView: View?
    private val topScrim = FeatheredScrimDrawable(TOP_SCRIM_COLORS, SCRIM_STOPS, topToBottom = true)
    private val bottomScrim = FeatheredScrimDrawable(BOTTOM_SCRIM_COLORS, SCRIM_STOPS, topToBottom = false)
    private val channelNameView: TextView = TextView(context).apply {
        setTextColor(Color.WHITE)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, CHANNEL_TEXT_SP)
        setTypeface(typeface, Typeface.BOLD)
        includeFontPadding = false
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        setShadowLayer(SHADOW_RADIUS, 0f, SHADOW_DY, SHADOW_COLOR)
    }
    private val qualityBadgeView: TextView = TextView(context).apply {
        setTextColor(BADGE_TEXT_COLOR)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, BADGE_TEXT_SP)
        includeFontPadding = false
        maxLines = 1
        gravity = Gravity.CENTER
        setPadding(context.dp(BADGE_H_PADDING_DP), 0, context.dp(BADGE_H_PADDING_DP), 0)
        background = qualityBadgeBackground
        visibility = View.GONE
    }
    private val statusDotView: View = View(context).apply {
        background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(FILL_START_COLOR)
        }
        visibility = View.GONE
    }
    private val statusLabelView: TextView = TextView(context).apply {
        setTextColor(BADGE_TEXT_COLOR)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, BADGE_TEXT_SP)
        includeFontPadding = false
        maxLines = 1
        gravity = Gravity.CENTER
    }
    private val statusBadgeView: LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER
        setPadding(context.dp(BADGE_H_PADDING_DP), 0, context.dp(BADGE_H_PADDING_DP), 0)
        background = statusBadgeBackground
        visibility = View.GONE
        val dotSize = context.dp(STATUS_DOT_DP)
        addView(
            statusDotView,
            LinearLayout.LayoutParams(dotSize, dotSize).apply {
                marginEnd = context.dp(5)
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
    private val clockView: TextView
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
    private var lastSeekEffectiveSec: Long = Long.MIN_VALUE
    private var seekLabelCache: CharSequence = ""
    private val isTvDevice: Boolean = context.isTv()

    /** 避免 15 秒刷新 / 拖动期间对未变化的文案重复排版与 setText */
    private var renderedChannelName: String? = null
    private var renderedQualityName: String? = null
    private var renderedClockText: String? = null
    private var renderedProgramTitle: String? = null
    private var renderedProgramTime: String? = null
    private var renderedNextKey: String? = null

    /** 手机拖进度条用 */
    private var barTouchDownX: Float = 0f
    private var barDragging: Boolean = false
    private var barAtLiveEdge: Boolean = false
    private val barTouchSlop: Int = ViewConfiguration.get(context).scaledTouchSlop

    /** 全面屏挖孔安全区，避免全屏或停靠态顶栏频道名/时钟与底栏节目信息被摄像头孔压住 */
    private var cutoutLeft: Int = 0
    private var cutoutTop: Int = 0
    private var cutoutRight: Int = 0
    private var cutoutBottom: Int = 0

    /** 手机拖动松手：从圆球位置起播 */
    var onSeekCommitted: ((Long) -> Unit)? = null

    /** 进度模式被闲置看门狗或浮层收起取消：通知播放页同步清掉按键态 */
    var onSeekCanceled: (() -> Unit)? = null

    /** 进度条上轻点（没拖动）：交由页面按轻点全屏处理 */
    var onBarTapped: (() -> Unit)? = null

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

    private val barSlidePx: Float = context.dp(BAR_SLIDE_DP).toFloat()

    /** 开了常显时钟时，浮层收起后每分钟对一次表；平时由 15 秒的 [tickRunnable] 顺带刷新 */
    private var clockPersistent: Boolean = false
    private val clockTickRunnable = Runnable {
        renderClock()
        scheduleMinuteClock()
    }

    var isShown: Boolean = false
        private set

    val view: View
        get() = root

    init {
        // ---- 顶部柔和羽化遮罩：左上「[☰] 频道名 + 画质标签 + 状态标签」，右上「时钟」 ----
        val tv = context.isTv()
        val menuIcon = if (tv) null else MenuIconView(context)
        menuIconView = menuIcon
        channelTrigger = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isFocusable = false
            if (menuIcon != null) {
                isClickable = true
                attachTouchPressScale(0.95f)
                setOnClickListener {
                    if (!canHandleTopTap()) return@setOnClickListener
                    onOpenDrawerTapped?.invoke()
                }
                addView(
                    menuIcon,
                    LinearLayout.LayoutParams(
                        context.dp(MENU_ICON_W_DP),
                        context.dp(MENU_ICON_H_DP),
                    ).apply {
                        marginEnd = context.dp(MENU_ICON_GAP_DP)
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
        if (!tv) {
            qualityBadgeView.isClickable = true
            qualityBadgeView.attachTouchPressScale(0.94f)
            qualityBadgeView.setOnClickListener {
                if (!canHandleTopTap()) return@setOnClickListener
                onOpenSettingsTapped?.invoke()
            }
            statusBadgeView.isClickable = true
            statusBadgeView.attachTouchPressScale(0.94f)
            statusBadgeView.setOnClickListener {
                if (!canHandleTopTap() || catchup == null) return@setOnClickListener
                onOpenCatchupTapped?.invoke()
            }
        }
        leftHeader = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            val badgeHeight = context.dp(BADGE_HEIGHT_DP)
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
                    marginStart = context.dp(10)
                },
            )
            addView(
                statusBadgeView,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    badgeHeight,
                ).apply {
                    marginStart = context.dp(8)
                },
            )
        }

        clockView = TextView(context).apply {
            setTextColor(CLOCK_COLOR)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, CLOCK_TEXT_SP)
            includeFontPadding = false
            maxLines = 1
            fontFeatureSettings = "tnum"
            setShadowLayer(SHADOW_RADIUS, 0f, SHADOW_DY, SHADOW_COLOR)
        }

        topBar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = topScrim
            addView(
                leftHeader,
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
            )
            addView(
                clockView,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply {
                    marginStart = context.dp(16)
                },
            )
        }

        // 频道名再长也要给画质/状态胶囊和时钟让位，超出用省略号收尾；
        // 推迟到当前 layout 结束后再改 maxWidth，
        // 避免在 OnLayoutChangeListener 里 requestLayout 被丢弃
        val headerReflow = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            val expected = computeChannelNameMaxWidth()
            if (expected > 0 && channelNameView.maxWidth != expected) {
                handler.removeCallbacks(headerReflowRunnable)
                handler.post(headerReflowRunnable)
            }
        }
        topBar.addOnLayoutChangeListener(headerReflow)
        channelNameView.addOnLayoutChangeListener(headerReflow)
        qualityBadgeView.addOnLayoutChangeListener(headerReflow)
        statusBadgeView.addOnLayoutChangeListener(headerReflow)
        clockView.addOnLayoutChangeListener(headerReflow)

        // ---- 底部柔和羽化遮罩：当前节目 + 起止时间、进度条、下一档 ----
        programTitleView = TextView(context).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, PROGRAM_TEXT_SP)
            setTypeface(typeface, Typeface.BOLD)
            includeFontPadding = false
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setShadowLayer(SHADOW_RADIUS, 0f, SHADOW_DY, SHADOW_COLOR)
        }

        programTimeView = TextView(context).apply {
            setTextColor(TIME_TEXT_COLOR)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, TIME_TEXT_SP)
            includeFontPadding = false
            maxLines = 1
            fontFeatureSettings = "tnum"
            setShadowLayer(SHADOW_RADIUS, 0f, SHADOW_DY, SHADOW_COLOR)
        }

        programRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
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
                    marginStart = context.dp(16)
                },
            )
        }

        progressBar = ProgramProgressBar(context).apply {
            // 圆球/进度条要接得住拖动（点击性同时让它进触摸命中测试）
            isClickable = true
            isFocusable = false
            setOnTouchListener { v, ev -> handleBarTouch(v, ev) }
        }

        seekLabelView = TextView(context).apply {
            setTextColor(TIME_TEXT_COLOR)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, NEXT_TEXT_SP)
            includeFontPadding = false
            maxLines = 1
            fontFeatureSettings = "tnum"
            setShadowLayer(SHADOW_RADIUS, 0f, SHADOW_DY, SHADOW_COLOR)
            visibility = View.GONE
        }

        liveActionView = TextView(context).apply {
            val tv = context.isTv()
            text = if (tv) LIVE_HINT_TV else LIVE_ACTION_TOUCH
            setTextColor(if (tv) NEXT_TAG_COLOR else BADGE_TEXT_COLOR)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, if (tv) LIVE_HINT_TV_SP else BADGE_TEXT_SP)
            includeFontPadding = false
            maxLines = 1
            gravity = Gravity.CENTER
            isFocusable = false
            visibility = View.GONE
            if (tv) {
                setShadowLayer(SHADOW_RADIUS, 0f, SHADOW_DY, SHADOW_COLOR)
            } else {
                // 手机端采用与顶部画质/回看标签统一的深底圆角样式（无描边），任何亮暗画面都清晰可点
                setPadding(context.dp(LIVE_TAG_H_PADDING_DP), 0, context.dp(LIVE_TAG_H_PADDING_DP), 0)
                background = liveActionBackground
                isClickable = true
                attachTouchPressScale(0.94f)
                setOnClickListener { onLivePillTapped?.invoke() }
            }
        }

        nextProgramView = TextView(context).apply {
            setTextColor(NEXT_TITLE_COLOR)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, NEXT_TEXT_SP)
            includeFontPadding = false
            minLines = 1
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setShadowLayer(SHADOW_RADIUS, 0f, SHADOW_DY, SHADOW_COLOR)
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

        val subRowHeight = context.dp(SUB_ROW_MIN_HEIGHT_DP)
        subBarSlot = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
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
                    if (context.isTv()) ViewGroup.LayoutParams.WRAP_CONTENT else subRowHeight,
                ).apply {
                    marginStart = context.dp(16)
                },
            )
        }

        // 手机上「回到直播」无边框、不占额外行高，用副行的 TouchDelegate 扩大点击热区，
        // 与 bottomBar 上挂给进度条的 TouchDelegate 互不干扰
        if (!isTvDevice) {
            var lastLiveL = Int.MIN_VALUE
            var lastLiveT = Int.MIN_VALUE
            var lastLiveR = Int.MIN_VALUE
            var lastLiveB = Int.MIN_VALUE
            var lastLiveVisible = false
            liveActionView.addOnLayoutChangeListener { _, l, t, r, b, _, _, _, _ ->
                val visible = liveActionView.visibility == View.VISIBLE && r > l
                if (visible == lastLiveVisible && l == lastLiveL && t == lastLiveT && r == lastLiveR && b == lastLiveB) {
                    return@addOnLayoutChangeListener
                }
                lastLiveVisible = visible
                lastLiveL = l
                lastLiveT = t
                lastLiveR = r
                lastLiveB = b
                if (visible) {
                    val hPad = context.dp(12)
                    val vPad = context.dp(10)
                    subBarSlot.touchDelegate = TouchDelegate(Rect(l - hPad, t - vPad, r + hPad, b + vPad), liveActionView)
                } else {
                    subBarSlot.touchDelegate = null
                }
            }
        }

        // 进度条只有 4dp 高，触摸热区朝上下放宽；向下留到副行之前，避免跟「回到直播」抢点
        var lastBarL = Int.MIN_VALUE
        var lastBarT = Int.MIN_VALUE
        var lastBarR = Int.MIN_VALUE
        var lastBarB = Int.MIN_VALUE
        progressBar.addOnLayoutChangeListener { _, l, t, r, b, _, _, _, _ ->
            if (l == lastBarL && t == lastBarT && r == lastBarR && b == lastBarB) {
                return@addOnLayoutChangeListener
            }
            lastBarL = l
            lastBarT = t
            lastBarR = r
            lastBarB = b
            val topPad = context.dp(BAR_TOUCH_TOP_PAD_DP)
            val bottomPad = context.dp(BAR_TOUCH_BOTTOM_PAD_DP)
            val hitRect = Rect(l, t - topPad, r, b + bottomPad)
            (progressBar.parent as? View)?.touchDelegate = TouchDelegate(hitRect, progressBar)
        }

        bottomBar = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = bottomScrim
            // 圆球凸出细进度条上下：别把越界的圆球裁掉
            clipChildren = false
            addView(
                programRow,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ),
            )
            addView(
                progressBar,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    context.dp(PROGRESS_HEIGHT_DP),
                ).apply {
                    topMargin = context.dp(10)
                },
            )
            addView(
                subBarSlot,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply {
                    topMargin = context.dp(9)
                },
            )
            visibility = View.GONE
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
        applyLayoutDensity(1f)
    }

    /** 隐藏态或停靠态关闭顶栏/底栏按钮的 clickable，避免常显时钟下透明控件吞掉点击手势 */
    private fun updateTouchInteractivity() {
        if (context.isTv()) return
        val topInteractive = infoAlpha >= 0.5f && dockFraction >= 0.5f
        channelTrigger.isClickable = topInteractive
        qualityBadgeView.isClickable = topInteractive
        statusBadgeView.isClickable = topInteractive
        liveActionView.isClickable = infoAlpha >= 0.5f
    }

    /** 手机全屏浮层顶栏控件是否可响应点击（收起态与停靠预览态不抢点） */
    private fun canHandleTopTap(): Boolean =
        isShown && !docked && (!clockPersistent || infoAlpha >= 0.5f)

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
     * 设置里的「时间显示」：开着时浮层收起后只把文字条淡掉，右上角那个时钟继续留着。
     *
     * 时钟还是浮层自己那一个（同一个视图、同样的字号和位置，停靠时照样跟着缩小挪位），
     * 所以不会出现两只钟，浮层收放时也不会有跳一下的问题。
     */
    fun setClockPersistent(persistent: Boolean) {
        if (persistent == clockPersistent) return
        cancelInfoAnimation()
        // 切换常显前先把旧的位移/滑出动画全部归零，避免 topBar/leftHeader/bottomBar 停在 ±barSlidePx 位置
        topBar.animate().cancel()
        leftHeader.animate().cancel()
        bottomBar.animate().cancel()
        topBar.translationY = 0f
        leftHeader.translationY = 0f
        bottomBar.translationY = 0f
        clockPersistent = persistent
        if (persistent) {
            renderClock()
            root.animate().cancel()
            root.visibility = View.VISIBLE
            root.alpha = 1f
            if (isShown) {
                applyInfoAlpha(1f)
            } else {
                // 浮层此刻是收起的：只把时钟亮出来，别的保持隐藏
                applyInfoAlpha(0f)
                scheduleMinuteClock()
            }
        } else {
            handler.removeCallbacks(clockTickRunnable)
            // 关掉时浮层还开着的话，文字条可能正淡到一半：直接补满，别停在半透明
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
     * 可拖范围是这档节目的 [片头, min(节目尾, 现在)]；拉到直播边缘（现在 − 60 秒以内）即视为回到正常直播。
     */
    fun beginSeek(targetSec: Long) {
        if (!isSeekable) return
        val prog = displayedProgramCache ?: return
        val now = ProgramGuide.nowSec()
        seekStartAtSec = prog.startAt
        seekEndAtSec = minOf(prog.startAt + prog.durationSec, now)
        if (seekEndAtSec <= seekStartAtSec) return
        seekActive = true
        // 移动/拖动期间浮层不能自己淡掉；进度模式也不许无限期挂着，球冻在旧位置太久会被误提交
        handler.removeCallbacks(autoHideRunnable)
        armSeekIdleTimer()
        applySeek(targetSec)
        render()
    }

    /** 移动圆球（遥控器左右键或拖动途中），目标时刻夹在可拖范围里 */
    fun previewSeek(targetSec: Long) {
        if (!seekActive) return
        armSeekIdleTimer()
        applySeek(targetSec)
    }

    /**
     * 结束进度模式：[committed] 时圆球钉在提交处，盖住旧流还没让位的进度残值，
     * 新流首帧（[dropSeekPreview]）或超时后让位给实际进度；未提交则立刻弹回。
     */
    fun endSeek(committed: Boolean) {
        if (!seekActive) return
        seekActive = false
        handler.removeCallbacks(seekPreviewExpiryRunnable)
        handler.removeCallbacks(seekIdleRunnable)
        if (committed) {
            handler.postDelayed(seekPreviewExpiryRunnable, SEEK_PREVIEW_MAX_MS)
        } else {
            progressBar.setSeekPreview(null)
        }
        lastSeekEffectiveSec = Long.MIN_VALUE
        if (isShown) {
            scheduleAutoHide(MANUAL_DURATION_MS)
            render()
        }
    }

    /**
     * 新流出画了：钉在提交处的圆球让位给实际进度。
     * 页面在首帧回调里调；没 seek 提交过时是空操作。
     */
    fun dropSeekPreview() {
        handler.removeCallbacks(seekPreviewExpiryRunnable)
        if (!progressBar.hasSeekPreview) return
        progressBar.setSeekPreview(null)
        if (isShown) render()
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
        handler.removeCallbacks(seekIdleRunnable)
        handler.postDelayed(seekIdleRunnable, SEEK_IDLE_TIMEOUT_MS)
    }

    private fun applySeek(targetSec: Long) {
        val prog = displayedProgramCache ?: return
        val now = ProgramGuide.nowSec()
        seekEndAtSec = minOf(prog.startAt + prog.durationSec, now)
        val clamped = targetSec.coerceIn(seekStartAtSec, seekEndAtSec)
        // 快进/拖动进入直播边缘（距直播不足 60 秒）时直接吸附到直播位置，明确提示回到正常直播
        val effective = if (isNearLiveEdge(clamped, now)) seekEndAtSec else clamped
        val fraction = ((effective - prog.startAt).toFloat() / prog.durationSec.coerceAtLeast(1L))
            .coerceIn(0f, 1f)
        progressBar.setSeekPreview(fraction)
        if (effective != lastSeekEffectiveSec) {
            lastSeekEffectiveSec = effective
            seekLabelCache = buildSeekLabel(effective, now)
            seekLabelView.text = seekLabelCache
        }
    }

    /** 圆球位置换算回节目时刻，夹进可拖范围 */
    private fun seekTargetForFraction(fraction: Float): Long {
        val prog = displayedProgramCache ?: return seekStartAtSec
        val now = ProgramGuide.nowSec()
        seekEndAtSec = minOf(prog.startAt + prog.durationSec, now)
        val raw = (prog.startAt + (fraction * prog.durationSec).toLong())
            .coerceIn(seekStartAtSec, seekEndAtSec)
        return if (isNearLiveEdge(raw, now)) seekEndAtSec else raw
    }

    /** 目标时刻标签：到直播边时提示「回到直播」，回看区间显示红字时刻 + 距直播时长 */
    private fun buildSeekLabel(targetSec: Long, nowSec: Long): CharSequence {
        if (isNearLiveEdge(targetSec, nowSec)) {
            val sb = SpannableStringBuilder("回到直播")
            sb.setSpan(ForegroundColorSpan(FILL_START_COLOR), 0, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            sb.setSpan(StyleSpan(Typeface.BOLD), 0, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            sb.append("  ")
            val textStart = sb.length
            sb.append("已到达最新进度")
            sb.setSpan(ForegroundColorSpan(NEXT_TITLE_COLOR), textStart, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            return sb
        }
        val tz = TimeZone.getDefault().getOffset(targetSec * 1000L)
        val sb = SpannableStringBuilder(formatClockWithSeconds(targetSec, tz))
        sb.setSpan(ForegroundColorSpan(FILL_START_COLOR), 0, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        sb.setSpan(StyleSpan(Typeface.BOLD), 0, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        val lag = (nowSec - targetSec).coerceAtLeast(0L)
        sb.append("  ")
        val textStart = sb.length
        sb.append(
            when {
                lag < 3600L -> "落后直播 ${lag / 60L} 分钟"
                else -> {
                    val hours = lag / 3600L
                    val minutes = lag % 3600L / 60L
                    if (minutes == 0L) "落后直播 $hours 小时" else "落后直播 $hours 小时 $minutes 分钟"
                }
            },
        )
        sb.setSpan(ForegroundColorSpan(NEXT_TITLE_COLOR), textStart, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        return sb
    }

    /**
     * 手机拖动进度条：按住进度条横向拖即预览，松手立刻从圆球位置生效；
     * 没拖动的轻点原样上交（等价全屏轻点开侧边栏，保持浮层透明时的老手感）。
     */
    private fun handleBarTouch(v: View, ev: MotionEvent): Boolean {
        // 停靠态（侧边栏展开）和常显时钟收起态都不接进度条手势，让轻点透传给侧边栏遮罩收起面板
        if (!isShown || docked || (clockPersistent && infoAlpha < 0.5f)) return false
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                barTouchDownX = ev.x
                barDragging = false
                v.parent?.requestDisallowInterceptTouchEvent(true)
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (v.width <= 0) return true
                if (!barDragging && abs(ev.x - barTouchDownX) > barTouchSlop) {
                    if (!isSeekable) return true
                    val prog = displayedProgramCache ?: return true
                    if (prog.durationSec <= 0L) return true
                    val fraction = (ev.x / v.width.toFloat()).coerceIn(0f, 1f)
                    val target = seekTargetForFraction(fraction)
                    beginSeek(target)
                    if (!seekActive) return true
                    barDragging = true
                    barAtLiveEdge = isNearLiveEdge(target, ProgramGuide.nowSec())
                    v.hapticTick()
                }
                if (barDragging) {
                    val fraction = (ev.x / v.width.toFloat()).coerceIn(0f, 1f)
                    val target = seekTargetForFraction(fraction)
                    val nearLive = isNearLiveEdge(target, ProgramGuide.nowSec())
                    if (nearLive != barAtLiveEdge) {
                        barAtLiveEdge = nearLive
                        v.hapticTick()
                    }
                    previewSeek(target)
                }
                return true
            }
            MotionEvent.ACTION_UP -> {
                v.parent?.requestDisallowInterceptTouchEvent(false)
                if (barDragging && v.width > 0) {
                    val fraction = (ev.x / v.width.toFloat()).coerceIn(0f, 1f)
                    val target = seekTargetForFraction(fraction)
                    barDragging = false
                    barAtLiveEdge = false
                    // 先结束 seek 态再立刻提交，进度条与圆球钉在松手位置并马上切流
                    endSeek(committed = true)
                    onSeekCommitted?.invoke(target)
                } else {
                    if (barDragging) endSeek(committed = false)
                    barDragging = false
                    barAtLiveEdge = false
                    onBarTapped?.invoke()
                }
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                v.parent?.requestDisallowInterceptTouchEvent(false)
                if (barDragging) endSeek(committed = false)
                barDragging = false
                barAtLiveEdge = false
                return true
            }
        }
        return true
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
                animateDockingLayout(
                    targetInset = 0,
                    targetFraction = 1f,
                    durationMs = Motion.DRAWER_CLOSE_MS,
                )
                // 归位落位后再停 1 秒就淡出：面板里已经看过这些信息，不用再占着画面
                scheduleAutoHide(Motion.DRAWER_CLOSE_MS + HOME_LINGER_MS)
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
        animateDockingLayout(
            targetInset = 0,
            targetFraction = 1f,
            durationMs = Motion.DRAWER_SNAP_BACK_MS,
        )
        scheduleAutoHide(Motion.DRAWER_SNAP_BACK_MS + HOME_LINGER_MS)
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
        handler.removeCallbacks(seekPreviewExpiryRunnable)
        handler.removeCallbacks(seekIdleRunnable)
        progressBar.setSeekPreview(null)
        if (wasSeeking) onSeekCanceled?.invoke()
        val alreadyHidden = if (clockPersistent) infoAlpha == 0f else root.visibility == View.GONE
        // immediate 是「整层收掉」，常显时钟也要停；不能被上面的 alreadyHidden 提前挡回去
        if (!immediate && !isShown && alreadyHidden) return
        isShown = false
        stopStatusPulse()
        if (immediate) {
            // 页面退后台、停靠位放不下：整层收掉，常显时钟也一起（窗口都看不见了，不留后台计时）
            dockDragging = false
            cancelInfoAnimation()
            handler.removeCallbacks(clockTickRunnable)
            applyInfoAlpha(1f)
            topBar.animate().cancel()
            bottomBar.animate().cancel()
            topBar.translationY = 0f
            leftHeader.translationY = 0f
            bottomBar.translationY = 0f
            root.animate().cancel()
            root.alpha = 0f
            root.visibility = View.GONE
            return
        }
        if (clockPersistent) {
            // 只淡掉文字条和遮罩，右上角的时钟留着；根布局一直是可见的
            root.animate().cancel()
            topBar.animate().cancel()
            topBar.translationY = 0f
            root.alpha = 1f
            root.visibility = View.VISIBLE
            animateInfoAlpha(0f)
            scheduleMinuteClock()
        } else {
            root.animate().cancel()
            topBar.animate().cancel()
            bottomBar.animate().cancel()
            topBar.animate()
                .translationY(-barSlidePx)
                .setDuration(Motion.OVERLAY_FADE_OUT_MS)
                .setInterpolator(Motion.FLUID_IN_OUT)
                .start()
            bottomBar.animate()
                .translationY(barSlidePx)
                .setDuration(Motion.OVERLAY_FADE_OUT_MS)
                .setInterpolator(Motion.FLUID_IN_OUT)
                .start()
            root.animate()
                .alpha(0f)
                .setDuration(Motion.OVERLAY_FADE_OUT_MS)
                .setInterpolator(Motion.FLUID_IN_OUT)
                .withEndAction {
                    if (!isShown) {
                        root.visibility = View.GONE
                        topBar.translationY = 0f
                        bottomBar.translationY = 0f
                    }
                }
                .start()
        }
    }

    fun destroy() {
        handler.removeCallbacksAndMessages(null)
        cancelDockAnimation()
        cancelInfoAnimation()
        stopStatusPulse()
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
        if (clockPersistent) {
            // 根布局里有时钟，不能再整层淡入；只有从「整层收掉」（退后台、停靠位放不下）回来时才补一次淡入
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
        } else if (!wasShown || root.alpha < 1f) {
            leftHeader.translationY = 0f
            topBar.animate().cancel()
            bottomBar.animate().cancel()
            if (!wasShown) {
                topBar.translationY = -barSlidePx
                bottomBar.translationY = barSlidePx
            }
            topBar.animate()
                .translationY(0f)
                .setDuration(Motion.OVERLAY_FADE_IN_MS)
                .setInterpolator(Motion.FLUID_OUT)
                .start()
            bottomBar.animate()
                .translationY(0f)
                .setDuration(Motion.OVERLAY_FADE_IN_MS)
                .setInterpolator(Motion.FLUID_OUT)
                .start()
            root.animate()
                .alpha(1f)
                .setDuration(Motion.OVERLAY_FADE_IN_MS)
                .setInterpolator(Motion.FLUID_OUT)
                .start()
        }
        handler.removeCallbacks(clockTickRunnable)
        handler.removeCallbacks(tickRunnable)
        handler.postDelayed(tickRunnable, TICK_INTERVAL_MS)
    }

    private fun scheduleAutoHide(durationMs: Long) {
        handler.removeCallbacks(autoHideRunnable)
        if (durationMs > 0L) {
            handler.postDelayed(autoHideRunnable, durationMs)
        }
    }

    /** 顶部/底部文字和遮罩的不透明度；时钟不跟着变，常显时只有它留在画面上 */
    private fun applyInfoAlpha(alpha: Float) {
        infoAlpha = alpha
        leftHeader.alpha = alpha
        bottomBar.alpha = alpha
        updateTouchInteractivity()
        if (clockPersistent) {
            val shift = barSlidePx * (1f - alpha)
            leftHeader.translationY = -shift
            bottomBar.translationY = shift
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
        val animator = ValueAnimator.ofFloat(from, target).apply {
            duration = if (entering) Motion.OVERLAY_FADE_IN_MS else Motion.OVERLAY_FADE_OUT_MS
            interpolator = if (entering) Motion.FLUID_OUT else Motion.FLUID_IN_OUT
            addUpdateListener { applyInfoAlpha(it.animatedValue as Float) }
        }
        animator.start()
        infoAnimator = animator
    }

    private fun cancelInfoAnimation() {
        infoAnimator?.cancel()
        infoAnimator = null
    }

    /** 浮层收起后每分钟整点对一次表（用服务器时间），不用一直跑 15 秒的整层刷新 */
    private fun scheduleMinuteClock() {
        handler.removeCallbacks(clockTickRunnable)
        if (!clockPersistent) return
        val nowSec = ProgramGuide.nowSec()
        val toNextMinute = MINUTE_MS - nowSec * 1000L % MINUTE_MS + CLOCK_TICK_SLACK_MS
        handler.postDelayed(clockTickRunnable, toNextMinute)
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
    ) {
        cancelDockAnimation()
        val lp = root.layoutParams as? FrameLayout.LayoutParams ?: return
        val startInset = when (dockedEdge) {
            DockEdge.LEFT -> lp.leftMargin
            DockEdge.RIGHT -> lp.rightMargin
        }
        val startFraction = dockFraction
        if (startInset == targetInset && startFraction == targetFraction) {
            applyDockingLayout()
            return
        }
        dockAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = durationMs
            interpolator = Motion.FLUID_OUT
            addUpdateListener { anim ->
                val t = anim.animatedValue as Float
                setDockLayout(
                    (startInset + (targetInset - startInset) * t).roundToInt(),
                    startFraction + (targetFraction - startFraction) * t,
                )
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    if (dockAnimator === animation) {
                        dockAnimator = null
                        applyDockingLayout()
                    }
                }
            })
            start()
        }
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
     * @param fraction 0 = 停靠（贴右侧、不要遮罩），1 = 全屏铺满；中间值用于停靠和归位的过渡。
     */
    private fun applyLayoutDensity(fraction: Float) {
        val f = fraction.coerceIn(0f, 1f)
        dockFraction = f
        val leftPad = lerpDp(COMPACT_LEFT_PADDING_DP, FULL_H_PADDING_DP, f)
        val rightPad = lerpDp(COMPACT_RIGHT_PADDING_DP, FULL_H_PADDING_DP, f)
        val topPad = lerpDp(COMPACT_TOP_PADDING_DP, TOP_PADDING_DP, f)
        val topTail = lerpDp(COMPACT_TOP_TAIL_DP, FULL_TOP_TAIL_DP, f)
        val bottomHead = lerpDp(COMPACT_BOTTOM_HEAD_DP, FULL_BOTTOM_HEAD_DP, f)
        val bottomPad = lerpDp(COMPACT_BOTTOM_PADDING_DP, BOTTOM_PADDING_DP, f)
        // 始终保留遮罩对象只调 alpha，避免停靠/归位首尾帧反复切换 background 造成闪动
        dockScrimAlpha = (f * 255f).roundToInt()
        applyInfoAlpha(infoAlpha)
        val badgeFill = lerpColor(QUALITY_BADGE_DOCKED_FILL, QUALITY_BADGE_FILL, f)
        qualityBadgeBackground.setColor(badgeFill)
        statusBadgeBackground.setColor(badgeFill)
        liveActionBackground.setColor(badgeFill)
        progressBar.setTrackColor(lerpColor(TRACK_DOCKED_COLOR, TRACK_COLOR, f))
        // 停靠预览态收起顶部「☰」图标（侧边栏已展开）与进度条常驻圆球，保持右侧预览简洁
        menuIconView?.let { icon ->
            icon.visibility = if (f >= 0.5f) View.VISIBLE else View.GONE
            icon.alpha = ((f - 0.5f) * 2f).coerceIn(0f, 1f)
        }
        progressBar.setIdleThumbVisible(f >= 0.5f)
        // 停靠到某侧面板旁时该侧已由面板让开挖孔；展开回全屏时按进度平滑补齐两侧安全区
        val extraLeft = if (dockedEdge == DockEdge.LEFT) (cutoutLeft * f).roundToInt() else cutoutLeft
        val extraRight = if (dockedEdge == DockEdge.RIGHT) (cutoutRight * f).roundToInt() else cutoutRight
        topBar.setPadding(leftPad + extraLeft, topPad + cutoutTop, rightPad + extraRight, topTail)
        bottomBar.setPadding(leftPad + extraLeft, bottomHead, rightPad + extraRight, bottomPad + cutoutBottom)
    }

    private fun lerpDp(compact: Int, full: Int, fraction: Float): Int =
        context.dp((compact + (full - compact) * fraction).roundToInt())

    private fun lerpColor(compact: Int, full: Int, fraction: Float): Int =
        Color.argb(
            (Color.alpha(compact) + (Color.alpha(full) - Color.alpha(compact)) * fraction).roundToInt(),
            (Color.red(compact) + (Color.red(full) - Color.red(compact)) * fraction).roundToInt(),
            (Color.green(compact) + (Color.green(full) - Color.green(compact)) * fraction).roundToInt(),
            (Color.blue(compact) + (Color.blue(full) - Color.blue(compact)) * fraction).roundToInt(),
        )

    private fun render() {
        val channel = currentChannel ?: return
        val now = ProgramGuide.nowSec()
        val tzOffsetMs = TimeZone.getDefault().getOffset(now * 1000L)

        if (renderedChannelName != channel.name) {
            renderedChannelName = channel.name
            channelNameView.text = Typography.format(channel.name)
        }
        renderClock()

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
        updateChannelNameMaxWidth()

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
        renderPrograms(current, next, nowForProgress, tzOffsetMs)
    }

    private fun renderStatusBadge() {
        val hint = loadingHint
        if (!hint.isNullOrEmpty()) {
            statusDotView.visibility = View.GONE
            statusLabelView.setTextColor(STATUS_BADGE_TEXT)
            statusLabelView.text = hint
            statusBadgeView.visibility = View.VISIBLE
            startStatusPulse()
        } else if (catchup != null) {
            // 回看标签与画质标签同高、同圆角、同底色，仅靠红点区分状态，常驻不呼吸
            stopStatusPulse()
            statusDotView.visibility = View.VISIBLE
            statusLabelView.setTextColor(BADGE_TEXT_COLOR)
            statusLabelView.text = CATCHUP_BADGE_TEXT
            statusBadgeView.visibility = View.VISIBLE
        } else {
            stopStatusPulse()
            statusBadgeView.visibility = View.GONE
        }
    }

    /** 与加载封面红杠同节拍的轻量呼吸，慢换台等待时传达“正在连接”的状态 */
    private fun startStatusPulse() {
        val animator = statusPulse ?: ObjectAnimator.ofFloat(statusBadgeView, View.ALPHA, 1f, 0.45f).apply {
            duration = STATUS_PULSE_MS
            repeatCount = ValueAnimator.INFINITE
            repeatMode = ValueAnimator.REVERSE
            interpolator = AccelerateDecelerateInterpolator()
        }.also { statusPulse = it }
        if (!animator.isRunning) {
            statusBadgeView.alpha = 1f
            animator.start()
        }
    }

    private fun stopStatusPulse() {
        statusPulse?.cancel()
        statusBadgeView.alpha = 1f
    }

    /** 只刷新右上角的时间（服务器校对过的），浮层收起后常显时钟靠它每分钟走一格 */
    private fun renderClock() {
        val now = ProgramGuide.nowSec()
        val formatted = ChannelDrawer.formatClock(now, TimeZone.getDefault().getOffset(now * 1000L))
        if (renderedClockText != formatted) {
            renderedClockText = formatted
            clockView.text = formatted
        }
    }

    /** 顶部一行从左到右是「频道名 画质 状态 … 时钟」，名字最多占到其余部分，超出省略 */
    private fun computeChannelNameMaxWidth(): Int {
        val barWidth = topBar.width
        if (barWidth <= 0) return 0
        var reserved = topBar.paddingLeft + topBar.paddingRight + clockView.width + context.dp(16)
        if (menuIconView?.visibility == View.VISIBLE) {
            reserved += context.dp(MENU_ICON_W_DP + MENU_ICON_GAP_DP)
        }
        if (qualityBadgeView.visibility == View.VISIBLE) {
            reserved += qualityBadgeView.width + context.dp(10)
        }
        if (statusBadgeView.visibility == View.VISIBLE) {
            reserved += statusBadgeView.width + context.dp(8)
        }
        return (barWidth - reserved).coerceAtLeast(context.dp(80))
    }

    private fun updateChannelNameMaxWidth() {
        val maxWidth = computeChannelNameMaxWidth()
        if (maxWidth > 0 && channelNameView.maxWidth != maxWidth) {
            channelNameView.maxWidth = maxWidth
        }
    }

    private fun renderPrograms(current: Program?, next: Program?, nowSec: Long, tzOffsetMs: Int) {
        if (current == null && next == null) {
            bottomBar.visibility = View.GONE
            displayedProgramCache = null
            return
        }
        bottomBar.visibility = View.VISIBLE
        (subBarSlot.layoutParams as? LinearLayout.LayoutParams)?.let { lp ->
            val expectedTop = if (current != null) context.dp(9) else 0
            if (lp.topMargin != expectedTop) {
                lp.topMargin = expectedTop
                subBarSlot.layoutParams = lp
            }
        }

        if (current != null) {
            val animateProgress = isShown && bottomBar.visibility == View.VISIBLE && progressBar.visibility == View.VISIBLE
            programRow.visibility = View.VISIBLE
            progressBar.visibility = View.VISIBLE
            displayedProgramCache = current
            if (renderedProgramTitle != current.title) {
                renderedProgramTitle = current.title
                programTitleView.text = Typography.format(current.title)
            }
            // seek 模式里右侧时间位让给操作提示，别被 15 秒的定时刷新盖回去
            val timeText = if (seekActive && isTvDevice) {
                SEEK_HINT_TV
            } else {
                formatTimeRange(current.startAt, current.durationSec, tzOffsetMs)
            }
            if (renderedProgramTime != timeText) {
                renderedProgramTime = timeText
                programTimeView.text = timeText
            }
            progressBar.setProgress(
                computeProgress(current.startAt, current.durationSec, nowSec),
                animate = animateProgress && !seekActive,
            )
        } else {
            progressBar.cancelAnimation()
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
            liveActionView.visibility = View.GONE
        } else {
            seekLabelView.visibility = View.GONE
            if (next != null) {
                val nextTzOffsetMs = TimeZone.getDefault().getOffset(next.startAt * 1000L)
                val nextClock = ChannelDrawer.formatClock(next.startAt, nextTzOffsetMs)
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
            liveActionView.visibility = if (catchup != null) View.VISIBLE else View.GONE
        }
    }

    private fun buildNextLabel(clock: String, title: String): CharSequence {
        val sb = SpannableStringBuilder("下一档  ")
        sb.setSpan(ForegroundColorSpan(NEXT_TAG_COLOR), 0, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        sb.append(clock).append(' ').append(Typography.format(title))
        return sb
    }

    /**
     * 多段缓动羽化遮罩：只在尺寸变化时重建 [LinearGradient]，绘制期零分配，
     * 末端导数趋近于 0，融进亮色天空或暗色夜景时都没有生硬的边界线。
     */
    private class FeatheredScrimDrawable(
        private val colors: IntArray,
        private val stops: FloatArray,
        private val topToBottom: Boolean,
    ) : Drawable() {
        private val paint = Paint(Paint.DITHER_FLAG)
        private var lastTop = Int.MIN_VALUE
        private var lastBottom = Int.MIN_VALUE

        override fun onBoundsChange(bounds: Rect) {
            super.onBoundsChange(bounds)
            val h = bounds.height().toFloat()
            if (h <= 0f) {
                paint.shader = null
                lastTop = Int.MIN_VALUE
                lastBottom = Int.MIN_VALUE
                return
            }
            // 纵向渐变与宽度无关：面板横向停靠/归位时跳过无意义的 LinearGradient 重建
            if (bounds.top == lastTop && bounds.bottom == lastBottom && paint.shader != null) return
            lastTop = bounds.top
            lastBottom = bounds.bottom
            val y0 = if (topToBottom) bounds.top.toFloat() else bounds.bottom.toFloat()
            val y1 = if (topToBottom) bounds.bottom.toFloat() else bounds.top.toFloat()
            paint.shader = LinearGradient(0f, y0, 0f, y1, colors, stops, Shader.TileMode.CLAMP)
        }

        override fun draw(canvas: Canvas) {
            if (paint.shader != null) canvas.drawRect(bounds, paint)
        }

        override fun setAlpha(alpha: Int) {
            if (paint.alpha == alpha) return
            paint.alpha = alpha
            invalidateSelf()
        }

        override fun setColorFilter(colorFilter: ColorFilter?) {
            if (paint.colorFilter == colorFilter) return
            paint.colorFilter = colorFilter
            invalidateSelf()
        }

        // getOpacity 从 API 29 起废弃，但仍是抽象方法，不实现编不过；没有替代写法，replaceWith 留空
        @Deprecated("Deprecated in Java", replaceWith = ReplaceWith(""))
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    }

    /** 手机全屏顶栏左上角极简三横线菜单图标（☰）：带淡淡暗影，亮暗画面下均锐利清晰 */
    private class MenuIconView(context: Context) : View(context) {
        private val density = resources.displayMetrics.density
        private val lineStroke = (1.8f * density).coerceAtLeast(2.2f)
        private val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = MENU_ICON_SHADOW_COLOR
            style = Paint.Style.STROKE
            strokeWidth = lineStroke + 2f * density
            strokeCap = Paint.Cap.ROUND
        }
        private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.STROKE
            strokeWidth = lineStroke
            strokeCap = Paint.Cap.ROUND
        }

        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return
            val pad = shadowPaint.strokeWidth / 2f
            val x1 = (w - pad).coerceAtLeast(pad)
            val yMid = h / 2f
            val yBot = (h - pad).coerceAtLeast(pad)
            // 底部一条略短（78%），视觉更精致轻盈
            val x1Short = pad + (x1 - pad) * 0.78f
            canvas.drawLine(pad, pad, x1, pad, shadowPaint)
            canvas.drawLine(pad, yMid, x1, yMid, shadowPaint)
            canvas.drawLine(pad, yBot, x1Short, yBot, shadowPaint)
            canvas.drawLine(pad, pad, x1, pad, linePaint)
            canvas.drawLine(pad, yMid, x1, yMid, linePaint)
            canvas.drawLine(pad, yBot, x1Short, yBot, linePaint)
        }
    }

    /**
     * 极简央视红微渐变圆角细进度条 + 白圈红圆球（onDraw 零分配）。
     * 圆球平时小号标在当前实际位置；seek（回看进度）模式里放大并挪到目标时刻。
     */
    private class ProgramProgressBar(context: Context) : View(context) {
        private var progress: Float = 0f
        private var targetProgress: Float = 0f
        private var animator: ValueAnimator? = null

        /** seek 中圆球的位置（0f..1f）；null = 跟着实际进度走 */
        private var seekThumbFraction: Float? = null
        private var idleThumbVisible: Boolean = true
        private var seekable: Boolean = false
        private val rect = RectF()
        private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = TRACK_COLOR
            style = Paint.Style.FILL
        }
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = FILL_START_COLOR
            style = Paint.Style.FILL
        }
        private val thumbPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = FILL_START_COLOR
            style = Paint.Style.FILL
        }
        private val thumbRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = THUMB_RING_COLOR
            style = Paint.Style.STROKE
            strokeWidth = context.dp(THUMB_RING_DP).toFloat()
        }
        private val thumbShadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = THUMB_SHADOW_COLOR
            style = Paint.Style.STROKE
            strokeWidth = context.dp(1).toFloat()
        }
        private val idleThumbRadius = context.dp(THUMB_RADIUS_DP).toFloat()
        private val seekThumbRadius = SEEK_THUMB_RADIUS_DP * resources.displayMetrics.density
        private var currentThumbRadius = idleThumbRadius
        private var thumbAnimator: ValueAnimator? = null

        fun setTrackColor(color: Int) {
            if (trackPaint.color == color) return
            trackPaint.color = color
            invalidate()
        }

        fun setIdleThumbVisible(visible: Boolean) {
            if (idleThumbVisible == visible) return
            idleThumbVisible = visible
            invalidate()
        }

        /** 当前节目能否回看：不可回看的节目不画圆球，直观区分 */
        fun setSeekable(value: Boolean) {
            if (seekable == value) return
            seekable = value
            invalidate()
        }

        /** 非空：seek 中，圆球挪到 [fraction] 并平滑放大；null：圆球弹回实际位置、恢复小号 */
        fun setSeekPreview(fraction: Float?) {
            val wasPreview = seekThumbFraction != null
            val isPreview = fraction != null
            seekThumbFraction = fraction
            if (wasPreview != isPreview) {
                animateThumbRadius(if (isPreview) seekThumbRadius else idleThumbRadius)
            }
            invalidate()
        }

        private fun animateThumbRadius(target: Float) {
            thumbAnimator?.cancel()
            if (currentThumbRadius == target) return
            thumbAnimator = ValueAnimator.ofFloat(currentThumbRadius, target).apply {
                duration = Motion.INDICATOR_FADE_MS
                interpolator = Motion.FLUID_SPRING
                addUpdateListener { anim ->
                    currentThumbRadius = anim.animatedValue as Float
                    invalidate()
                }
                start()
            }
        }

        /** 提交 seek 后圆球是否还钉在提交处（见 [setSeekPreview]） */
        val hasSeekPreview: Boolean
            get() = seekThumbFraction != null

        fun setProgress(value: Float, animate: Boolean = false) {
            val clamped = value.coerceIn(0f, 1f)
            if (clamped == targetProgress && animator?.isRunning == true) return
            targetProgress = clamped
            animator?.cancel()
            if (!animate || clamped == progress) {
                progress = clamped
                invalidate()
                return
            }
            animator = ValueAnimator.ofFloat(progress, clamped).apply {
                duration = Motion.PROGRESS_SMOOTH_MS
                interpolator = Motion.FLUID_OUT
                addUpdateListener { anim ->
                    progress = anim.animatedValue as Float
                    invalidate()
                }
                start()
            }
        }

        fun cancelAnimation() {
            animator?.cancel()
            animator = null
            thumbAnimator?.cancel()
            thumbAnimator = null
            currentThumbRadius = if (seekThumbFraction != null) seekThumbRadius else idleThumbRadius
        }

        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return
            val radius = h / 2f
            rect.set(0f, 0f, w, h)
            canvas.drawRoundRect(rect, radius, radius, trackPaint)
            // 红色进度条始终保留当前真实播放进度；拖动/快进时只移动圆球，一眼看清相对直播的偏移
            if (progress > 0f) {
                val fillWidth = (w * progress).coerceAtLeast(h).coerceAtMost(w)
                rect.set(0f, 0f, fillWidth, h)
                canvas.drawRoundRect(rect, radius, radius, fillPaint)
            }
            // 仅支持回看的节目显示圆球（停靠预览态隐藏）；红心白圈+细暗描边，seek 时平滑放大至 7.5dp 更易定位
            val preview = seekThumbFraction
            if (preview != null || (seekable && idleThumbVisible)) {
                val thumbFraction = preview ?: progress
                val r = currentThumbRadius
                val cy = h / 2f
                val cx = (w * thumbFraction).coerceIn(r, (w - r).coerceAtLeast(r))
                canvas.drawCircle(cx, cy, r, thumbPaint)
                canvas.drawCircle(cx, cy, r - thumbRingPaint.strokeWidth / 2f, thumbRingPaint)
                canvas.drawCircle(cx, cy, r + thumbShadowPaint.strokeWidth / 2f, thumbShadowPaint)
            }
        }
    }

    companion object {
        const val DEFAULT_DURATION_MS = 4500L
        const val MANUAL_DURATION_MS = 5000L

        private const val CATCHUP_BADGE_TEXT = "回看中"
        private const val BADGE_HEIGHT_DP = 22
        private const val BADGE_H_PADDING_DP = 8
        private const val STATUS_DOT_DP = 5
        private const val SUB_ROW_MIN_HEIGHT_DP = 22
        private const val LIVE_TAG_H_PADDING_DP = 9
        private const val MENU_ICON_W_DP = 19
        private const val MENU_ICON_H_DP = 15
        private const val MENU_ICON_GAP_DP = 10
        private const val MENU_ICON_SHADOW_COLOR = 0x59000000

        private const val TICK_INTERVAL_MS = 15_000L
        private const val MINUTE_MS = 60_000L
        /** 对齐到下一分钟时多等一点点，免得刚好在整分前一瞬触发、显示上一分钟 */
        private const val CLOCK_TICK_SLACK_MS = 50L
        /** 侧边栏收起、浮层归位落位后还显示多久再淡出 */
        private const val HOME_LINGER_MS = 1000L

        private const val MIN_DOCKED_WIDTH_DP = 240
        private const val FULL_H_PADDING_DP = 32
        private const val COMPACT_LEFT_PADDING_DP = 18
        private const val COMPACT_RIGHT_PADDING_DP = 22
        private const val TOP_PADDING_DP = 20
        private const val COMPACT_TOP_PADDING_DP = 18
        private const val FULL_TOP_TAIL_DP = 56
        private const val COMPACT_TOP_TAIL_DP = 6
        private const val FULL_BOTTOM_HEAD_DP = 72
        private const val COMPACT_BOTTOM_HEAD_DP = 6
        private const val BOTTOM_PADDING_DP = 22
        private const val COMPACT_BOTTOM_PADDING_DP = 18
        private const val PROGRESS_HEIGHT_DP = 4

        private const val CHANNEL_TEXT_SP = 21f
        private const val BAR_SLIDE_DP = 12
        private const val STATUS_PULSE_MS = 1200L
        private const val CLOCK_TEXT_SP = 19f
        private const val BADGE_TEXT_SP = 11.5f
        private const val PROGRAM_TEXT_SP = 18f
        private const val TIME_TEXT_SP = 15f
        private const val NEXT_TEXT_SP = 15f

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

        private const val CLOCK_COLOR = Color.WHITE
        private const val BADGE_TEXT_COLOR = 0xFFE6E6E6.toInt()
        private const val QUALITY_BADGE_FILL = 0xB3000000.toInt()
        private const val QUALITY_BADGE_DOCKED_FILL = 0xFF262626.toInt()
        private const val STATUS_BADGE_TEXT = 0xFFFF4D4F.toInt()

        private const val TIME_TEXT_COLOR = 0xFFD9D9D9.toInt()
        private const val NEXT_TAG_COLOR = 0xFFA6A6A6.toInt()
        private const val NEXT_TITLE_COLOR = 0xFFD9D9D9.toInt()

        private const val TRACK_COLOR = 0x4DFFFFFF
        private const val TRACK_DOCKED_COLOR = 0xFF262626.toInt()
        private const val FILL_START_COLOR = 0xFFFF4D4F.toInt()

        /** 进度条圆球：常态 5dp，拖动/快进态平滑放大至 7.5dp，红心白圈+外侧细暗描边，手指下和 3 米外都醒目 */
        private const val THUMB_RADIUS_DP = 5
        private const val SEEK_THUMB_RADIUS_DP = 7.5f
        private const val THUMB_RING_DP = 2
        private const val THUMB_RING_COLOR = 0xFFFFFFFF.toInt()
        private const val THUMB_SHADOW_COLOR = 0x4D000000
        private const val SEEK_HINT_TV = "左右键调整 · 松手生效 · 返回取消"
        private const val BAR_TOUCH_TOP_PAD_DP = 14
        private const val BAR_TOUCH_BOTTOM_PAD_DP = 8

        /** 提交 seek 后圆球钉在提交处的最长时限（毫秒）：盖住旧流残值，首帧一到就由 [dropSeekPreview] 接管 */
        private const val SEEK_PREVIEW_MAX_MS = 5_000L

        /** 进度模式闲置超时（毫秒）：没人动球就当取消，免得球冻在旧位置被误提交 */
        private const val SEEK_IDLE_TIMEOUT_MS = 60_000L
        private const val LIVE_HINT_TV = "按返回键回到直播"
        private const val LIVE_ACTION_TOUCH = "回到直播"
        private const val LIVE_HINT_TV_SP = 14f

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
            targetSec >= nowSec - IntentSanitizer.CATCHUP_MIN_LAG_SEC

        /** 本地时区的「时:分:秒」，seek 模式下每按一次 ±10 秒都能看清变化 */
        internal fun formatClockWithSeconds(epochSec: Long, tzOffsetMs: Int): String {
            val totalSec = epochSec + tzOffsetMs / 1000L
            val secPerDay = 24 * 3600L
            val secOfDay = (((totalSec % secPerDay) + secPerDay) % secPerDay).toInt()
            val hour = secOfDay / 3600
            val minute = (secOfDay % 3600) / 60
            val second = secOfDay % 60
            return buildString(8) {
                if (hour < 10) append('0')
                append(hour).append(':')
                if (minute < 10) append('0')
                append(minute).append(':')
                if (second < 10) append('0')
                append(second)
            }
        }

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
                val endAt = fallbackStartAt + fallbackDurationSec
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

        /** 起止时间段，如 `20:30 - 22:00`。 */
        internal fun formatTimeRange(startAt: Long, durationSec: Long, tzOffsetMs: Int): String {
            val start = ChannelDrawer.formatClock(startAt, tzOffsetMs)
            val endAt = if (durationSec > 0L && startAt > Long.MAX_VALUE - durationSec) {
                Long.MAX_VALUE
            } else {
                startAt + durationSec.coerceAtLeast(0L)
            }
            val end = ChannelDrawer.formatClock(endAt, tzOffsetMs)
            return "$start - $end"
        }
    }
}
