package com.zentv.app

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.SoundEffectConstants
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.OverScroller
import android.widget.TextView
import com.zentv.app.data.AspectMode
import com.zentv.app.data.AutoStartMode
import com.zentv.app.data.Channel
import com.zentv.app.data.Channels
import com.zentv.app.data.ClockMode
import com.zentv.app.data.DecoderMode
import com.zentv.app.data.NetSpeedMode
import com.zentv.app.data.ProgramGuide
import com.zentv.app.data.SnapshotLoader
import com.zentv.app.data.ThemeMode
import com.zentv.app.data.YspClient
import com.zentv.app.player.AudioCapability.isPlayable
import java.util.TimeZone
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * 播放页左侧选台侧边栏（配色只用四色：纯黑、品牌红、纯白、中性灰）。
 *
 * - 顶部是分组标签：选中的分组红字加粗，未选中的纯白；红色短底杠标的是光标；
 * - 频道列表是首尾相连的环形滚轮：当前频道固定在正中央，上下露出相邻频道；
 * - 最后一页是设置：[SettingsPanel] 按「画质」等分组展示；
 * - 节目单不在这里：它是播放页右侧的 [GuidePanel]，和这个侧栏互斥。
 */
class ChannelDrawer(
    private val context: Context,
    channels: List<Channel>,
    private val pids: List<String>,
    private val onChannelSelected: (Channel) -> Unit,
    private val onChannelPreview: (Channel) -> Unit,
    /** 手机上滚轮只是浏览（不换台），也告诉页面一声，好提前取流 */
    private val onChannelBrowsed: (Channel) -> Unit = {},
    /** 手机上手指按下某频道行（ACTION_DOWN）：0 ms 抢跑预取，不等抬手点击 */
    private val onChannelTouched: (Channel) -> Unit = {},
    private val onQualitySelected: (YspClient.Definition) -> Unit,
    private val onDecoderModeSelected: (DecoderMode) -> Unit,
    private val onAspectModeSelected: (AspectMode) -> Unit,
    private val onThemeModeSelected: (ThemeMode) -> Unit = {},
    private val onClockModeSelected: (ClockMode) -> Unit,
    private val onNetSpeedModeSelected: (NetSpeedMode) -> Unit,
    private val onAutoStartModeSelected: (AutoStartMode) -> Unit = {},
    /** 设置页「检查更新」：查新版本、下载并安装 */
    private val onUpdateSelected: () -> Unit = {},
    onVisibilityChanged: (Boolean) -> Unit = {},
    /** 收藏状态变化（channel, added）：电视端用来弹出轻提示 */
    private val onFavoriteToggled: (Channel, Boolean) -> Unit = { _, _ -> },
    /** 跟手左滑的进度（0 = 完全展开，1 = 移出屏幕）：播放页按它把右侧画面连续放大 */
    onDragProgress: (Float) -> Unit = {},
    /** 跟手滑动没到收起线、要弹回：播放页把画面退回预览大小 */
    onDragCanceled: () -> Unit = {},
) {

    private val channelByPid: Map<String, Channel> = channels.associateBy { it.pid }
    private val baseGroups: List<String> = Channels.groups(channels)
    private val channelsByGroup: Map<String, List<Channel>> = channels.groupBy { it.group }
    private var favoritePids: List<String> = Channels.favoritePids(context)
    private var favoritePidSet: Set<String> = favoritePids.toHashSet()
    /**
     * 手机：滚轮只是浏览，滚动不换台，点哪一行才换到哪个台，选中样式只标正在播的那个。
     * 电视：遥控器没有「点一下」这个动作，居中那一项就是选中项，滚动即换台。
     */
    private val selectOnTap = !context.isTv()
    /** 频道分组列表：「收藏」常驻首位，无收藏时展示空状态引导 */
    private val groups: List<String> = listOf(FAVORITE_GROUP) + baseGroups

    /** 环形频道滚轮固定 9 个槽位（偏移 -4..+4，长按连滚或大屏高视口下边缘也始终铺满不露黑底） */
    private val wheelSlots = ArrayList<ChannelRow>(WHEEL_SLOT_COUNT)
    private val activePlayingIndicators = ArrayList<PlayingBarsView>()

    private val settingsPanel = SettingsPanel(
        context,
        onSelected = { entry ->
            when (entry) {
                is SettingsEntry.Quality -> onQualitySelected(entry.definition)
                is SettingsEntry.Decoder -> onDecoderModeSelected(entry.mode)
                is SettingsEntry.Aspect -> onAspectModeSelected(entry.mode)
                is SettingsEntry.Theme -> onThemeModeSelected(entry.mode)
                is SettingsEntry.Clock -> onClockModeSelected(entry.mode)
                is SettingsEntry.NetSpeed -> onNetSpeedModeSelected(entry.mode)
                is SettingsEntry.AutoStart -> onAutoStartModeSelected(entry.mode)
                SettingsEntry.Update -> onUpdateSelected()
            }
        },
        onClose = { close() },
        onTabCursor = { onTab ->
            // 短底杠标的是光标：光标在「设置」标签上时杠在标签下，进了选项格就柔和淡出
            updateTabIndicator(animate = true, cursorVisible = !isSettingsTab || onTab)
        },
    )

    private val edgePanel = EdgeDrawerPanel(
        context = context,
        edge = EdgeDrawerPanel.Edge.START,
        onRequestClose = { close() },
        onVisibilityChanged = onVisibilityChanged,
        onDragProgress = onDragProgress,
        onDragCanceled = onDragCanceled,
    )
    private val root: FrameLayout get() = edgePanel
    private val panel: LinearLayout get() = edgePanel.panel
    private val wheelViewport: FrameLayout
    /** 电视端固定在滚轮背面的弹性焦点框（默认居中，按上可移至正数第二行、按下可移至倒数第二行，零重排开销） */
    private val centerFocusFrame: View? = if (selectOnTap) {
        null
    } else {
        View(context).apply {
            background = tvFocusCardDrawable(context, radiusDp = CHANNEL_FOCUS_RADIUS_DP)
            visibility = View.GONE
        }
    }
    /** 「收藏」分组为空时的 Kubai 图标 + 引导文案（零弹窗完成功能发现） */
    private val emptyFavoritesIcon: KubaiIconView = KubaiIconView(
        context,
        KubaiIcons.STAR,
        strokeUnits = 1.6f,
    ).apply {
        setColor(OklchTheme.palette.starOutline)
    }
    private val emptyFavoritesLabel: TextView = TextView(context).apply {
        text = if (selectOnTap) {
            "暂无收藏频道\n轻点频道右侧星标即可添加"
        } else {
            "暂无收藏频道\n选中频道长按确定键即可添加"
        }
        setTextSize(TypedValue.COMPLEX_UNIT_SP, EMPTY_FAV_TEXT_SP)
        setTextColor(OklchTheme.palette.textMuted)
        setLineSpacing(0f, 1.35f)
        gravity = Gravity.CENTER
    }
    private val emptyFavoritesView: LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER_HORIZONTAL
        clipChildren = false
        setPadding(context.dp(Spacing.EMPTY_STATE_H_PAD), 0, context.dp(Spacing.EMPTY_STATE_H_PAD), 0)
        val iconSize = context.dp(EMPTY_STATE_ICON_DP)
        addView(
            emptyFavoritesIcon,
            LinearLayout.LayoutParams(iconSize, iconSize).apply {
                bottomMargin = context.dp(Spacing.EMPTY_STATE_ICON_GAP)
            },
        )
        addView(
            emptyFavoritesLabel,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
        )
        visibility = View.GONE
    }
    private val wheelTrack: FrameLayout = FrameLayout(context).apply {
        clipChildren = false
        clipToPadding = false
    }
    private val edgeFade = EdgeFadeHelper(context.dp(Spacing.WHEEL_EDGE_FADE))
    private val tabRow: LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        isBaselineAligned = false
    }
    private val groupTabs = ArrayList<GroupTab>()
    private val tabIndicator: View = cursorBar(context).apply {
        visibility = View.INVISIBLE
        alpha = 0f
    }
    private var tabIndicatorPositioned = false
    private var centerPress = CENTER_IDLE
    private val centerLongPressRunnable = Runnable {
        if (isOpen && !isSettingsTab && centerPress == CENTER_DOWN) {
            centerPress = CENTER_CONSUMED
            val ch = focusedChannel() ?: return@Runnable
            root.playTvSound(SoundEffectConstants.CLICK)
            toggleChannelFavorite(ch, animateStar = true)
        }
    }

    private val viewConfig = ViewConfiguration.get(context)
    private val touchSlop = viewConfig.scaledTouchSlop
    private val minFlingVelocity = viewConfig.scaledMinimumFlingVelocity
    private val maxFlingVelocity = viewConfig.scaledMaximumFlingVelocity
    private val wheelScroller = OverScroller(context, Motion.FLUID_OUT)
    private var wheelFlingActive = false
    private var wheelFlingLastY = 0
    /** 最近一次滚轮移动方向（+1 向下，-1 向上），用于顺方向前瞻预取缩略图 */
    private var lastWheelScrollDir = 1
    private val wheelFlingRunnable = object : Runnable {
        override fun run() {
            if (!wheelFlingActive) return
            if (!wheelScroller.computeScrollOffset()) {
                onWheelFlingSettled()
                return
            }
            val currY = wheelScroller.currY
            val dy = (currY - wheelFlingLastY).toFloat()
            wheelFlingLastY = currY
            if (dy != 0f) {
                advanceWheelBy(dy)
            }
            if (wheelScroller.isFinished) {
                onWheelFlingSettled()
            } else {
                wheelViewport.postOnAnimation(this)
            }
        }
    }
    private val wheelAlphaUpdater = ValueAnimator.AnimatorUpdateListener { updateWheelSlotAlpha() }
    private val handler = Handler(Looper.getMainLooper())

    /** 侧边栏常驻不收起，进度条自己往前爬：15 秒一格，只动进度，节目跨档才重绑整轮 */
    private val progressTicker = object : Runnable {
        override fun run() {
            if (!isOpen || isSettingsTab) return
            refreshProgress()
            handler.postDelayed(this, PROGRESS_TICK_MS)
        }
    }
    private val repositionRunnable = Runnable { positionWheelSlots() }

    private var activeGroupIndex = 0
    private var activeChannels: List<Channel> = emptyList()
    private var centerChannelIndex = 0
    /** 电视端焦点框相对视口中央的格位偏移（默认 0 居中，可弹性移至 -1 正数第二行 / +1 倒数第二行） */
    private var focusSlotOffset = 0
    private var playingPid: String? = null

    private var lastViewportHeight = -1
    private var lastDensityPanelWidth = -1
    private var lastDensityCutout = -1
    private var lastDensityCompact: Boolean? = null
    private var effectiveRowHeightPx = 0

    /** 不含收藏星槽位时的频道名可用宽度；各行按是否显示星标与音浪动态扣减 */
    private var titleTextWidthNoStar = 0

    /** 设置页排在分组标签之后 */
    private val settingsIndex: Int get() = groups.size

    private val isSettingsTab: Boolean get() = activeGroupIndex == settingsIndex

    val view: View
        get() = root

    val panelWidth: Int
        get() = edgePanel.panelWidth

    val isOpen: Boolean
        get() = edgePanel.isOpen

    init {
        rebuildTabViews()
        val tabBarContainer = FrameLayout(context).apply {
            addView(
                tabRow,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ),
            )
            addView(
                tabIndicator,
                FrameLayout.LayoutParams(
                    context.dp(SHORT_BAR_W_DP),
                    context.dp(SHORT_BAR_H_DP).coerceAtLeast(3),
                    Gravity.BOTTOM or Gravity.START,
                ).apply {
                    bottomMargin = context.dp(
                        if (context.isTv()) Spacing.TAB_INDICATOR_BOTTOM_TV else Spacing.TAB_INDICATOR_BOTTOM_PHONE,
                    )
                },
            )
            addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
                if (isOpen || root.visibility == View.VISIBLE) {
                    updateTabIndicator(
                        animate = false,
                        cursorVisible = !isSettingsTab || settingsPanel.isCursorOnTab,
                    )
                }
            }
        }
        panel.addView(
            tabBarContainer,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = context.dp(Spacing.TAB_BAR_BOTTOM_GAP) },
        )

        repeat(WHEEL_SLOT_COUNT) {
            val row = createChannelRow()
            wheelSlots.add(row)
            wheelTrack.addView(
                row.root,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    rowHeightPx(),
                    Gravity.TOP,
                ),
            )
        }

        wheelViewport = createWheelViewport().apply {
            // 严禁开 clipChildren：否则 wheelTrack 做纵向 translationY 滚动时会被裁在自身位移后的矩形内，
            // 快速滑动时顶部/底部露出大片纯黑断层；改由 outlineProvider=BOUNDS + clipToOutline 按视口本身裁切
            clipChildren = false
            clipToPadding = false
            outlineProvider = ViewOutlineProvider.BOUNDS
            clipToOutline = true
            centerFocusFrame?.let { frame ->
                addView(
                    frame,
                    FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        (rowHeightPx() - context.dp(Spacing.FOCUS_CARD_V_INSET)).coerceAtLeast(1),
                        Gravity.CENTER_VERTICAL,
                    ),
                )
            }
            addView(
                wheelTrack,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                ),
            )
            addView(
                emptyFavoritesView,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.CENTER,
                ),
            )
            addView(
                settingsPanel.view,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                ),
            )
            addOnLayoutChangeListener { _, _, top, _, bottom, _, _, _, _ ->
                val h = bottom - top
                if (h > 0 && h != lastViewportHeight) {
                    lastViewportHeight = h
                    handler.removeCallbacks(repositionRunnable)
                    handler.post(repositionRunnable)
                }
            }
        }
        panel.addView(wheelViewport, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        updateLayoutForScreenWidth()
    }

    private fun advanceWheelBy(dy: Float) {
        val count = activeChannels.size
        if (count <= 1) return
        val allowCircular = count >= MIN_CIRCULAR_ITEMS
        val stepPx = rowHeightPx().toFloat().coerceAtLeast(1f)
        var tx = wheelTrack.translationY + dy
        var delta = 0
        if (allowCircular) {
            while (tx <= -stepPx) {
                tx += stepPx
                delta++
            }
            while (tx >= stepPx) {
                tx -= stepPx
                delta--
            }
        } else {
            while (tx <= -stepPx && centerChannelIndex + delta < count - 1) {
                tx += stepPx
                delta++
            }
            while (tx >= stepPx && centerChannelIndex + delta > 0) {
                tx -= stepPx
                delta--
            }
            val nextIdx = centerChannelIndex + delta
            if (nextIdx <= 0 && tx > 0f) tx = tx.coerceAtMost(stepPx * 0.35f)
            if (nextIdx >= count - 1 && tx < 0f) tx = tx.coerceAtLeast(-stepPx * 0.35f)
        }
        wheelTrack.translationY = tx
        updateWheelSlotAlpha()
        if (delta != 0) {
            wheelViewport.hapticTick()
            shiftCenterChannel(delta, animate = false, preview = !selectOnTap)
        }
    }

    private fun stopWheelFling() {
        if (!wheelFlingActive && wheelScroller.isFinished) return
        wheelFlingActive = false
        wheelViewport.removeCallbacks(wheelFlingRunnable)
        wheelScroller.abortAnimation()
    }

    /** 惯性滑行落定：补齐滑行中跳过网络的可见槽位，并顺方向预取后续行 */
    private fun onWheelFlingSettled() {
        wheelFlingActive = false
        wheelTrack.translationY = 0f
        updateWheelSlotAlpha()
        rebindVisibleThumbnails()
        prefetchAroundCurrentWheel(direction = lastWheelScrollDir, includeAdjacentGroups = false)
    }

    private fun startWheelFling(velocityY: Float): Boolean {
        val count = activeChannels.size
        if (count < MIN_CIRCULAR_ITEMS || abs(velocityY) < minFlingVelocity) return false
        val stepPx = rowHeightPx().toFloat().coerceAtLeast(1f)
        val maxDist = (stepPx * MAX_FLING_ROWS).roundToInt()
        wheelScroller.abortAnimation()
        wheelScroller.fling(0, 0, 0, velocityY.roundToInt(), 0, 0, -maxDist, maxDist)
        val rawFinalY = wheelScroller.finalY
        // 把自然惯性终点吸附到最近的整行格位，松手后一次减速稳稳落位，不做生硬二段回弹
        val totalOffset = wheelTrack.translationY + rawFinalY
        val snappedTotal = (totalOffset / stepPx).roundToInt() * stepPx
        val snappedDeltaY = (snappedTotal - wheelTrack.translationY).roundToInt()
        if (snappedDeltaY == 0) return false
        val duration = (abs(snappedDeltaY) * 2000f / abs(velocityY))
            .roundToInt()
            .coerceIn(Motion.WHEEL_STEP_MS.toInt(), MAX_FLING_MS)
        wheelScroller.abortAnimation()
        wheelScroller.startScroll(0, 0, 0, snappedDeltaY, duration)
        wheelFlingLastY = 0
        wheelFlingActive = true
        val snappedSteps = -(snappedTotal / stepPx).roundToInt()
        if (snappedSteps != 0) {
            lastWheelScrollDir = if (snappedSteps > 0) 1 else -1
            // 落点格位在松手瞬间已确定：提前预拉落点整屏缩略图，滑行途经行只吃缓存不抢线程
            prefetchFlingLandingSnapshots(snappedSteps)
            if (selectOnTap) {
                onChannelBrowsed(activeChannels[circularIndex(centerChannelIndex, snappedSteps, count)])
            }
        }
        wheelViewport.removeCallbacks(wheelFlingRunnable)
        wheelViewport.postOnAnimation(wheelFlingRunnable)
        return true
    }

    /** 触屏在滚轮区上下滑动可无限循环切台（带惯性滑行与磁吸对格），轻点任意行选台 */
    private fun createWheelViewport(): FrameLayout {
        var downY = 0f
        var lastY = 0f
        var dragging = false
        var wheelTracker: VelocityTracker? = null

        fun recycleWheelTracker() {
            wheelTracker?.recycle()
            wheelTracker = null
        }

        fun beginWheelTouch(ev: MotionEvent, startDragging: Boolean) {
            stopWheelFling()
            downY = ev.y
            lastY = ev.y
            dragging = startDragging
            recycleWheelTracker()
            wheelTracker = VelocityTracker.obtain().apply { addMovement(ev) }
        }

        return object : FrameLayout(context) {
            override fun dispatchDraw(canvas: Canvas) {
                val save = canvas.save()
                canvas.clipRect(0, 0, width, height)
                try {
                    super.dispatchDraw(canvas)
                    if (!isSettingsTab && activeChannels.isNotEmpty()) {
                        val count = activeChannels.size
                        val showTop: Boolean
                        val showBottom: Boolean
                        if (count >= MIN_CIRCULAR_ITEMS) {
                            showTop = true
                            showBottom = true
                        } else {
                            val rowH = rowHeightPx().toFloat()
                            val centerTop = (height - rowH) / 2f + wheelTrack.translationY
                            showTop = centerTop - centerChannelIndex * rowH < 0f
                            showBottom = centerTop + (count - centerChannelIndex) * rowH > height.toFloat()
                        }
                        edgeFade.draw(canvas, width, height, showTop = showTop, showBottom = showBottom)
                    }
                } finally {
                    canvas.restoreToCount(save)
                }
            }

            override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
                if (isSettingsTab || activeChannels.size <= 1) return false
                when (ev.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        val wasFlinging = wheelFlingActive
                        beginWheelTouch(ev, startDragging = wasFlinging)
                        if (wasFlinging) {
                            wheelTrack.animate().cancel()
                            return true
                        }
                    }

                    MotionEvent.ACTION_MOVE -> {
                        wheelTracker?.addMovement(ev)
                        if (abs(ev.y - downY) > touchSlop) {
                            dragging = true
                            lastY = ev.y
                            wheelTrack.animate().cancel()
                            return true
                        }
                    }

                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        if (!dragging) recycleWheelTracker()
                    }
                }
                return false
            }

            override fun onTouchEvent(ev: MotionEvent): Boolean {
                if (isSettingsTab || activeChannels.size <= 1) {
                    return super.onTouchEvent(ev)
                }
                val stepPx = rowHeightPx().toFloat().coerceAtLeast(1f)
                when (ev.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        beginWheelTouch(ev, startDragging = false)
                        wheelTrack.animate().cancel()
                        return true
                    }

                    MotionEvent.ACTION_MOVE -> {
                        wheelTracker?.addMovement(ev)
                        val dy = ev.y - lastY
                        lastY = ev.y
                        if (!dragging && abs(ev.y - downY) > touchSlop) dragging = true
                        if (dragging) advanceWheelBy(dy)
                        return true
                    }

                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        if (dragging) {
                            wheelTracker?.addMovement(ev)
                            val flingStarted = if (ev.actionMasked == MotionEvent.ACTION_UP) {
                                wheelTracker?.computeCurrentVelocity(1000, maxFlingVelocity.toFloat())
                                startWheelFling(wheelTracker?.yVelocity ?: 0f)
                            } else {
                                false
                            }
                            if (!flingStarted) {
                                val allowCircular = activeChannels.size >= MIN_CIRCULAR_ITEMS
                                var extra = 0
                                if (wheelTrack.translationY <= -stepPx * 0.45f) {
                                    if (allowCircular || centerChannelIndex < activeChannels.size - 1) extra = 1
                                } else if (wheelTrack.translationY >= stepPx * 0.45f) {
                                    if (allowCircular || centerChannelIndex > 0) extra = -1
                                }
                                if (extra != 0) {
                                    wheelTrack.translationY += extra * stepPx
                                    shiftCenterChannel(extra, animate = false, preview = !selectOnTap)
                                }
                                // 不足 45% 不补切，由下面的动画回到对齐位置
                                wheelTrack.animate()
                                    .translationY(0f)
                                    .setDuration(Motion.WHEEL_STEP_MS)
                                    .setInterpolator(Motion.FLUID_OUT)
                                    .setUpdateListener(wheelAlphaUpdater)
                                    .withEndAction { updateWheelSlotAlpha() }
                                    .start()
                                rebindVisibleThumbnails()
                                prefetchAroundCurrentWheel(direction = lastWheelScrollDir, includeAdjacentGroups = false)
                            }
                        }
                        recycleWheelTracker()
                        dragging = false
                        return true
                    }
                }
                return super.onTouchEvent(ev)
            }
        }
    }

    enum class OpenTab {
        CHANNEL,
        SETTINGS,
    }

    fun open(currentChannel: Channel?, initialTab: OpenTab = OpenTab.CHANNEL) {
        prepareOpen(currentChannel, initialTab)
        edgePanel.animateOpen()
        if (!isSettingsTab) setPlayingAnimationsRunning(true)
    }

    /** 手机全屏向右滑动拉出侧边栏的起手：把面板摆到左边界外、准备好分组内容，等待跟手推进 */
    fun beginPullOpen(currentChannel: Channel?) {
        if (isOpen) return
        prepareOpen(currentChannel)
        edgePanel.beginPullOpen()
    }

    /** 跟手向右拉出进度：[openFraction] 0 = 完全收起，1 = 完全展开 */
    fun updatePullOpen(openFraction: Float) {
        edgePanel.updatePullOpen(openFraction)
    }

    /** 松手决定是否完成拉出；[commit] 为真从当前位置滑到展开，否则弹回屏幕外隐藏 */
    fun finishPullOpen(commit: Boolean) {
        if (isOpen || root.visibility != View.VISIBLE) return
        if (!commit) {
            stopProgressTicker()
            stopPlayingAnimations()
            clearSnapshots()
            settingsPanel.setVisible(false)
        }
        edgePanel.finishPullOpen(commit)
        if (commit) {
            if (!isSettingsTab) setPlayingAnimationsRunning(true)
            updateTabIndicator(
                animate = false,
                cursorVisible = !isSettingsTab || settingsPanel.isCursorOnTab,
            )
        }
    }

    private fun prepareOpen(currentChannel: Channel?, initialTab: OpenTab = OpenTab.CHANNEL) {
        playingPid = currentChannel?.pid
        cancelCenterLongPress()
        syncFavoritesFromStorage()
        activeGroupIndex = when (initialTab) {
            OpenTab.SETTINGS -> settingsIndex
            OpenTab.CHANNEL -> currentChannel?.let { groups.indexOf(it.group) }?.takeIf { it >= 0 }
                ?: defaultGroupIndex(groups, hasFavorites = favoritePids.isNotEmpty())
        }
        updateLayoutForScreenWidth()
        renderActiveGroup()
        ProgramGuide.refresh(context, pids)
    }

    private fun rebuildTabViews() {
        tabRow.removeAllViews()
        groupTabs.clear()
        groups.forEachIndexed { index, group ->
            val tab = createGroupTab(group, index)
            groupTabs += tab
            tabRow.addView(tab.container)
        }
        val settingsTab = createGroupTab("设置", settingsIndex)
        groupTabs += settingsTab
        tabRow.addView(settingsTab.container)
        applyTabDensity()
    }

    private fun syncFavoritesFromStorage() {
        favoritePids = Channels.favoritePids(context).filter { it in channelByPid }
        favoritePidSet = favoritePids.toHashSet()
    }

    private fun toggleChannelFavorite(channel: Channel, animateStar: Boolean) {
        val currentGroupName = if (isSettingsTab) "设置" else groups.getOrNull(activeGroupIndex)
        val added = Channels.toggleFavorite(context, channel.pid)
        syncFavoritesFromStorage()

        if (currentGroupName == FAVORITE_GROUP) {
            val prevFocusedIdx = focusedChannelIndex().coerceAtLeast(0)
            activeChannels = favoriteChannels()
            focusSlotOffset = 0
            updateFocusFramePosition(animate = false)
            if (activeChannels.isEmpty()) {
                stopProgressTicker()
                centerFocusFrame?.visibility = View.GONE
                wheelTrack.visibility = View.GONE
                emptyFavoritesView.visibility = View.VISIBLE
                emptyFavoritesIcon.playEnter()
                bindWheelSlots()
                wheelViewport.invalidate()
            } else {
                centerChannelIndex = prevFocusedIdx.coerceIn(0, (activeChannels.size - 1).coerceAtLeast(0))
                var previewTarget: Channel? = null
                if (!selectOnTap) {
                    focusedChannel()?.let { next ->
                        if (next.pid != playingPid) {
                            playingPid = next.pid
                            previewTarget = next
                        }
                    }
                }
                bindWheelSlots()
                previewTarget?.let { onChannelPreview(it) }
            }
        } else {
            if (animateStar) {
                val showStar = selectOnTap || added
                for (slot in wheelSlots) {
                    if (slot.boundPid == channel.pid) {
                        slot.starView.visibility = if (showStar) View.VISIBLE else View.GONE
                        slot.starView.setStarred(added, animate = true)
                        slot.nameView.setMaxWidthIfChanged(
                            titleMaxWidth(isPlaying = slot.boundPid == playingPid, hasStar = showStar),
                        )
                    }
                }
            } else {
                bindWheelSlots()
            }
        }
        onFavoriteToggled(channel, added)
    }

    private fun favoriteChannels(): List<Channel> =
        favoritePids.mapNotNull { channelByPid[it] }

    /** 节目单到达后就地刷新滚轮上的节目名、时间、进度条与快照 */
    fun refreshPrograms() {
        if (!isOpen || isSettingsTab) return
        bindWheelSlots()
        prefetchAroundCurrentWheel(direction = 0, includeAdjacentGroups = true)
    }

    /**
     * 播放页真的换到别的台了（出画、外部拉起等）：只把「正在播」的标记挪过去，
     * 滚轮停在原地不动——手机点选之后侧边栏不收起，滚动位置要留着让人接着挑。
     */
    fun setPlayingChannel(channel: Channel?) {
        val pid = channel?.pid ?: return
        if (pid == playingPid) return
        playingPid = pid
        if (!isOpen || isSettingsTab) return
        bindWheelSlots()
    }

    fun close(immediate: Boolean = false) {
        cancelCenterLongPress()
        stopProgressTicker()
        stopPlayingAnimations()
        stopWheelFling()
        settingsPanel.setVisible(false)
        wheelTrack.animate().setUpdateListener(null).cancel()
        wheelTrack.translationX = 0f
        wheelTrack.translationY = 0f
        wheelTrack.alpha = 1f
        centerFocusFrame?.animate()?.setUpdateListener(null)?.cancel()
        settingsPanel.view.animate().cancel()
        settingsPanel.view.translationX = 0f
        settingsPanel.view.alpha = 1f
        emptyFavoritesView.animate().cancel()
        emptyFavoritesView.translationX = 0f
        emptyFavoritesView.alpha = 1f
        emptyFavoritesIcon.stopAnimation()
        for (slot in wheelSlots) {
            slot.starView.stopAnimation()
        }
        updateWheelSlotAlpha()
        edgePanel.animateClose(immediate)
    }

    fun destroy() {
        edgePanel.destroy()
        handler.removeCallbacksAndMessages(null)
        stopPlayingAnimations()
        stopWheelFling()
        wheelTrack.animate().setUpdateListener(null).cancel()
        centerFocusFrame?.animate()?.setUpdateListener(null)?.cancel()
        emptyFavoritesView.animate().cancel()
        emptyFavoritesIcon.stopAnimation()
        settingsPanel.destroy()
        tabIndicator.animate().cancel()
        for (slot in wheelSlots) {
            slot.root.animate().cancel()
            slot.starView.animate().cancel()
            slot.starView.stopAnimation()
        }
    }

    /** 退后台或低内存时把缩略图摘掉；图片缓存由 SnapshotLoader.trim 一起释放 */
    fun clearSnapshots() {
        for (slot in wheelSlots) {
            SnapshotLoader.clearTarget(slot.thumbView)
        }
    }

    /** 服务端下发的画质清单交给设置页；不可播的档位（如杜比 AVS 3A）在这里滤掉 */
    fun setDefinitions(list: List<YspClient.Definition>, current: String) {
        settingsPanel.setQualities(list.filter { isPlayable(it) }, current)
    }

    /** 页面确认的解码方式，设置页拿它标当前选项 */
    fun setDecoderMode(mode: DecoderMode) {
        settingsPanel.setDecoderMode(mode)
    }

    fun setAspectMode(mode: AspectMode) {
        settingsPanel.setAspectMode(mode)
    }

    fun setThemeMode(mode: ThemeMode) {
        settingsPanel.setThemeMode(mode)
    }

    internal fun applyTheme(palette: ThemePalette) {
        edgePanel.applyTheme(palette)
        (tabIndicator.background as? ContinuousRoundedDrawable)?.setColor(palette.brand)
        updateGroupTabStyles(animateColor = false)
        val cardRadiusDp = cardRadiusDp(isCompactPanel())
        centerFocusFrame?.background = tvFocusCardDrawable(context, palette, radiusDp = cardRadiusDp)
        emptyFavoritesIcon.setColor(palette.starOutline)
        emptyFavoritesLabel.setTextColor(palette.textMuted)
        for ((slotIndex, slot) in wheelSlots.withIndex()) {
            if (selectOnTap) {
                slot.phonePressBg = pressFeedbackDrawable(
                    context,
                    palette,
                    radiusDp = cardRadiusDp,
                    verticalInsetDp = PHONE_ROW_CARD_V_INSET_DP,
                )
                slot.phonePlayingBg = phonePlayingCardDrawable(
                    context,
                    palette,
                    radiusDp = cardRadiusDp,
                    verticalInsetDp = PHONE_ROW_CARD_V_INSET_DP,
                )
                slot.root.background = slot.phonePressBg
            }
            slot.thumbContainer.setFillColor(palette.thumbPlaceholder)
            slot.thumbContainer.setStroke(1f, palette.thumbBorder)
            slot.playingBars.setColor(palette.brand)
            slot.starView.applyTheme(palette)
            slot.appliedStyleBits = -1
            if (slot.boundChannel != null) {
                applyChannelRowStyle(
                    slot,
                    isPlaying = slot.boundPid == playingPid,
                    isFocused = !selectOnTap && slotIndex == focusedSlotIndex,
                )
            }
        }
        settingsPanel.applyTheme(palette)
        wheelViewport.invalidate()
    }

    fun setClockMode(mode: ClockMode) {
        settingsPanel.setClockMode(mode)
    }

    fun setNetSpeedMode(mode: NetSpeedMode) {
        settingsPanel.setNetSpeedMode(mode)
    }

    fun setAutoStartMode(mode: AutoStartMode) {
        settingsPanel.setAutoStartMode(mode)
    }

    /** 设置页「版本更新」下面的状态行（当前版本 / 新版本 / 下载进度） */
    fun setUpdateState(detail: String, highlight: Boolean) {
        settingsPanel.setUpdateState(detail, highlight)
    }

    fun handleKeyEvent(event: KeyEvent): Boolean {
        if (!isOpen) return false
        if (event.action == KeyEvent.ACTION_DOWN) {
            when (event.keyCode) {
                KeyEvent.KEYCODE_MENU,
                KeyEvent.KEYCODE_ESCAPE,
                -> {
                    if (event.repeatCount == 0) {
                        root.playTvSound(SoundEffectConstants.CLICK)
                        close()
                    }
                    return true
                }

                KeyEvent.KEYCODE_DPAD_LEFT -> {
                    cancelCenterLongPress()
                    if (event.repeatCount == 0) {
                        root.playTvSound(SoundEffectConstants.NAVIGATION_LEFT)
                        moveSideways(-1)
                    }
                    return true
                }

                KeyEvent.KEYCODE_DPAD_RIGHT -> {
                    cancelCenterLongPress()
                    if (event.repeatCount == 0) {
                        root.playTvSound(SoundEffectConstants.NAVIGATION_RIGHT)
                        moveSideways(1)
                    }
                    return true
                }

                KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_CHANNEL_UP -> {
                    cancelCenterLongPress()
                    root.playTvSound(SoundEffectConstants.NAVIGATION_UP)
                    if (isSettingsTab) {
                        settingsPanel.step(-1)
                    } else {
                        stepChannel(-1, rapid = event.repeatCount > 0)
                    }
                    return true
                }

                KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_CHANNEL_DOWN -> {
                    cancelCenterLongPress()
                    root.playTvSound(SoundEffectConstants.NAVIGATION_DOWN)
                    if (isSettingsTab) {
                        settingsPanel.step(1)
                    } else {
                        stepChannel(1, rapid = event.repeatCount > 0)
                    }
                    return true
                }

                KeyEvent.KEYCODE_DPAD_CENTER,
                KeyEvent.KEYCODE_ENTER,
                KeyEvent.KEYCODE_NUMPAD_ENTER,
                -> {
                    if (event.repeatCount == 0) {
                        if (isSettingsTab) {
                            centerPress = CENTER_IDLE
                            root.playTvSound(SoundEffectConstants.CLICK)
                            confirmCurrentSelection()
                        } else {
                            centerPress = CENTER_DOWN
                            handler.removeCallbacks(centerLongPressRunnable)
                            handler.postDelayed(centerLongPressRunnable, LONG_PRESS_FAVORITE_MS)
                        }
                    }
                    return true
                }
            }
        } else if (event.action == KeyEvent.ACTION_UP) {
            when (event.keyCode) {
                KeyEvent.KEYCODE_DPAD_CENTER,
                KeyEvent.KEYCODE_ENTER,
                KeyEvent.KEYCODE_NUMPAD_ENTER,
                -> {
                    handler.removeCallbacks(centerLongPressRunnable)
                    val wasDown = centerPress == CENTER_DOWN
                    centerPress = CENTER_IDLE
                    if (wasDown && !isSettingsTab) {
                        root.playTvSound(SoundEffectConstants.CLICK)
                        confirmCurrentSelection()
                    }
                    return true
                }
            }
        }
        return false
    }

    private fun cancelCenterLongPress() {
        handler.removeCallbacks(centerLongPressRunnable)
        centerPress = CENTER_IDLE
    }

    /** 按确定键：设置页第一下就生效；频道分组收起并换台 */
    private fun confirmCurrentSelection() {
        if (isSettingsTab) {
            settingsPanel.selectFocused()
        } else {
            val ch = focusedChannel() ?: return
            centerFocusFrame?.let { frame ->
                frame.scaleX = 0.975f
                frame.scaleY = 0.975f
                frame.animate()
                    .scaleX(1f)
                    .scaleY(1f)
                    .setDuration(Motion.PRESS_UP_MS)
                    .setInterpolator(Motion.FLUID_SPRING)
                    .start()
            }
            close()
            onChannelSelected(ch)
        }
    }

    private val focusedSlotIndex: Int
        get() = WHEEL_CENTER_SLOT + focusSlotOffset

    private fun maxTvFocusOffset(): Int =
        if (!selectOnTap && wheelViewport.height >= rowHeightPx() * MIN_FLOATING_FOCUS_ROWS) {
            MAX_TV_FOCUS_OFFSET
        } else {
            0
        }

    private fun focusedChannelIndex(): Int {
        val count = activeChannels.size
        if (count == 0) return -1
        return if (count >= MIN_CIRCULAR_ITEMS) {
            circularIndex(centerChannelIndex, focusSlotOffset, count)
        } else {
            (centerChannelIndex + focusSlotOffset).coerceIn(0, count - 1)
        }
    }

    private fun focusedChannel(): Channel? = activeChannels.getOrNull(focusedChannelIndex())

    private fun updateFocusFramePosition(animate: Boolean, durationMs: Long = Motion.WHEEL_STEP_MS) {
        val frame = centerFocusFrame ?: return
        val targetY = focusSlotOffset * rowHeightPx().toFloat()
        frame.animate().setUpdateListener(null).cancel()
        if (animate) {
            frame.animate()
                .translationY(targetY)
                .setDuration(durationMs)
                .setInterpolator(Motion.FLUID_OUT)
                .setUpdateListener(wheelAlphaUpdater)
                .withEndAction { updateWheelSlotAlpha() }
                .start()
        } else {
            frame.translationY = targetY
            updateWheelSlotAlpha()
        }
    }

    /** 频道列表按上下键：电视端优先在正数第二至倒数第二行间滑移焦点框，到边界后由列表平滑循环滚动接管 */
    private fun stepChannel(delta: Int, rapid: Boolean = false) {
        val count = activeChannels.size
        if (count == 0) return
        val slideDurationMs = if (rapid) Motion.WHEEL_RAPID_MS else Motion.WHEEL_STEP_MS
        val step = stepFloatingFocus(
            centerIndex = centerChannelIndex,
            focusOffset = focusSlotOffset,
            delta = delta,
            count = count,
            allowCircular = count >= MIN_CIRCULAR_ITEMS,
            maxFocusOffset = maxTvFocusOffset(),
        )
        if (step == null) {
            bumpWheelEdge(delta)
            return
        }
        val focusMoved = step.focusOffset != focusSlotOffset
        centerChannelIndex = step.centerIndex
        focusSlotOffset = step.focusOffset
        val target = activeChannels[step.focusedIndex]
        playingPid = target.pid
        if (step.wheelDelta != 0) {
            lastWheelScrollDir = if (step.wheelDelta > 0) 1 else -1
            rotateOrBindWheelSlots(step.wheelDelta)
            val stepPx = rowHeightPx().toFloat()
            wheelTrack.animate().cancel()
            val startOffset = (wheelTrack.translationY + step.wheelDelta * stepPx)
                .coerceIn(-stepPx * 2f, stepPx * 2f)
            wheelTrack.translationY = startOffset
            wheelTrack.animate()
                .translationY(0f)
                .setDuration(slideDurationMs)
                .setInterpolator(Motion.FLUID_OUT)
                .setUpdateListener(wheelAlphaUpdater)
                .withEndAction { updateWheelSlotAlpha() }
                .start()
            prefetchAroundCurrentWheel(direction = lastWheelScrollDir, includeAdjacentGroups = false)
        } else {
            activePlayingIndicators.clear()
            for (slotIndex in 0 until WHEEL_SLOT_COUNT) {
                restyleExistingSlot(slotIndex)
            }
        }
        if (focusMoved) {
            updateFocusFramePosition(animate = true, durationMs = slideDurationMs)
        }
        onChannelPreview(target)
    }

    /** 非环形小收藏列表按到首尾尽头时的轻阻尼回弹，与设置页边界反馈统一物理语言 */
    private fun bumpWheelEdge(delta: Int) {
        val bumpPx = -delta * context.dp(Spacing.MOTION_BOUNDARY_BUMP).toFloat()
        wheelTrack.animate().setUpdateListener(null).cancel()
        wheelTrack.animate()
            .translationY(bumpPx)
            .setDuration(WHEEL_EDGE_OUT_MS)
            .setInterpolator(Motion.FLUID_OUT)
            .withEndAction {
                wheelTrack.animate()
                    .translationY(0f)
                    .setDuration(WHEEL_EDGE_BACK_MS)
                    .setInterpolator(Motion.FLUID_SPRING)
                    .start()
            }
            .start()
        centerFocusFrame?.let { frame ->
            val restY = focusSlotOffset * rowHeightPx().toFloat()
            frame.animate().setUpdateListener(null).cancel()
            frame.animate()
                .translationY(restY + bumpPx)
                .setDuration(WHEEL_EDGE_OUT_MS)
                .setInterpolator(Motion.FLUID_OUT)
                .withEndAction {
                    frame.animate()
                        .translationY(restY)
                        .setDuration(WHEEL_EDGE_BACK_MS)
                        .setInterpolator(Motion.FLUID_SPRING)
                        .start()
                }
                .start()
        }
    }

    private fun shiftCenterChannel(
        delta: Int,
        animate: Boolean,
        preview: Boolean,
        slideDurationMs: Long = Motion.WHEEL_STEP_MS,
    ) {
        val count = activeChannels.size
        if (count == 0) return
        val allowCircular = count >= MIN_CIRCULAR_ITEMS
        val nextIndex = if (allowCircular) {
            circularIndex(centerChannelIndex, delta, count)
        } else {
            (centerChannelIndex + delta).coerceIn(0, count - 1)
        }
        if (nextIndex == centerChannelIndex) return
        val actualDelta = if (allowCircular) delta else nextIndex - centerChannelIndex
        lastWheelScrollDir = if (actualDelta > 0) 1 else -1
        centerChannelIndex = nextIndex
        val target = focusedChannel() ?: activeChannels[centerChannelIndex]
        if (preview) playingPid = target.pid
        rotateOrBindWheelSlots(actualDelta)
        if (animate) {
            val stepPx = rowHeightPx().toFloat()
            wheelTrack.animate().cancel()
            val startOffset = (wheelTrack.translationY + actualDelta * stepPx)
                .coerceIn(-stepPx * 2f, stepPx * 2f)
            wheelTrack.translationY = startOffset
            wheelTrack.animate()
                .translationY(0f)
                .setDuration(slideDurationMs)
                .setInterpolator(Motion.FLUID_OUT)
                .setUpdateListener(wheelAlphaUpdater)
                .withEndAction { updateWheelSlotAlpha() }
                .start()
        }
        if (!wheelFlingActive) {
            prefetchAroundCurrentWheel(direction = lastWheelScrollDir, includeAdjacentGroups = false)
        }
        if (preview) {
            onChannelPreview(target)
        } else if (!wheelFlingActive) {
            onChannelBrowsed(target)
        }
    }

    /**
     * 左右键：光标在「设置」标签上时切到相邻标签，和频道分组一样成环。
     * 进了选项格就只在自己那一行里挪，不切分组。
     */
    private fun moveSideways(delta: Int) {
        if (isSettingsTab && !settingsPanel.isCursorOnTab) {
            settingsPanel.moveHorizontal(delta)
        } else {
            switchGroup(delta)
        }
    }

    private fun switchGroup(delta: Int) {
        if (groupTabs.size <= 1) return
        val next = (activeGroupIndex + delta + groupTabs.size) % groupTabs.size
        selectGroup(next, direction = if (delta > 0) 1 else -1)
    }

    /** 切换分组：电视和手机都只翻页不顺手换台，避免从「央视」按右路过「卫视」去「设置」时误切频道 */
    private fun selectGroup(index: Int, direction: Int = 0) {
        val resolvedDir = if (direction != 0) direction else (index - activeGroupIndex).coerceIn(-1, 1)
        activeGroupIndex = index
        renderActiveGroup(transitionDirection = resolvedDir)
    }

    private fun isCompactPanel(): Boolean = edgePanel.isCompactPanel()

    /** 外圆角与缩略图同心（R_outer = R_inner + padding）：TV 常规 20dp/紧凑 14dp，手机紧凑 14dp/宽屏 16dp */
    private fun cardRadiusDp(compact: Boolean): Int = when {
        !selectOnTap -> if (compact) TV_FOCUS_RADIUS_DP else CHANNEL_FOCUS_RADIUS_DP
        compact -> TV_FOCUS_RADIUS_DP
        else -> Spacing.S16
    }

    private fun rowHeightPx(): Int =
        effectiveRowHeightPx.takeIf { it > 0 } ?: context.dp(if (isCompactPanel()) ROW_COMPACT_H_DP else ROW_H_DP)

    private fun rowPaddingStartPx(): Int =
        context.dp(if (selectOnTap) Spacing.CHANNEL_ROW_START_PAD_PHONE else Spacing.CHANNEL_ROW_H_PAD_TV)

    /** 手机端右侧收藏星槽自带 8dp 内边距（含图标留白约 10dp），行末不再叠加右内边距，让左右留白更均衡并多留标题空间 */
    private fun rowPaddingEndPx(): Int =
        if (selectOnTap) 0 else context.dp(Spacing.CHANNEL_ROW_H_PAD_TV)

    private fun starSlotWidthPx(): Int =
        context.dp(if (selectOnTap) PHONE_STAR_SLOT_W_DP else TV_STAR_SLOT_W_DP)

    private fun starSlotReservedWidthPx(): Int =
        starSlotWidthPx() + if (selectOnTap) 0 else context.dp(Spacing.CHANNEL_STAR_GAP_TV)

    private fun titleMaxWidth(isPlaying: Boolean, hasStar: Boolean): Int {
        var width = titleTextWidthNoStar
        if (hasStar) width -= starSlotReservedWidthPx()
        if (isPlaying) width -= context.dp(PlayingBarsView.BARS_SIZE_DP + PlayingBarsView.BARS_MARGIN_START_DP)
        return width.coerceAtLeast(context.dp(Spacing.S48))
    }

    private fun TextView.setMaxWidthIfChanged(px: Int) {
        if (maxWidth != px) maxWidth = px
    }

    /** 屏幕左边缘的挖孔/刘海安全区：面板宽度不变，把左、上、下内边距往里让，并同步滚轮密度 */
    fun setCutoutInsets(left: Int, top: Int, bottom: Int) {
        if (edgePanel.setEdgeCutoutInsets(left, top, bottom)) {
            val prevCompact = lastDensityCompact
            applyWheelDensity()
            if (prevCompact != lastDensityCompact) positionWheelSlots()
        }
    }

    /** 窗口尺寸变化（分屏、折叠屏展开、投屏分辨率切换）时按实际容器宽度重算面板和滚轮尺寸 */
    fun updateLayoutForScreenWidth(availableWidthPx: Int = 0) {
        if (!edgePanel.updateLayoutForScreenWidth(availableWidthPx)) return
        applyWheelDensity()
        positionWheelSlots()
    }

    private fun applyWheelDensity() {
        val pw = panelWidth
        val cut = edgePanel.outerCutoutPx
        val compact = isCompactPanel()
        if (pw == lastDensityPanelWidth && cut == lastDensityCutout && compact == lastDensityCompact) return
        lastDensityPanelWidth = pw
        lastDensityCutout = cut
        lastDensityCompact = compact
        applyTabDensity()
        val thumbW = context.dp(if (compact) THUMB_COMPACT_W_DP else THUMB_W_DP)
        val thumbH = context.dp(if (compact) THUMB_COMPACT_H_DP else THUMB_H_DP)
        val thumbRadius = context.dp(if (compact) THUMB_COMPACT_RADIUS_DP else THUMB_RADIUS_DP).toFloat()
        val cardRadiusDp = cardRadiusDp(compact)
        val cardRadiusPx = context.dp(cardRadiusDp).toFloat()
        val programTopGap = context.dp(if (compact) COMPACT_PROGRAM_TOP_GAP_DP else Spacing.CHANNEL_TEXT_STACK_GAP)
        val timeTopGap = context.dp(if (compact) COMPACT_TIME_TOP_GAP_DP else TIME_TOP_GAP_DP)
        val prevRowH = effectiveRowHeightPx
        val baseRowH = context.dp(if (compact) ROW_COMPACT_H_DP else ROW_H_DP)
        var measuredRowH = baseRowH
        titleTextWidthNoStar = (
            pw -
                edgePanel.horizontalPaddingPx -
                rowPaddingStartPx() -
                rowPaddingEndPx() -
                thumbW -
                context.dp(Spacing.CHANNEL_THUMB_TO_TEXT_GAP)
            ).coerceAtLeast(context.dp(Spacing.S48))
        val palette = OklchTheme.palette
        for (row in wheelSlots) {
            row.thumbContainer.setCornerRadius(thumbRadius)
            (row.thumbContainer.layoutParams as? LinearLayout.LayoutParams)?.let { lp ->
                if (lp.width != thumbW || lp.height != thumbH) {
                    lp.width = thumbW
                    lp.height = thumbH
                    row.thumbContainer.layoutParams = lp
                }
            }
            if (selectOnTap) {
                row.phonePlayingBg?.cornerRadius = cardRadiusPx
                val updatedPressBg = pressFeedbackDrawable(
                    context,
                    palette,
                    radiusDp = cardRadiusDp,
                    verticalInsetDp = PHONE_ROW_CARD_V_INSET_DP,
                )
                val wasPress = row.root.background === row.phonePressBg
                row.phonePressBg = updatedPressBg
                if (wasPress) row.root.background = updatedPressBg
            }
            row.nameView.setTextSize(TypedValue.COMPLEX_UNIT_SP, if (compact) 15.5f else 17.5f)
            val nameMin = row.nameView.lockCjkSingleLineMinHeight()
            val titleMin = maxOf(nameMin, context.dp(PlayingBarsView.BARS_SIZE_DP))
            (row.nameView.parent as? View)?.let { titleRow ->
                if (titleRow.minimumHeight != titleMin) titleRow.minimumHeight = titleMin
            }
            row.nameView.setMaxWidthIfChanged(
                titleMaxWidth(
                    isPlaying = row.playingBars.visibility == View.VISIBLE,
                    hasStar = row.starView.visibility == View.VISIBLE,
                ),
            )
            row.programView.setTextSize(TypedValue.COMPLEX_UNIT_SP, if (compact) 12f else 13f)
            val progMin = row.programView.lockCjkSingleLineMinHeight()
            (row.programView.layoutParams as? LinearLayout.LayoutParams)?.let { lp ->
                if (lp.topMargin != programTopGap) {
                    lp.topMargin = programTopGap
                    row.programView.layoutParams = lp
                }
            }
            // 纯数字起止时间不锁汉字行高，避免多余上下字框留白把三行文字撑出缩略图顶底线；但大字号模式需撑开行高防裁切
            row.timeView.setTextSize(TypedValue.COMPLEX_UNIT_SP, if (compact) 10.5f else 11.5f)
            (row.timeView.layoutParams as? LinearLayout.LayoutParams)?.let { lp ->
                if (lp.topMargin != timeTopGap) {
                    lp.topMargin = timeTopGap
                    row.timeView.layoutParams = lp
                }
            }
            val timeFm = row.timeView.paint.fontMetricsInt
            val timeH = (timeFm.descent - timeFm.ascent).coerceAtLeast(1)
            val neededH = titleMin + programTopGap + progMin + timeTopGap + timeH + context.dp(Spacing.S16)
            if (neededH > measuredRowH) measuredRowH = neededH
        }
        effectiveRowHeightPx = measuredRowH
        val rowH = rowHeightPx()
        for (row in wheelSlots) {
            (row.root.layoutParams as? FrameLayout.LayoutParams)?.let { lp ->
                if (lp.height != rowH) {
                    lp.height = rowH
                    row.root.layoutParams = lp
                }
            }
        }
        centerFocusFrame?.let { frame ->
            (frame.background as? ContinuousRoundedDrawable)?.cornerRadius = cardRadiusPx
            val targetH = (rowH - context.dp(Spacing.FOCUS_CARD_V_INSET)).coerceAtLeast(1)
            (frame.layoutParams as? FrameLayout.LayoutParams)?.let { lp ->
                if (lp.height != targetH) {
                    lp.height = targetH
                    frame.layoutParams = lp
                }
            }
        }
        if (prevRowH > 0 && prevRowH != rowH) positionWheelSlots()
    }

    /** 把全部槽位以视口垂直正中为基准排布（用 translationY 定位，环形轮转槽位时零 requestLayout） */
    private fun positionWheelSlots() {
        val viewportH = wheelViewport.height.takeIf { it > 0 } ?: return
        val rowH = rowHeightPx()
        val centerTop = (viewportH - rowH) / 2
        for ((slotIndex, row) in wheelSlots.withIndex()) {
            val offset = slotIndex - WHEEL_CENTER_SLOT
            val lp = row.root.layoutParams as? FrameLayout.LayoutParams
            if (lp != null && (lp.topMargin != 0 || lp.height != rowH)) {
                lp.topMargin = 0
                lp.height = rowH
                row.root.layoutParams = lp
            }
            row.root.translationY = (centerTop + offset * rowH).toFloat()
        }
        val clampedFocus = focusSlotOffset.coerceIn(-maxTvFocusOffset(), maxTvFocusOffset())
        val focusClamped = clampedFocus != focusSlotOffset
        focusSlotOffset = clampedFocus
        centerFocusFrame?.let { frame ->
            frame.animate().setUpdateListener(null).cancel()
            frame.translationY = focusSlotOffset * rowH.toFloat()
        }
        if (focusClamped) {
            activePlayingIndicators.clear()
            for (slotIndex in 0 until WHEEL_SLOT_COUNT) {
                restyleExistingSlot(slotIndex)
            }
        }
        updateWheelSlotAlpha()
    }

    /**
     * 电视端按距当前焦点框的距离叠一层景深：非聚焦行轻降透明度，随焦点与滚动连续插值；
     * 上下边缘统一交给视口顶底的渐变遮罩平滑淡出，避免边缘行整行突兀变黑留下空洞。
     */
    private fun updateWheelSlotAlpha() {
        if (selectOnTap) return
        val viewportH = wheelViewport.height
        if (viewportH <= 0) return
        val rowH = rowHeightPx().toFloat()
        val centerTop = (viewportH - rowH) / 2f
        val offsetY = wheelTrack.translationY
        val focusTop = centerTop + (centerFocusFrame?.translationY ?: (focusSlotOffset * rowH))
        for ((index, slot) in wheelSlots.withIndex()) {
            val top = centerTop + (index - WHEEL_CENTER_SLOT) * rowH + offsetY
            val distSteps = abs(top - focusTop) / rowH
            val proximity = (1f - distSteps).coerceIn(0f, 1f)
            slot.root.alpha = TV_OUTER_ROW_ALPHA + (1f - TV_OUTER_ROW_ALPHA) * proximity
        }
    }

    private fun setPlayingAnimationsRunning(running: Boolean) {
        for (bars in activePlayingIndicators) {
            bars.setRunning(running)
        }
    }

    private fun stopPlayingAnimations() {
        setPlayingAnimationsRunning(false)
        activePlayingIndicators.clear()
    }

    private fun updateGroupTabStyles(animateColor: Boolean) {
        val palette = OklchTheme.palette
        groupTabs.forEachIndexed { index, tab ->
            // 选中的分组红字加粗；短底杠由共享的 tabIndicator 弹性滑行指示
            val marked = index == activeGroupIndex
            Motion.animateTextColor(tab.label, if (marked) palette.brand else palette.textPrimary, animate = animateColor)
            tab.label.setTypeface(null, if (marked) Typeface.BOLD else Typeface.NORMAL)
        }
    }

    private fun renderActiveGroup(transitionDirection: Int = 0) {
        updateGroupTabStyles(animateColor = transitionDirection != 0)
        updateTabIndicator(
            animate = tabIndicatorPositioned,
            cursorVisible = !isSettingsTab || settingsPanel.isCursorOnTab,
        )

        stopPlayingAnimations()
        stopWheelFling()
        wheelTrack.animate().setUpdateListener(null).cancel()
        wheelTrack.translationX = 0f
        wheelTrack.translationY = 0f
        wheelTrack.alpha = 1f
        focusSlotOffset = 0
        centerFocusFrame?.animate()?.setUpdateListener(null)?.cancel()
        centerFocusFrame?.translationY = 0f
        settingsPanel.view.animate().cancel()
        settingsPanel.view.translationX = 0f
        settingsPanel.view.alpha = 1f
        emptyFavoritesView.animate().cancel()
        emptyFavoritesView.translationX = 0f
        emptyFavoritesView.alpha = 1f

        val enteringView: View
        if (isSettingsTab) {
            stopProgressTicker()
            centerFocusFrame?.visibility = View.GONE
            wheelTrack.visibility = View.GONE
            emptyFavoritesView.visibility = View.GONE
            emptyFavoritesIcon.stopAnimation()
            clearSnapshots()
            settingsPanel.setVisible(true)
            enteringView = settingsPanel.view
        } else {
            settingsPanel.setVisible(false)
            val groupName = groups.getOrNull(activeGroupIndex) ?: return
            activeChannels = if (groupName == FAVORITE_GROUP) {
                favoriteChannels()
            } else {
                channelsByGroup[groupName].orEmpty()
            }
            val empty = activeChannels.isEmpty()
            centerFocusFrame?.visibility = if (empty) View.GONE else View.VISIBLE
            wheelTrack.visibility = if (empty) View.GONE else View.VISIBLE
            emptyFavoritesView.visibility = if (empty) View.VISIBLE else View.GONE
            if (empty) {
                emptyFavoritesIcon.playEnter()
            } else {
                emptyFavoritesIcon.stopAnimation()
            }
            val playingIdx = activeChannels.indexOfFirst { it.pid == playingPid }
            centerChannelIndex = if (playingIdx >= 0) playingIdx else 0
            applyWheelDensity()
            positionWheelSlots()
            bindWheelSlots()
            if (!empty) {
                prefetchAroundCurrentWheel(direction = 0, includeAdjacentGroups = true)
            }
            if (empty) stopProgressTicker() else startProgressTicker()
            enteringView = if (empty) emptyFavoritesView else wheelTrack
        }
        wheelViewport.invalidate()

        if (transitionDirection != 0) {
            enteringView.translationX = transitionDirection * context.dp(Spacing.MOTION_PAGE_SHIFT).toFloat()
            enteringView.alpha = 0f
            enteringView.animate()
                .translationX(0f)
                .alpha(1f)
                .setDuration(Motion.GROUP_SWITCH_MS)
                .setInterpolator(Motion.FLUID_OUT)
                .withLayer()
                .start()
        }
    }

    private fun startProgressTicker() {
        handler.removeCallbacks(progressTicker)
        handler.postDelayed(progressTicker, PROGRESS_TICK_MS)
    }

    private fun stopProgressTicker() {
        handler.removeCallbacks(progressTicker)
    }

    private fun channelForSlot(slotIndex: Int): Channel? {
        val count = activeChannels.size
        if (count == 0) return null
        val offset = slotIndex - WHEEL_CENTER_SLOT
        val itemIdx = if (count >= MIN_CIRCULAR_ITEMS) {
            circularIndex(centerChannelIndex, offset, count)
        } else {
            centerChannelIndex + offset
        }
        return activeChannels.getOrNull(itemIdx)
    }

    /**
     * 只刷新进度条；节目跨档（含连续同名分集）时才重绑整轮，
     * 避免每 15 秒重复格式化时间与触发整轮 TextView 排版。
     */
    private fun refreshProgress() {
        if (activeChannels.isEmpty()) return
        val now = ProgramGuide.nowSec()
        var programChanged = false
        for ((slotIndex, slot) in wheelSlots.withIndex()) {
            val channel = channelForSlot(slotIndex) ?: continue
            val current = ProgramGuide.current(channel.pid, now)
            if (current == null) {
                if (slot.programView.visibility == View.VISIBLE) programChanged = true
                continue
            }
            if (slot.programView.visibility != View.VISIBLE ||
                slot.boundProgramStartAt != current.startAt ||
                slot.programView.tag != current.title
            ) {
                programChanged = true
                continue
            }
            slot.progressBar.setProgress(ProgramOverlay.computeProgress(current.startAt, current.durationSec, now))
        }
        if (programChanged) bindWheelSlots()
    }

    /**
     * 滚动步进小（通常 ±1 格）时环形轮转槽位：只重绑新滑入的行、其余槽位保留已有文字与缩略图，
     * 仅更新中央选中态与音浪，省掉每格整批排版、快照绑定与布局开销。
     */
    private fun rotateOrBindWheelSlots(delta: Int) {
        val count = activeChannels.size
        if (count == 0 || abs(delta) !in 1 until WHEEL_SLOT_COUNT) {
            bindWheelSlots()
            return
        }
        val now = ProgramGuide.nowSec()
        val tzOffsetMs = TimeZone.getDefault().getOffset(now * 1000L)
        if (delta > 0) {
            repeat(delta) { wheelSlots.add(wheelSlots.removeAt(0)) }
        } else {
            repeat(-delta) { wheelSlots.add(0, wheelSlots.removeAt(wheelSlots.lastIndex)) }
        }
        positionWheelSlots()
        activePlayingIndicators.clear()
        val freshRange = if (delta > 0) {
            (WHEEL_SLOT_COUNT - delta) until WHEEL_SLOT_COUNT
        } else {
            0 until -delta
        }
        for (slotIndex in 0 until WHEEL_SLOT_COUNT) {
            if (slotIndex in freshRange) {
                bindSingleSlot(slotIndex, now, tzOffsetMs)
            } else {
                restyleExistingSlot(slotIndex)
            }
        }
    }

    private fun bindWheelSlots() {
        if (activeChannels.isEmpty()) {
            stopPlayingAnimations()
            for (slot in wheelSlots) {
                slot.boundChannel = null
                slot.boundPid = null
                slot.boundProgramStartAt = Long.MIN_VALUE
                slot.root.visibility = View.GONE
                SnapshotLoader.clearTarget(slot.thumbView)
            }
            return
        }
        val now = ProgramGuide.nowSec()
        val tzOffsetMs = TimeZone.getDefault().getOffset(now * 1000L)
        activePlayingIndicators.clear()
        for (slotIndex in 0 until WHEEL_SLOT_COUNT) {
            bindSingleSlot(slotIndex, now, tzOffsetMs)
        }
    }

    private fun bindSingleSlot(slotIndex: Int, now: Long, tzOffsetMs: Int) {
        val slot = wheelSlots[slotIndex]
        val channel = channelForSlot(slotIndex)
        if (channel == null) {
            slot.boundChannel = null
            slot.boundPid = null
            slot.boundProgramStartAt = Long.MIN_VALUE
            slot.root.visibility = View.INVISIBLE
            slot.playingBars.setRunning(false)
            slot.playingBars.visibility = View.GONE
            SnapshotLoader.clearTarget(slot.thumbView)
            return
        }

        val isFocusedSlot = slotIndex == focusedSlotIndex
        val isPlaying = channel.pid == playingPid
        val isFavorite = channel.pid in favoritePidSet
        val showStar = selectOnTap || isFavorite
        slot.boundChannel = channel
        slot.boundPid = channel.pid
        slot.root.visibility = View.VISIBLE
        slot.nameView.text = Typography.format(channel.name)
        slot.starView.visibility = if (showStar) View.VISIBLE else View.GONE
        slot.starView.setStarred(isFavorite, animate = false)
        slot.nameView.setMaxWidthIfChanged(titleMaxWidth(isPlaying, hasStar = showStar))
        syncSlotPlayingBars(slot, isPlaying)

        // 台名与进度条仅在播台标红；电视切分组未换台时聚焦行以纯白粗体落在弹性焦点框内
        applyChannelRowStyle(slot, isPlaying = isPlaying, isFocused = !selectOnTap && isFocusedSlot)

        val current = ProgramGuide.current(channel.pid, now)
        if (current != null) {
            slot.boundProgramStartAt = current.startAt
            slot.programView.tag = current.title
            slot.programView.text = Typography.format(current.title)
            slot.programView.visibility = View.VISIBLE
            slot.timeView.text = ProgramOverlay.formatTimeRange(current.startAt, current.durationSec, tzOffsetMs)
            slot.timeView.visibility = View.VISIBLE
            slot.progressBar.setProgress(ProgramOverlay.computeProgress(current.startAt, current.durationSec, now))
            slot.progressBar.visibility = View.VISIBLE
        } else {
            slot.boundProgramStartAt = Long.MIN_VALUE
            slot.programView.tag = null
            slot.programView.visibility = View.GONE
            slot.timeView.visibility = View.GONE
            slot.progressBar.visibility = View.GONE
        }
        // 快照地址是按频道的实时截图，每档节目都是同一个；没有「正在播」时也照样有图。
        // 高速惯性滑行中只命中内存/本地磁盘，不新发网络，落定后再补齐可见槽位。
        SnapshotLoader.bind(
            slot.thumbView,
            ProgramGuide.snapshotUrl(channel.pid, now),
            allowNetwork = !wheelFlingActive,
        )
    }

    /** 惯性滑行落定或被手指中途按停后，把当前可见 9 槽的缩略图按高优补齐 */
    private fun rebindVisibleThumbnails() {
        if (!isOpen || isSettingsTab || activeChannels.isEmpty()) return
        val now = ProgramGuide.nowSec()
        for (slot in wheelSlots) {
            val pid = slot.boundPid ?: continue
            SnapshotLoader.bind(slot.thumbView, ProgramGuide.snapshotUrl(pid, now), allowNetwork = true)
        }
    }

    /** 惯性甩动起手瞬间预拉落点整屏缩略图，以及落点外侧顺方向 4 行 */
    private fun prefetchFlingLandingSnapshots(snappedSteps: Int) {
        val list = activeChannels
        val count = list.size
        if (count < MIN_CIRCULAR_ITEMS) return
        val landingCenter = circularIndex(centerChannelIndex, snappedSteps, count)
        val dir = if (snappedSteps > 0) 1 else -1
        val now = ProgramGuide.nowSec()
        val urls = LinkedHashSet<String>(WHEEL_SLOT_COUNT + FLING_TAIL_PREFETCH_COUNT)
        for (offset in CENTER_OUT_OFFSETS) {
            val url = ProgramGuide.snapshotUrl(list[circularIndex(landingCenter, offset, count)].pid, now)
            if (url.isNotEmpty()) urls.add(url)
        }
        for (step in (WHEEL_CENTER_SLOT + 1)..(WHEEL_CENTER_SLOT + FLING_TAIL_PREFETCH_COUNT)) {
            val url = ProgramGuide.snapshotUrl(list[circularIndex(landingCenter, dir * step, count)].pid, now)
            if (url.isNotEmpty()) urls.add(url)
        }
        if (urls.isNotEmpty()) SnapshotLoader.prefetch(urls)
    }

    /** 顺着滚动方向预取滚轮外侧邻近行，切分组/开侧边栏时一并预热相邻分组首屏 */
    private fun prefetchAroundCurrentWheel(direction: Int, includeAdjacentGroups: Boolean) {
        val list = activeChannels
        val count = list.size
        val now = ProgramGuide.nowSec()
        val urls = LinkedHashSet<String>(16)
        if (count > 0) {
            val allowCircular = count >= MIN_CIRCULAR_ITEMS
            val offsets = lookaheadOffsets(direction)
            for (offset in offsets) {
                val idx = if (allowCircular) {
                    circularIndex(centerChannelIndex, offset, count)
                } else {
                    centerChannelIndex + offset
                }
                val ch = list.getOrNull(idx) ?: continue
                val url = ProgramGuide.snapshotUrl(ch.pid, now)
                if (url.isNotEmpty()) urls.add(url)
            }
        }
        if (includeAdjacentGroups) {
            val currentGroup = groups.getOrNull(activeGroupIndex)
            for (groupName in groups) {
                if (groupName == currentGroup) continue
                val groupList = if (groupName == FAVORITE_GROUP) {
                    favoriteChannels()
                } else {
                    channelsByGroup[groupName].orEmpty()
                }
                val limit = minOf(groupList.size, ADJACENT_GROUP_PREFETCH_COUNT)
                for (i in 0 until limit) {
                    val url = ProgramGuide.snapshotUrl(groupList[i].pid, now)
                    if (url.isNotEmpty()) urls.add(url)
                }
            }
        }
        if (urls.isNotEmpty()) SnapshotLoader.prefetch(urls)
    }

    private fun restyleExistingSlot(slotIndex: Int) {
        val slot = wheelSlots[slotIndex]
        val channel = slot.boundChannel ?: return
        val isFocusedSlot = slotIndex == focusedSlotIndex
        val isPlaying = channel.pid == playingPid
        val showStar = selectOnTap || channel.pid in favoritePidSet
        slot.nameView.setMaxWidthIfChanged(titleMaxWidth(isPlaying, hasStar = showStar))
        syncSlotPlayingBars(slot, isPlaying)
        applyChannelRowStyle(slot, isPlaying = isPlaying, isFocused = !selectOnTap && isFocusedSlot)
    }

    private fun syncSlotPlayingBars(slot: ChannelRow, isPlaying: Boolean) {
        if (isPlaying) {
            slot.playingBars.visibility = View.VISIBLE
            slot.playingBars.setRunning(isOpen)
            activePlayingIndicators.add(slot.playingBars)
        } else {
            slot.playingBars.setRunning(false)
            slot.playingBars.visibility = View.GONE
        }
    }

    /** 清晰分离「正在播放」与「遥控焦点」：仅在播台名/进度条用品牌红，高亮行节目名与时间采用高对比层级色 */
    private fun applyChannelRowStyle(row: ChannelRow, isPlaying: Boolean, isFocused: Boolean) {
        val styleBits = (if (isPlaying) 1 else 0) or (if (isFocused) 2 else 0)
        if (row.appliedStyleBits == styleBits) return
        row.appliedStyleBits = styleBits
        val palette = OklchTheme.palette
        val highlighted = isPlaying || isFocused
        row.nameView.setTextColor(
            when {
                isPlaying -> palette.brand
                isFocused -> palette.textFocused
                else -> palette.textPrimary
            },
        )
        row.programView.setTextColor(if (highlighted) palette.textOption else palette.textSecondary)
        row.timeView.setTextColor(if (highlighted) palette.textSecondary else palette.textMuted)
        row.progressBar.setFillColor(if (isPlaying) palette.onDarkMediaBrand else MINI_FILL_COLOR)
        if (selectOnTap) {
            val targetBg = if (isPlaying) row.phonePlayingBg else row.phonePressBg
            if (row.root.background !== targetBg) row.root.background = targetBg
        }
    }

    private fun createChannelRow(): ChannelRow {
        val palette = OklchTheme.palette
        val phonePressBg = if (selectOnTap) {
            pressFeedbackDrawable(
                context,
                palette,
                radiusDp = TV_FOCUS_RADIUS_DP,
                verticalInsetDp = PHONE_ROW_CARD_V_INSET_DP,
            )
        } else {
            null
        }
        val phonePlayingBg = if (selectOnTap) {
            phonePlayingCardDrawable(
                context,
                palette,
                radiusDp = TV_FOCUS_RADIUS_DP,
                verticalInsetDp = PHONE_ROW_CARD_V_INSET_DP,
            )
        } else {
            null
        }
        // 子视图（缩略图 / 文案列 / 收藏星）水平并排无重叠：关掉离屏 saveLayer 合成，
        // 避免电视端外围 6 行设 alpha = 0.72f 时每帧申请 6 个 FBO
        val rowRoot = object : LinearLayout(context) {
            override fun hasOverlappingRendering(): Boolean = false
        }.apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isBaselineAligned = false
            clipChildren = false
            isClickable = true
            isFocusable = false
            setPadding(rowPaddingStartPx(), 0, rowPaddingEndPx(), 0)
            if (selectOnTap) background = phonePressBg
        }

        val thumbView = ImageView(context).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
        }
        val thumbBottomShade = View(context).apply {
            background = GradientDrawable(
                GradientDrawable.Orientation.BOTTOM_TOP,
                intArrayOf(0x99000000.toInt(), Color.TRANSPARENT),
            )
        }
        val progressBar = MiniProgressBar(context).apply {
            visibility = View.GONE
        }
        val thumbContainer = ContinuousRoundClipLayout(context, context.dp(THUMB_RADIUS_DP).toFloat()).apply {
            setFillColor(palette.thumbPlaceholder)
            setStroke(1f, palette.thumbBorder)
            addView(
                thumbView,
                FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT),
            )
            addView(
                thumbBottomShade,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    context.dp(Spacing.CHANNEL_THUMB_SHADE_H),
                    Gravity.BOTTOM,
                ),
            )
            addView(
                progressBar,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    context.dp(MINI_PROGRESS_HEIGHT_DP).coerceAtLeast(3),
                    Gravity.BOTTOM,
                ),
            )
        }

        val nameView = context.singleLineText(17.5f, palette.textPrimary, bold = true, ellipsizeEnd = true).apply {
            lockCjkSingleLineMinHeight()
        }
        val playingBars = PlayingBarsView(context, palette.brand).apply {
            visibility = View.GONE
        }
        val titleRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isBaselineAligned = false
            minimumHeight = maxOf(nameView.minimumHeight, context.dp(PlayingBarsView.BARS_SIZE_DP))
            addView(
                nameView,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT),
            )
            addView(
                playingBars,
                LinearLayout.LayoutParams(
                    context.dp(PlayingBarsView.BARS_SIZE_DP),
                    context.dp(PlayingBarsView.BARS_SIZE_DP),
                ).apply {
                    marginStart = context.dp(PlayingBarsView.BARS_MARGIN_START_DP)
                    bottomMargin = context.dp(1)
                },
            )
        }

        val programView = context.singleLineText(13f, palette.textSecondary, ellipsizeEnd = true).apply {
            lockCjkSingleLineMinHeight()
        }
        val timeView = context.singleLineText(11.5f, palette.textMuted).apply {
            fontFeatureSettings = "tnum"
        }

        val textColumn = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            addView(titleRow)
            addView(
                programView,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = context.dp(Spacing.CHANNEL_TEXT_STACK_GAP)
                },
            )
            addView(
                timeView,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = context.dp(TIME_TOP_GAP_DP)
                },
            )
        }

        val starView = FavoriteStarView(context).apply {
            isClickable = selectOnTap
            isFocusable = false
            attachTouchPressScale(0.86f)
        }

        rowRoot.addView(thumbContainer, LinearLayout.LayoutParams(context.dp(THUMB_W_DP), context.dp(THUMB_H_DP)))
        rowRoot.addView(
            textColumn,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = context.dp(Spacing.CHANNEL_THUMB_TO_TEXT_GAP)
            },
        )
        rowRoot.addView(
            starView,
            LinearLayout.LayoutParams(
                starSlotWidthPx(),
                context.dp(if (selectOnTap) PHONE_STAR_SLOT_H_DP else TV_STAR_SLOT_H_DP),
            ).apply {
                if (!selectOnTap) marginStart = context.dp(Spacing.CHANNEL_STAR_GAP_TV)
            },
        )

        val row = ChannelRow(
            rowRoot,
            thumbContainer,
            thumbView,
            progressBar,
            nameView,
            playingBars,
            programView,
            timeView,
            starView,
            phonePressBg = phonePressBg,
            phonePlayingBg = phonePlayingBg,
        )
        // 点击监听只在创建槽位时绑一次，读 row.boundChannel，滚动重绑零 lambda 分配
        rowRoot.setOnClickListener {
            val channel = row.boundChannel ?: return@setOnClickListener
            if (selectOnTap) {
                // 手机上点一下只换台，侧边栏留着接着挑；回全屏走右侧画面、左滑或返回键
                playingPid = channel.pid
                bindWheelSlots()
                onChannelSelected(channel)
            } else {
                close()
                onChannelSelected(channel)
            }
        }
        if (selectOnTap) {
            rowRoot.attachTouchPressScale {
                val channel = row.boundChannel ?: return@attachTouchPressScale
                if (channel.pid != playingPid) onChannelTouched(channel)
            }
            starView.setOnClickListener {
                val channel = row.boundChannel ?: return@setOnClickListener
                it.hapticConfirm()
                toggleChannelFavorite(channel, animateStar = true)
            }
        }
        return row
    }

    /** 把顶部分组栏的红色短底杠平滑滑行到当前分组标签下；光标离开设置标签时柔和淡出 */
    private fun updateTabIndicator(animate: Boolean, cursorVisible: Boolean) {
        val tab = groupTabs.getOrNull(activeGroupIndex) ?: return
        val tabW = tab.container.width
        if (tabW <= 0) return
        val barW = tabIndicator.width.takeIf { it > 0 } ?: context.dp(SHORT_BAR_W_DP)
        val targetX = tab.container.left + (tabW - barW) / 2f
        tabIndicator.animate().cancel()
        if (!cursorVisible) {
            if (animate && tabIndicator.visibility == View.VISIBLE && tabIndicator.alpha > 0f) {
                tabIndicator.animate()
                    .alpha(0f)
                    .setDuration(Motion.INDICATOR_FADE_MS)
                    .setInterpolator(Motion.FLUID_IN_OUT)
                    .withEndAction {
                        if (tabIndicator.alpha == 0f) tabIndicator.visibility = View.INVISIBLE
                    }
                    .start()
            } else {
                tabIndicator.alpha = 0f
                tabIndicator.visibility = View.INVISIBLE
            }
            tabIndicator.translationX = targetX
            tabIndicatorPositioned = true
            return
        }
        if (!animate || !tabIndicatorPositioned) {
            tabIndicator.translationX = targetX
            tabIndicator.alpha = 1f
            tabIndicator.visibility = View.VISIBLE
            tabIndicatorPositioned = true
            return
        }
        val wasHidden = tabIndicator.visibility != View.VISIBLE || tabIndicator.alpha < 0.05f
        if (wasHidden) {
            tabIndicator.translationX = targetX
            tabIndicator.alpha = 0f
            tabIndicator.scaleX = 0.6f
            tabIndicator.visibility = View.VISIBLE
            tabIndicator.animate()
                .alpha(1f)
                .scaleX(1f)
                .setDuration(Motion.INDICATOR_FADE_MS)
                .setInterpolator(Motion.FLUID_OUT)
                .start()
        } else {
            tabIndicator.visibility = View.VISIBLE
            tabIndicator.scaleX = 1f
            tabIndicator.animate()
                .translationX(targetX)
                .alpha(1f)
                .setDuration(Motion.INDICATOR_SLIDE_MS)
                .setInterpolator(Motion.FLUID_SPRING)
                .start()
        }
    }

    private fun applyTabDensity() {
        val sp = if (isCompactPanel() || groupTabs.size >= 5) COMPACT_TAB_TEXT_SP else TAB_TEXT_SP
        for (tab in groupTabs) {
            tab.label.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp)
            tab.label.lockCjkSingleLineMinHeight(reserveBold = true)
        }
    }

    private fun createGroupTab(title: String, index: Int): GroupTab {
        val label = context.singleLineText(TAB_TEXT_SP, OklchTheme.palette.textPrimary).apply {
            text = title
            gravity = Gravity.CENTER
            lockCjkSingleLineMinHeight(reserveBold = true)
        }
        val weight = if (title.length >= 3) WIDE_TAB_WEIGHT else 1f
        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            isFocusable = false
            // 手机端与右侧节目单顶部留白齐平（8dp）并保留充裕触控高度；电视用遥控器保持紧凑高度
            val topPadding = context.dp(if (context.isTv()) Spacing.TAB_TOP_PAD_TV else Spacing.TAB_TOP_PAD_PHONE)
            val bottomPadding = context.dp(
                if (context.isTv()) Spacing.TAB_BOTTOM_PAD_TV else Spacing.TAB_BOTTOM_PAD_PHONE,
            )
            setPadding(0, topPadding, 0, bottomPadding)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, weight)
            addView(label)
            setOnClickListener {
                if (activeGroupIndex != index) selectGroup(index)
            }
        }
        return GroupTab(container, label)
    }

    private class GroupTab(
        val container: LinearLayout,
        val label: TextView,
    )

    private class ChannelRow(
        val root: LinearLayout,
        val thumbContainer: ContinuousRoundClipLayout,
        val thumbView: ImageView,
        val progressBar: MiniProgressBar,
        val nameView: TextView,
        val playingBars: PlayingBarsView,
        val programView: TextView,
        val timeView: TextView,
        val starView: FavoriteStarView,
        var phonePressBg: Drawable? = null,
        var phonePlayingBg: ContinuousRoundedDrawable? = null,
        var boundChannel: Channel? = null,
        var boundPid: String? = null,
        var boundProgramStartAt: Long = Long.MIN_VALUE,
        var appliedStyleBits: Int = -1,
    )

    /** Kubai 线性圆润五角星：未收藏空心描边，已收藏品牌红实心，收藏时播放原版旋 72° 弹簧动效与扩散光环 */
    private class FavoriteStarView(context: Context) : KubaiIconView(context, KubaiIcons.STAR, strokeUnits = 2f) {
        private val density = resources.displayMetrics.density
        private var starred = false
        private var starCenterX = 0f
        private var starCenterY = 0f
        private var starOuterR = 0f
        private var haloProgress = 0f
        private var haloAnimator: ValueAnimator? = null
        private val haloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = OklchTheme.palette.brand
            style = Paint.Style.STROKE
            strokeWidth = (1.5f * density).coerceAtLeast(1.5f)
        }

        init {
            setColor(OklchTheme.palette.starOutline)
        }

        fun applyTheme(palette: ThemePalette) {
            haloPaint.color = palette.brand
            setColor(if (starred) palette.brand else palette.starOutline)
            invalidate()
        }

        fun setStarred(value: Boolean, animate: Boolean) {
            val changed = starred != value
            starred = value
            val palette = OklchTheme.palette
            setFilled(value)
            setColor(if (value) palette.brand else palette.starOutline)
            if (!value || !animate) {
                haloAnimator?.cancel()
                haloAnimator = null
                haloProgress = 0f
                if (!animate) stopAnimation()
            }
            invalidate()
            if (animate && changed) {
                if (value) {
                    play()
                    haloAnimator?.cancel()
                    haloAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
                        duration = STAR_HALO_MS
                        interpolator = Motion.FLUID_OUT
                        addUpdateListener { anim ->
                            haloProgress = anim.animatedFraction
                            invalidate()
                        }
                        start()
                    }
                } else {
                    stopAnimation()
                    animate().cancel()
                    scaleX = 0.85f
                    scaleY = 0.85f
                    animate()
                        .scaleX(1f)
                        .scaleY(1f)
                        .setDuration(Motion.PRESS_UP_MS)
                        .setInterpolator(Motion.FLUID_SPRING)
                        .start()
                }
            }
        }

        override fun onDetachedFromWindow() {
            haloAnimator?.cancel()
            haloAnimator = null
            haloProgress = 0f
            super.onDetachedFromWindow()
        }

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            super.onSizeChanged(w, h, oldw, oldh)
            val iconPx = (STAR_ICON_DP * density).roundToInt()
            val hPad = ((w - iconPx) / 2).coerceAtLeast(0)
            val vPad = ((h - iconPx) / 2).coerceAtLeast(0)
            if (paddingLeft != hPad || paddingTop != vPad || paddingRight != hPad || paddingBottom != vPad) {
                setPadding(hPad, vPad, hPad, vPad)
            }
            starCenterX = w / 2f
            starCenterY = h / 2f
            starOuterR = (STAR_ICON_DP * density) / 2f
        }

        override fun onDrawUnderlay(canvas: Canvas) {
            if (haloProgress in 0.001f..0.999f && starOuterR > 0f) {
                val radius = starOuterR * (0.65f + 0.9f * haloProgress)
                haloPaint.alpha = (STAR_HALO_MAX_ALPHA * (1f - haloProgress)).roundToInt()
                canvas.drawCircle(starCenterX, starCenterY, radius, haloPaint)
            }
        }
    }

    /** 缩略图底部极细进度条（onDraw 零分配）。 */
    private class MiniProgressBar(context: Context) : View(context) {
        private var progress: Float = 0f
        private val trackPaint = Paint().apply { color = MINI_TRACK_COLOR }
        private val fillPaint = Paint().apply { color = Color.WHITE }

        fun setFillColor(color: Int) {
            if (fillPaint.color == color) return
            fillPaint.color = color
            invalidate()
        }

        fun setProgress(value: Float) {
            val clamped = value.coerceIn(0f, 1f)
            if (clamped == progress) return
            progress = clamped
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return
            canvas.drawRect(0f, 0f, w, h, trackPaint)
            if (progress > 0f) {
                canvas.drawRect(0f, 0f, (w * progress).coerceIn(h, w), h, fillPaint)
            }
        }
    }

    companion object {
        private const val CENTER_IDLE = 0
        private const val CENTER_DOWN = 1
        private const val CENTER_CONSUMED = 2

        /** 滚轮惯性滑行上限：最多滑 12 行、不超过 780 ms，尾端减速更柔和 */
        private const val MAX_FLING_ROWS = 12
        private const val MAX_FLING_MS = 780
        private const val PROGRESS_TICK_MS = 15_000L
        private const val MINUTES_PER_DAY = 24 * 60L

        private const val WHEEL_CENTER_SLOT = 4
        private const val WHEEL_SLOT_COUNT = WHEEL_CENTER_SLOT * 2 + 1
        private const val LOOKAHEAD_DIRECTIONAL_COUNT = 6
        private const val LOOKAHEAD_BIDIRECTIONAL_EACH = 4
        private const val FLING_TAIL_PREFETCH_COUNT = 4
        private const val ADJACENT_GROUP_PREFETCH_COUNT = 7
        private val CENTER_OUT_OFFSETS = intArrayOf(0, 1, -1, 2, -2, 3, -3, 4, -4)
        private const val MIN_CIRCULAR_ITEMS = 5
        private const val MAX_TV_FOCUS_OFFSET = 1
        private const val MIN_FLOATING_FOCUS_ROWS = 4
        /** 电视端景深层级：非聚焦行轻降透明度，随焦点与滚动连续插值，同时保持缩略图左缘严格齐平 */
        private const val TV_OUTER_ROW_ALPHA = 0.72f

        private const val ROW_H_DP = 88
        private const val ROW_COMPACT_H_DP = 72
        private const val THUMB_W_DP = 100
        private const val THUMB_H_DP = 56
        private const val THUMB_COMPACT_W_DP = 88
        private const val THUMB_COMPACT_H_DP = 50
        private const val THUMB_RADIUS_DP = 8
        private const val THUMB_COMPACT_RADIUS_DP = 6
        /** 文字栈光学行距：频道名↔节目名形成主次分组，节目名↔纯数字时间紧贴成组并与缩略图顶底齐平 */
        private const val COMPACT_PROGRAM_TOP_GAP_DP = 2
        private const val TIME_TOP_GAP_DP = 2
        private const val COMPACT_TIME_TOP_GAP_DP = 1
        private const val MINI_PROGRESS_HEIGHT_DP = 3
        private const val MINI_TRACK_COLOR = 0x38FFFFFF
        private const val MINI_FILL_COLOR = 0xD9FFFFFF.toInt()
        private const val EMPTY_FAV_TEXT_SP = 15f
        private const val EMPTY_STATE_ICON_DP = 36

        private const val FAVORITE_GROUP = "收藏"
        private const val LONG_PRESS_FAVORITE_MS = 420L
        private const val PHONE_STAR_SLOT_W_DP = 36
        private const val PHONE_STAR_SLOT_H_DP = 36
        private const val TV_STAR_SLOT_W_DP = 24
        private const val TV_STAR_SLOT_H_DP = 24
        private const val STAR_ICON_DP = 20f
        private const val STAR_HALO_MS = 280L
        private const val STAR_HALO_MAX_ALPHA = 0x73
        private const val WHEEL_EDGE_OUT_MS = 65L
        private const val WHEEL_EDGE_BACK_MS = 150L

        private const val TAB_TEXT_SP = 17f
        private const val COMPACT_TAB_TEXT_SP = 14.5f
        private const val WIDE_TAB_WEIGHT = 1.25f
        private const val SHORT_BAR_W_DP = 14
        private const val SHORT_BAR_H_DP = 2

        /** 顶部分组标签短底杠（14×2dp、圆头、品牌红），默认隐藏。 */
        private fun cursorBar(context: Context): View =
            View(context).apply {
                background = roundedFill(OklchTheme.palette.brand, context.dp(2).toFloat())
                visibility = View.INVISIBLE
            }

        /** 收藏分组常驻首位：未指定当前台且尚无收藏时，默认落到首个非空频道分组（央视）而非空白收藏页 */
        internal fun defaultGroupIndex(groups: List<String>, hasFavorites: Boolean): Int {
            if (groups.isEmpty()) return 0
            if (hasFavorites) return 0
            return groups.indexOfFirst { it != FAVORITE_GROUP }.takeIf { it >= 0 } ?: 0
        }

        internal class WheelStepResult(
            val centerIndex: Int,
            val focusOffset: Int,
            val wheelDelta: Int,
            val focusedIndex: Int,
        )

        /**
         * 电视端弹性焦点步进：未到焦点带边界（±[maxFocusOffset]）时只滑移焦点框、列表不动；
         * 到达正数第二 / 倒数第二行后再继续按，焦点框停在边界并由列表平滑滚动接管。
         */
        internal fun stepFloatingFocus(
            centerIndex: Int,
            focusOffset: Int,
            delta: Int,
            count: Int,
            allowCircular: Boolean,
            maxFocusOffset: Int,
        ): WheelStepResult? {
            if (count <= 0 || delta == 0) return null
            val currentFocused = if (allowCircular) {
                circularIndex(centerIndex, focusOffset, count)
            } else {
                (centerIndex + focusOffset).coerceIn(0, count - 1)
            }
            val nextFocused = if (allowCircular) {
                circularIndex(currentFocused, delta, count)
            } else {
                (currentFocused + delta).coerceIn(0, count - 1)
            }
            if (nextFocused == currentFocused) return null
            val actualDelta = if (allowCircular) delta else nextFocused - currentFocused
            val nextOffset = (focusOffset + actualDelta).coerceIn(-maxFocusOffset, maxFocusOffset)
            val offsetStep = nextOffset - focusOffset
            val wheelDelta = actualDelta - offsetStep
            val nextCenter = if (wheelDelta == 0) {
                centerIndex
            } else if (allowCircular) {
                circularIndex(centerIndex, wheelDelta, count)
            } else {
                (centerIndex + wheelDelta).coerceIn(0, count - 1)
            }
            return WheelStepResult(
                centerIndex = nextCenter,
                focusOffset = nextOffset,
                wheelDelta = wheelDelta,
                focusedIndex = nextFocused,
            )
        }

        /** 计算滚轮可见槽位（-4..+4）外侧的前瞻偏移列表：有明确方向时向前 6 行，静止/刚开时前后各 4 行交替 */
        internal fun lookaheadOffsets(direction: Int): IntArray {
            if (direction != 0) {
                val sign = if (direction > 0) 1 else -1
                return IntArray(LOOKAHEAD_DIRECTIONAL_COUNT) { i -> sign * (WHEEL_CENTER_SLOT + 1 + i) }
            }
            val out = IntArray(LOOKAHEAD_BIDIRECTIONAL_EACH * 2)
            for (i in 0 until LOOKAHEAD_BIDIRECTIONAL_EACH) {
                val dist = WHEEL_CENTER_SLOT + 1 + i
                out[i * 2] = dist
                out[i * 2 + 1] = -dist
            }
            return out
        }

        /** 首尾相连的环形下标换算（支持任意正负偏移，结果始终落在 0..size-1）。 */
        internal fun circularIndex(center: Int, offset: Int, size: Int): Int {
            if (size <= 0) return 0
            return (((center + offset) % size) + size) % size
        }

        /** 本地时区的「时:分」，兼容 API 21 的欧几里得取模（负时间戳、负时区偏移也不出负数） */
        internal fun formatClock(epochSec: Long, tzOffsetMs: Int): String {
            val totalSec = epochSec + tzOffsetMs / 1000L
            val totalMinutes = if (totalSec >= 0L) totalSec / 60L else (totalSec - 59L) / 60L
            val minutesOfDay = (((totalMinutes % MINUTES_PER_DAY) + MINUTES_PER_DAY) % MINUTES_PER_DAY).toInt()
            val hour = minutesOfDay / 60
            val minute = minutesOfDay % 60
            return buildString(5) {
                if (hour < 10) append('0')
                append(hour).append(':')
                if (minute < 10) append('0')
                append(minute)
            }
        }
    }
}
