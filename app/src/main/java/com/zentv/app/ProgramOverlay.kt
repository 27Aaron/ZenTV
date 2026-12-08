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
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.animation.AccelerateDecelerateInterpolator
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.zentv.app.data.Channel
import com.zentv.app.data.Program
import com.zentv.app.data.ProgramGuide
import java.util.TimeZone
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
    private val root: FrameLayout = FrameLayout(context).apply {
        isClickable = false
        isFocusable = false
        visibility = View.GONE
        alpha = 0f
    }
    private val leftHeader: LinearLayout
    private val topBar: LinearLayout
    private val bottomBar: LinearLayout
    private val topScrim = FeatheredScrimDrawable(TOP_SCRIM_COLORS, SCRIM_STOPS, topToBottom = true)
    private val bottomScrim = FeatheredScrimDrawable(BOTTOM_SCRIM_COLORS, SCRIM_STOPS, topToBottom = false)
    private val channelNameView: TextView = TextView(context).apply {
        setTextColor(Color.WHITE)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, CHANNEL_TEXT_SP)
        setTypeface(typeface, Typeface.BOLD)
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        setShadowLayer(SHADOW_RADIUS, 0f, SHADOW_DY, SHADOW_COLOR)
    }
    private val qualityBadgeView: TextView = TextView(context).apply {
        setTextColor(BADGE_TEXT_COLOR)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, BADGE_TEXT_SP)
        maxLines = 1
        gravity = Gravity.CENTER
        setPadding(context.dp(8), context.dp(2), context.dp(8), context.dp(3))
        background = qualityBadgeBackground
        visibility = View.GONE
    }
    private val statusBadgeView: TextView = TextView(context).apply {
        setTextColor(STATUS_BADGE_TEXT)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, BADGE_TEXT_SP)
        maxLines = 1
        gravity = Gravity.CENTER
        setPadding(context.dp(8), context.dp(2), context.dp(8), context.dp(3))
        background = GradientDrawable().apply {
            setColor(STATUS_BADGE_FILL)
            cornerRadius = context.dp(5).toFloat()
        }
        visibility = View.GONE
    }
    private val clockView: TextView
    private val programRow: LinearLayout
    private val programTitleView: TextView
    private val programTimeView: TextView
    private val progressBar: ProgramProgressBar
    private val nextProgramView: TextView

    private var currentChannel: Channel? = null
    private var qualityName: String = ""
    private var loadingHint: String? = null
    private var dockedLeftInset: Int = 0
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
        // ---- 顶部柔和羽化遮罩：左上「频道名 + 画质标签」，右上「时钟」 ----
        leftHeader = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(
                channelNameView,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ),
            )
            addView(
                qualityBadgeView,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply {
                    marginStart = context.dp(10)
                },
            )
            addView(
                statusBadgeView,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply {
                    marginStart = context.dp(8)
                },
            )
        }

        clockView = TextView(context).apply {
            setTextColor(CLOCK_COLOR)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, CLOCK_TEXT_SP)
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
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setShadowLayer(SHADOW_RADIUS, 0f, SHADOW_DY, SHADOW_COLOR)
        }

        programTimeView = TextView(context).apply {
            setTextColor(TIME_TEXT_COLOR)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, TIME_TEXT_SP)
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

        progressBar = ProgramProgressBar(context)

        nextProgramView = TextView(context).apply {
            setTextColor(NEXT_TITLE_COLOR)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, NEXT_TEXT_SP)
            minLines = 1
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setShadowLayer(SHADOW_RADIUS, 0f, SHADOW_DY, SHADOW_COLOR)
        }

        bottomBar = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = bottomScrim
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
                nextProgramView,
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

    /**
     * 设置里的「时间显示」：开着时浮层收起后只把文字条淡掉，右上角那个时钟继续留着。
     *
     * 时钟还是浮层自己那一个（同一个视图、同样的字号和位置，停靠时照样跟着缩小挪位），
     * 所以不会出现两只钟，浮层收放时也不会有跳一下的问题。
     */
    fun setClockPersistent(persistent: Boolean) {
        if (persistent == clockPersistent) return
        clockPersistent = persistent
        cancelInfoAnimation()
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
     * 与左侧选台侧边栏联动：侧边栏展开时停靠在右侧空白区域并常驻；
     * 侧边栏收起时滑回全屏位置（和画面一起「归位」），落位后按常驻时长淡出。
     */
    fun setDocked(isDocked: Boolean, leftInsetPx: Int, channel: Channel?) {
        if (!isDocked) {
            // 收起侧边栏：浮层跟着画面一起从停靠位滑回全屏位，字号、内边距和遮罩一并在 200 ms 里长回来。
            // 停靠时本来就是隐藏的（没有频道、或没地方停），直接恢复布局收掉，不用白滑一趟。
            val wasDocked = docked
            val morphHome = isShown && wasDocked
            docked = false
            dockedLeftInset = 0
            dockDragging = false
            loadingHint = null
            if (morphHome) {
                // 慢换台的加载胶囊只属于停靠态；收起后不该跟着归位动画再挂一程
                stopStatusPulse()
                statusBadgeView.visibility = View.GONE
                animateDockingLayout(
                    targetInset = 0,
                    targetFraction = 1f,
                    durationMs = Motion.DRAWER_CLOSE_MS,
                )
                // 归位落位后再停 1 秒就淡出：侧边栏里已经看过这些信息，不用再占着画面
                scheduleAutoHide(Motion.DRAWER_CLOSE_MS + HOME_LINGER_MS)
            } else {
                cancelDockAnimation()
                applyDockingLayout()
                hide(immediate = false)
            }
            return
        }
        val wasDocked = docked && dockedLeftInset == leftInsetPx
        docked = true
        dockedLeftInset = leftInsetPx
        if (wasDocked) {
            // 已经在停靠位：过渡途中被再要求一次（首帧回调常落在这段时间里）就不打断；
            // 但用户正左滑跟手时更不能把浮层拽回停靠位
            if (dockAnimator?.isRunning != true && !dockDragging) applyDockingLayout()
        } else {
            // 从全宽切到停靠：和画面收缩一起滑过去，别让浮层在滑动中跳一下
            animateDockingLayout(
                targetInset = leftInsetPx,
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
     * 手机全屏向右拉出侧边栏起手：若右侧留得下停靠浮层，先把内容准备好，
     * 随后的 [setDockDragProgress] 会把它从全屏位连续插值到停靠位。
     */
    fun beginPullDock(leftInsetPx: Int, channel: Channel?) {
        dockedLeftInset = leftInsetPx
        if (channel == null || !hasRoomWhenDocked()) return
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

    /** 向右拉出侧边栏没过线、松手退回全屏：浮层滑回全屏位并短暂停留后淡出 */
    fun cancelPullDock() {
        if (!docked) return
        docked = false
        dockedLeftInset = 0
        dockDragging = false
        animateDockingLayout(
            targetInset = 0,
            targetFraction = 1f,
            durationMs = Motion.DRAWER_SNAP_BACK_MS,
        )
        scheduleAutoHide(Motion.DRAWER_SNAP_BACK_MS + HOME_LINGER_MS)
    }

    /**
     * 手机上左滑收起或右滑拉出侧边栏时，浮层跟着手指一起在停靠位与全屏位之间插值（progress 1 = 全屏位）。
     * 拖动期间不逐帧改字号，避免每帧触发文字重排掉帧。
     */
    fun setDockDragProgress(progress: Float) {
        if (!docked || !isShown) return
        val p = progress.coerceIn(0f, 1f)
        dockDragging = true
        cancelDockAnimation()
        setDockLayout((dockedLeftInset * (1f - p)).roundToInt(), p, updateTextSize = false)
    }

    /** 左滑没到收起线、松手退回：浮层跟着画面一起滑回停靠位 */
    fun cancelDockDrag() {
        dockDragging = false
        if (!docked) return
        animateDockingLayout(
            targetInset = dockedLeftInset,
            targetFraction = 0f,
            durationMs = Motion.DRAWER_SNAP_BACK_MS,
        )
    }

    fun hide(immediate: Boolean = false) {
        handler.removeCallbacks(autoHideRunnable)
        handler.removeCallbacks(tickRunnable)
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

    private fun hasRoomWhenDocked(): Boolean {
        val containerWidth = (root.parent as? View)?.width?.takeIf { it > 0 }
            ?: context.resources.displayMetrics.widthPixels
        return containerWidth - dockedLeftInset >= context.dp(MIN_DOCKED_WIDTH_DP)
    }

    private fun applyDockingLayout() {
        cancelDockAnimation()
        setDockLayout(dockedLeftInset, if (docked) 0f else 1f)
    }

    /**
     * 停靠和归位共用：左边距和停靠程度（内边距、遮罩、胶囊底色）一起按同一条丝滑曲线走，
     * 动画途中不逐帧改字号，避免每帧触发文字重排掉帧，落位后精确对齐字号。
     */
    private fun animateDockingLayout(
        targetInset: Int,
        targetFraction: Float,
        durationMs: Long,
    ) {
        cancelDockAnimation()
        val lp = root.layoutParams as? FrameLayout.LayoutParams ?: return
        val startInset = lp.leftMargin
        val startFraction = dockFraction
        if (startInset == targetInset && startFraction == targetFraction) {
            applyDockingLayout()
            return
        }
        // 往停靠位收窄时先切到紧凑字号，防止动画途中宽字挤出右侧；归位时等落位再切回全屏字号
        if (targetFraction < startFraction) {
            applyTextSizes(targetFraction)
        }
        dockAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = durationMs
            interpolator = Motion.FLUID_OUT
            addUpdateListener { anim ->
                val t = anim.animatedValue as Float
                setDockLayout(
                    (startInset + (targetInset - startInset) * t).roundToInt(),
                    startFraction + (targetFraction - startFraction) * t,
                    updateTextSize = false,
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

    /** 一处同时改左边距和停靠程度：逐帧调用时不会出现位置和内边距各走各的 */
    private fun setDockLayout(
        leftMarginPx: Int,
        fraction: Float,
        updateTextSize: Boolean = true,
    ) {
        val lp = root.layoutParams as? FrameLayout.LayoutParams
        if (lp != null && lp.leftMargin != leftMarginPx) {
            lp.leftMargin = leftMarginPx
            root.layoutParams = lp
        }
        applyLayoutDensity(fraction, updateTextSize = updateTextSize)
    }

    /**
     * @param fraction 0 = 停靠（紧凑字号、贴右侧、不要遮罩），1 = 全屏铺满；中间值用于停靠和归位的过渡。
     */
    private fun applyLayoutDensity(fraction: Float, updateTextSize: Boolean = true) {
        val f = fraction.coerceIn(0f, 1f)
        dockFraction = f
        val leftPad = lerpDp(COMPACT_LEFT_PADDING_DP, FULL_H_PADDING_DP, f)
        val rightPad = lerpDp(COMPACT_RIGHT_PADDING_DP, FULL_H_PADDING_DP, f)
        val topPad = lerpDp(COMPACT_TOP_PADDING_DP, TOP_PADDING_DP, f)
        val topTail = lerpDp(COMPACT_TOP_TAIL_DP, FULL_TOP_TAIL_DP, f)
        val bottomHead = lerpDp(COMPACT_BOTTOM_HEAD_DP, FULL_BOTTOM_HEAD_DP, f)
        val bottomPad = lerpDp(COMPACT_BOTTOM_PADDING_DP, BOTTOM_PADDING_DP, f)
        // 停靠时不留羽化遮罩（面板就贴在右边，遮罩只会压暗视频）；归位途中按进度淡回来。
        // 实际透明还要乘上 infoAlpha：常显时钟时浮层收起后遮罩和文字一起淡掉，只留时钟
        dockScrimAlpha = (f * 255f).roundToInt()
        if (dockScrimAlpha > 0) {
            if (topBar.background !== topScrim) topBar.background = topScrim
            if (bottomBar.background !== bottomScrim) bottomBar.background = bottomScrim
        } else {
            if (topBar.background != null) topBar.background = null
            if (bottomBar.background != null) bottomBar.background = null
        }
        applyInfoAlpha(infoAlpha)
        qualityBadgeBackground.setColor(lerpColor(QUALITY_BADGE_DOCKED_FILL, QUALITY_BADGE_FILL, f))
        qualityBadgeView.setTextColor(lerpColor(QUALITY_BADGE_DOCKED_TEXT, BADGE_TEXT_COLOR, f))
        progressBar.setTrackColor(lerpColor(TRACK_DOCKED_COLOR, TRACK_COLOR, f))
        topBar.setPadding(leftPad, topPad, rightPad, topTail)
        bottomBar.setPadding(leftPad, bottomHead, rightPad, bottomPad)

        if (updateTextSize) {
            applyTextSizes(f)
        }
    }

    private fun applyTextSizes(fraction: Float) {
        channelNameView.setTextSize(
            TypedValue.COMPLEX_UNIT_SP,
            lerpSp(CHANNEL_COMPACT_TEXT_SP, CHANNEL_TEXT_SP, fraction),
        )
        clockView.setTextSize(
            TypedValue.COMPLEX_UNIT_SP,
            lerpSp(CLOCK_COMPACT_TEXT_SP, CLOCK_TEXT_SP, fraction),
        )
        programTitleView.setTextSize(
            TypedValue.COMPLEX_UNIT_SP,
            lerpSp(PROGRAM_COMPACT_TEXT_SP, PROGRAM_TEXT_SP, fraction),
        )
    }

    private fun lerpDp(compact: Int, full: Int, fraction: Float): Int =
        context.dp((compact + (full - compact) * fraction).roundToInt())

    private fun lerpSp(compact: Float, full: Float, fraction: Float): Float =
        compact + (full - compact) * fraction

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

        channelNameView.text = channel.name
        renderClock()

        if (qualityName.isNotEmpty()) {
            qualityBadgeView.text = qualityName
            qualityBadgeView.visibility = View.VISIBLE
        } else {
            qualityBadgeView.visibility = View.GONE
        }

        val hint = loadingHint
        if (!hint.isNullOrEmpty()) {
            statusBadgeView.text = hint
            statusBadgeView.visibility = View.VISIBLE
            startStatusPulse()
        } else {
            stopStatusPulse()
            statusBadgeView.visibility = View.GONE
        }
        updateChannelNameMaxWidth()

        val current = ProgramGuide.current(channel.pid, now)
        val next = ProgramGuide.next(channel.pid, now)
        if (next == null) ProgramGuide.ensureNextProgram(channel.pid, now)
        renderPrograms(current, next, now, tzOffsetMs)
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
        clockView.text = ChannelDrawer.formatClock(now, TimeZone.getDefault().getOffset(now * 1000L))
    }

    /** 顶部一行从左到右是「频道名 画质 状态 … 时钟」，名字最多占到其余部分，超出省略 */
    private fun computeChannelNameMaxWidth(): Int {
        val barWidth = topBar.width
        if (barWidth <= 0) return 0
        var reserved = topBar.paddingLeft + topBar.paddingRight + clockView.width + context.dp(16)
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
            return
        }
        bottomBar.visibility = View.VISIBLE

        if (current != null) {
            val animateProgress = isShown && bottomBar.visibility == View.VISIBLE && progressBar.visibility == View.VISIBLE
            programRow.visibility = View.VISIBLE
            progressBar.visibility = View.VISIBLE
            programTitleView.text = current.title
            programTimeView.text = formatTimeRange(current.startAt, current.durationSec, tzOffsetMs)
            progressBar.setProgress(
                computeProgress(current.startAt, current.durationSec, nowSec),
                animate = animateProgress,
            )
        } else {
            progressBar.cancelAnimation()
            programRow.visibility = View.GONE
            progressBar.visibility = View.GONE
        }

        if (next != null) {
            val nextTzOffsetMs = TimeZone.getDefault().getOffset(next.startAt * 1000L)
            val nextClock = ChannelDrawer.formatClock(next.startAt, nextTzOffsetMs)
            nextProgramView.text = buildNextLabel(nextClock, next.title)
            nextProgramView.visibility = View.VISIBLE
            (nextProgramView.layoutParams as? LinearLayout.LayoutParams)?.let { lp ->
                val expectedTop = if (current != null) context.dp(9) else 0
                if (lp.topMargin != expectedTop) {
                    lp.topMargin = expectedTop
                    nextProgramView.layoutParams = lp
                }
            }
        } else {
            // 没有下一档时占位留白而不 GONE，避免切台时节目名与进度条上下跳动。
            // 走到这里 current 一定有值：它和 next 都为空的情况在方法开头就返回了
            nextProgramView.visibility = View.INVISIBLE
            (nextProgramView.layoutParams as? LinearLayout.LayoutParams)?.let { lp ->
                val expectedTop = context.dp(9)
                if (lp.topMargin != expectedTop) {
                    lp.topMargin = expectedTop
                    nextProgramView.layoutParams = lp
                }
            }
        }
    }

    private fun buildNextLabel(clock: String, title: String): CharSequence {
        val sb = SpannableStringBuilder("下一档  ")
        sb.setSpan(ForegroundColorSpan(NEXT_TAG_COLOR), 0, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        sb.append(clock).append(' ').append(title)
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

        override fun onBoundsChange(bounds: Rect) {
            super.onBoundsChange(bounds)
            val h = bounds.height().toFloat()
            if (h <= 0f) {
                paint.shader = null
                return
            }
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

    /** 极简央视红微渐变圆角细进度条（纯展示无拖动手柄，onDraw 零分配）。 */
    private class ProgramProgressBar(context: Context) : View(context) {
        private var progress: Float = 0f
        private var targetProgress: Float = 0f
        private var animator: ValueAnimator? = null
        private val rect = RectF()
        private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = TRACK_COLOR
            style = Paint.Style.FILL
        }
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = FILL_START_COLOR
            style = Paint.Style.FILL
        }

        fun setTrackColor(color: Int) {
            if (trackPaint.color == color) return
            trackPaint.color = color
            invalidate()
        }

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
        }

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            super.onSizeChanged(w, h, oldw, oldh)
            fillPaint.shader = if (w > 0) {
                LinearGradient(
                    0f,
                    0f,
                    w.toFloat(),
                    0f,
                    FILL_START_COLOR,
                    FILL_END_COLOR,
                    Shader.TileMode.CLAMP,
                )
            } else {
                null
            }
        }

        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return
            val radius = h / 2f
            rect.set(0f, 0f, w, h)
            canvas.drawRoundRect(rect, radius, radius, trackPaint)
            if (progress > 0f) {
                val fillWidth = (w * progress).coerceAtLeast(h).coerceAtMost(w)
                rect.set(0f, 0f, fillWidth, h)
                canvas.drawRoundRect(rect, radius, radius, fillPaint)
            }
        }
    }

    companion object {
        const val DEFAULT_DURATION_MS = 4500L
        const val MANUAL_DURATION_MS = 5000L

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

        private const val CHANNEL_TEXT_SP = 25f
        private const val BAR_SLIDE_DP = 12
        private const val STATUS_PULSE_MS = 1200L
        private const val CHANNEL_COMPACT_TEXT_SP = 21f
        private const val CLOCK_TEXT_SP = 23f
        private const val CLOCK_COMPACT_TEXT_SP = 19f
        private const val BADGE_TEXT_SP = 11.5f
        private const val PROGRAM_TEXT_SP = 20f
        private const val PROGRAM_COMPACT_TEXT_SP = 18f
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
        private const val QUALITY_BADGE_DOCKED_TEXT = 0xFFE6E6E6.toInt()
        private const val STATUS_BADGE_TEXT = 0xFFFF4D4F.toInt()
        private const val STATUS_BADGE_FILL = 0xB3000000.toInt()

        private const val TIME_TEXT_COLOR = 0xFFD9D9D9.toInt()
        private const val NEXT_TAG_COLOR = 0xFFA6A6A6.toInt()
        private const val NEXT_TITLE_COLOR = 0xFFD9D9D9.toInt()

        private const val TRACK_COLOR = 0x4DFFFFFF
        private const val TRACK_DOCKED_COLOR = 0xFF262626.toInt()
        private const val FILL_START_COLOR = 0xFFFF4D4F.toInt()
        private const val FILL_END_COLOR = 0xFFFF4D4F.toInt()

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
