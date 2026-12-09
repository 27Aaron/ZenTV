package com.zentv.app

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.SoundEffectConstants
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.VelocityTracker
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.OverScroller
import android.widget.TextView
import com.zentv.app.data.AspectMode
import com.zentv.app.data.AutoStartMode
import com.zentv.app.data.CatchupGuides
import com.zentv.app.data.CatchupPolicy
import com.zentv.app.data.CatchupProgram
import com.zentv.app.data.Channel
import com.zentv.app.data.Channels
import com.zentv.app.data.ClockMode
import com.zentv.app.data.DecoderMode
import com.zentv.app.data.ProgramGuide
import com.zentv.app.data.SnapshotLoader
import com.zentv.app.data.YspClient
import com.zentv.app.player.AudioCapability.isPlayable
import java.util.TimeZone
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * 播放页左侧选台侧边栏（配色只用四色：纯黑、品牌红、纯白、中性灰）。
 *
 * - 顶部是分组标签：选中的分组红字加粗，未选中的纯白；红色短底杠标的是光标，
 *   频道页的光标就是选中的分组；
 * - 频道列表是首尾相连的环形滚轮：当前频道固定在正中央，上下露出相邻频道；
 * - 设置前还有一页「节目单」：[CatchupPanel] 列当前频道的可回看节目；
 * - 最后一页是设置：[SettingsPanel] 按「画质」等分组展示；
 * - 展开后常驻不自动收起，按返回/菜单键、点右侧区域或设置页的第二次确定收起。
 */
class ChannelDrawer(
    private val context: Context,
    channels: List<Channel>,
    private val pids: List<String>,
    private val onChannelSelected: (Channel) -> Unit,
    private val onChannelPreview: (Channel) -> Unit,
    /** 手机上滚轮只是浏览（不换台），也告诉页面一声，好提前取流 */
    private val onChannelBrowsed: (Channel) -> Unit = {},
    private val onQualitySelected: (YspClient.Definition) -> Unit,
    private val onDecoderModeSelected: (DecoderMode) -> Unit,
    private val onAspectModeSelected: (AspectMode) -> Unit,
    private val onClockModeSelected: (ClockMode) -> Unit,
    private val onAutoStartModeSelected: (AutoStartMode) -> Unit = {},
    /** 设置页「检查更新」：查新版本、下载并安装 */
    private val onUpdateSelected: () -> Unit = {},
    private val onVisibilityChanged: (Boolean) -> Unit = {},
    /** 收藏状态变化（channel, added）：电视端用来弹出轻提示 */
    private val onFavoriteToggled: (Channel, Boolean) -> Unit = { _, _ -> },
    /** 节目单页选中一档节目（pid, program）：从它的片头开始回看 */
    private val onCatchupProgramSelected: (String, CatchupProgram) -> Unit = { _, _ -> },
    /** 节目单页点了「回到直播」 */
    private val onLiveSelected: () -> Unit = {},
    /** 跟手左滑的进度（0 = 完全展开，1 = 移出屏幕）：播放页按它把右侧画面连续放大 */
    private val onDragProgress: (Float) -> Unit = {},
    /** 跟手滑动没到收起线、要弹回：播放页把画面退回预览大小 */
    private val onDragCanceled: () -> Unit = {},
) {

    private val allChannels: List<Channel> = channels
    private val channelByPid: Map<String, Channel> = channels.associateBy { it.pid }
    private val baseGroups: List<String> = Channels.groups(channels)
    private val channelsByGroup: Map<String, List<Channel>> = channels.groupBy { it.group }
    private var favoritePids: List<String> = Channels.favoritePids(context)
    /** 当前展示的频道分组列表：有收藏时「收藏」永远排在最前面，没有收藏时不显示 */
    private var groups: List<String> = buildVisibleGroups()

    /** 环形频道滚轮固定 7 个槽位（偏移 -3..+3，中间 5 个可见，首尾 2 个供过渡） */
    private val wheelSlots = ArrayList<ChannelRow>(WHEEL_SLOT_COUNT)
    private val activePlayingIndicators = ArrayList<PlayingBarsView>()

    /**
     * 设置页排在分组标签最后，画质/解码方式/画面比例在这里分组展示
     */
    private val settingsPanel = SettingsPanel(
        context,
        onSelected = { entry ->
            when (entry) {
                is SettingsEntry.Quality -> onQualitySelected(entry.definition)
                is SettingsEntry.Decoder -> onDecoderModeSelected(entry.mode)
                is SettingsEntry.Aspect -> onAspectModeSelected(entry.mode)
                is SettingsEntry.Clock -> onClockModeSelected(entry.mode)
                is SettingsEntry.AutoStart -> onAutoStartModeSelected(entry.mode)
                is SettingsEntry.Update -> onUpdateSelected()
            }
        },
        onClose = { close() },
        onTabCursor = { onTab ->
            // 短底杠标的是光标：光标在「设置」标签上时杠在标签下，进了选项格就柔和淡出
            updateTabIndicator(animate = true, cursorVisible = !isSettingsTab || onTab)
        },
    )

    /**
     * 节目单页排在分组标签后、设置页前：当前频道的可回看节目列表。
     * 电视上确定键收起侧边栏再换内容，手机点选后侧边栏留着（和选台一个路数）。
     */
    private val catchupPanel = CatchupPanel(
        context,
        onProgramSelected = { pid, program -> activateCatchupRow { onCatchupProgramSelected(pid, program) } },
        onLiveSelected = { activateCatchupRow { onLiveSelected() } },
    )

    private val root: FrameLayout
    private val panel: LinearLayout
    private var resetSwipeGesture: () -> Unit = {}
    private val wheelViewport: FrameLayout
    private val wheelTrack: FrameLayout
    private val wheelTopFade: View
    private val wheelBottomFade: View
    private val tabRow: LinearLayout
    private val groupTabs = ArrayList<GroupTab>()
    private val tabIndicator: View
    private var tabIndicatorPositioned = false
    private var centerKeyDownInDrawer = false
    private var centerLongPressConsumed = false
    private val centerLongPressRunnable = Runnable {
        if (isOpen && !isSettingsTab && !isCatchupTab && centerKeyDownInDrawer) {
            centerLongPressConsumed = true
            val ch = activeChannels.getOrNull(centerChannelIndex) ?: return@Runnable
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
    private val wheelFlingRunnable = object : Runnable {
        override fun run() {
            if (!wheelFlingActive) return
            if (!wheelScroller.computeScrollOffset()) {
                wheelFlingActive = false
                wheelTrack.translationY = 0f
                updateWheelSlotAlpha()
                return
            }
            val currY = wheelScroller.currY
            val dy = (currY - wheelFlingLastY).toFloat()
            wheelFlingLastY = currY
            if (dy != 0f) {
                advanceWheelBy(dy)
            }
            if (wheelScroller.isFinished) {
                wheelFlingActive = false
                wheelTrack.translationY = 0f
                updateWheelSlotAlpha()
            } else {
                wheelViewport.postOnAnimation(this)
            }
        }
    }
    private val handler = Handler(Looper.getMainLooper())

    /** 侧边栏常驻不收起，进度条自己往前爬：15 秒一格，只动进度和时间，不重建行 */
    private val progressTicker = object : Runnable {
        override fun run() {
            if (!isOpen || isSettingsTab || isCatchupTab) return
            refreshProgress()
            handler.postDelayed(this, PROGRESS_TICK_MS)
        }
    }
    private val repositionRunnable = Runnable { positionWheelSlots() }

    private val thumbOutlineProvider = object : ViewOutlineProvider() {
        private val radiusPx = context.dp(THUMB_RADIUS_DP).toFloat()
        override fun getOutline(view: View, outline: Outline) {
            outline.setRoundRect(0, 0, view.width, view.height, radiusPx)
        }
    }

    private var activeGroupIndex = 0
    private var activeChannels: List<Channel> = emptyList()
    private var centerChannelIndex = 0
    private var playingPid: String? = null

    /** 播放页正在回看的起点（服务器时间，秒）；普通直播为 null，节目单页标「回看中」用 */
    private var watchingCatchupStartAtSec: Long? = null

    private var containerWidthPx = context.resources.displayMetrics.widthPixels
    private var lastScreenWidth = -1

    /** 挖孔安全区（px），由播放页按窗口的 displayCutout 传进来，见 [setCutoutInsets] */
    private var cutoutLeft = 0
    private var cutoutTop = 0
    private var cutoutBottom = 0
    private var lastViewportHeight = -1

    /** 频道名这一列的可用宽度，长名字在这之前省略，别把右边的音浪挤出去 */
    private var titleTextWidth = 0

    /** 节目单页排在分组标签之后，所以索引就是分组数 */
    private val catchupIndex: Int get() = groups.size

    /** 设置页排在节目单页之后 */
    private val settingsIndex: Int get() = groups.size + 1

    private val isSettingsTab: Boolean get() = activeGroupIndex == settingsIndex

    private val isCatchupTab: Boolean get() = activeGroupIndex == catchupIndex

    /**
     * 手机：滚轮只是浏览，滚动不换台，点哪一行才换到哪个台，选中样式只标正在播的那个。
     * 电视：遥控器没有「点一下」这个动作，居中那一项就是选中项，滚动即换台。
     */
    private val selectOnTap = !context.isTv()

    val view: View
        get() = root

    val panelWidth: Int
        get() = computePanelWidth()

    var isOpen: Boolean = false
        private set

    init {
        root = object : FrameLayout(context) {
            override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
                if (!isOpen) return false
                return super.dispatchTouchEvent(ev)
            }
        }.apply {
            setBackgroundColor(Color.TRANSPARENT)
            visibility = View.GONE
            isClickable = true
            setOnClickListener { close() }
        }

        panel = object : LinearLayout(context) {
            /**
             * 手势坐标一律用屏幕坐标（rawX/rawY）：面板自己会跟着手指横向移动，
             * MotionEvent 的 x 是相对面板的，每移动一次下一次事件的 x 就反向抵消一段，
             * 直接拿它算位移会让面板原地来回抖（实测每帧能倒退 30~40 px）。
             */
            private var downX = 0f
            private var downY = 0f
            private var startTranslation = 0f
            private var decided = false
            private var swiping = false
            private var crossedCloseThreshold = false
            private var tracker: VelocityTracker? = null

            init {
                resetSwipeGesture = { endGesture() }
            }

            /**
             * 面板上横向左滑收起。主方向判定为纵向时一律不拦，滚轮的上下拖动照旧；
             * 横着划过标签或设置列表时把子视图的点击取消掉，免得滑动末尾顺手选中一项。
             */
            override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
                if (!isOpen) return false
                when (ev.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        downX = ev.rawX
                        downY = ev.rawY
                        startTranslation = translationX
                        decided = false
                        swiping = false
                        crossedCloseThreshold = false
                        animate().cancel()
                        recycleTracker()
                        tracker = VelocityTracker.obtain()
                        track(ev)
                    }

                    MotionEvent.ACTION_MOVE -> {
                        track(ev)
                        if (!decided) {
                            val dx = ev.rawX - downX
                            val dy = ev.rawY - downY
                            if (abs(dx) > touchSlop || abs(dy) > touchSlop) {
                                decided = true
                                swiping = dx < 0 && abs(dx) > abs(dy) * SWIPE_DOMINANCE
                                if (swiping) {
                                    translationX = (startTranslation + dx).coerceIn(-width.toFloat(), 0f)
                                    reportDrag()
                                    return true
                                }
                            }
                        }
                        if (swiping) return true
                    }

                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        if (!swiping) {
                            recycleTracker()
                            // 滑入/回弹动画可能在 ACTION_DOWN 时被取消在半路：没进入横向滑动的
                            // 手势（点击、纵向滚轮）结束时把面板送回展开位，别让它一直歪着
                            if (translationX != 0f) snapBack()
                        }
                    }
                }
                return false
            }

            override fun onTouchEvent(ev: MotionEvent): Boolean {
                if (!swiping) return super.onTouchEvent(ev)
                track(ev)
                when (ev.actionMasked) {
                    MotionEvent.ACTION_MOVE -> {
                        translationX = (startTranslation + (ev.rawX - downX)).coerceIn(-width.toFloat(), 0f)
                        reportDrag()
                    }

                    MotionEvent.ACTION_UP -> {
                        tracker?.computeCurrentVelocity(1000)
                        val velocityX = tracker?.xVelocity ?: 0f
                        val draggedFar = -translationX >= width * CLOSE_DRAG_FRACTION
                        if (draggedFar || velocityX <= -CLOSE_FLING_VELOCITY) {
                            close()
                        } else {
                            onDragCanceled()
                            snapBack()
                        }
                        endGesture()
                    }

                    MotionEvent.ACTION_CANCEL -> {
                        onDragCanceled()
                        snapBack()
                        endGesture()
                    }
                }
                return true
            }

            private fun reportDrag() {
                val w = width
                if (w <= 0) return
                val progress = (-translationX / w).coerceIn(0f, 1f)
                val crossed = progress >= CLOSE_DRAG_FRACTION
                if (crossed != crossedCloseThreshold) {
                    crossedCloseThreshold = crossed
                    if (crossed) hapticTick()
                }
                onDragProgress(progress)
            }

            private fun snapBack() {
                animate()
                    .translationX(0f)
                    .setDuration(Motion.DRAWER_SNAP_BACK_MS)
                    .setInterpolator(Motion.FLUID_OUT)
                    .withLayer()
                    .start()
            }

            private fun endGesture() {
                swiping = false
                decided = false
                crossedCloseThreshold = false
                recycleTracker()
            }

            private fun recycleTracker() {
                tracker?.recycle()
                tracker = null
            }

            /**
             * 速度也要按屏幕坐标喂给 VelocityTracker：面板跟着手指走，
             * 手指在面板内的相对位置整段手势几乎不变，用相对坐标算出来的速度接近 0，
             * 「甩一下就收起」就失效了。
             */
            private fun track(ev: MotionEvent) {
                val tracker = tracker ?: return
                val copy = MotionEvent.obtain(ev)
                copy.setLocation(ev.rawX, ev.rawY)
                tracker.addMovement(copy)
                copy.recycle()
            }
        }.apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.BLACK)
            isClickable = true
            setPadding(
                context.dp(PANEL_LEFT_PADDING_DP),
                context.dp(PANEL_TOP_PADDING_DP),
                context.dp(PANEL_RIGHT_PADDING_DP),
                context.dp(PANEL_BOTTOM_PADDING_DP),
            )
        }

        tabIndicator = cursorBar(context, 0).apply {
            visibility = View.INVISIBLE
            alpha = 0f
        }
        tabRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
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
                    bottomMargin = context.dp(if (context.isTv()) 2 else 6)
                },
            )
            addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
                if (isOpen) {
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
            ).apply { bottomMargin = context.dp(8) },
        )

        wheelTrack = FrameLayout(context).apply {
            clipChildren = false
        }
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

        wheelTopFade = View(context).apply {
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(Color.BLACK, Color.TRANSPARENT),
            )
        }
        wheelBottomFade = View(context).apply {
            background = GradientDrawable(
                GradientDrawable.Orientation.BOTTOM_TOP,
                intArrayOf(Color.BLACK, Color.TRANSPARENT),
            )
        }

        wheelViewport = createWheelViewport().apply {
            clipChildren = true
            clipToPadding = true
            addView(
                wheelTrack,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                ),
            )
            addView(
                settingsPanel.view,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                ),
            )
            addView(
                catchupPanel.view,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                ),
            )
            addView(
                wheelTopFade,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    context.dp(EDGE_FADE_DP),
                    Gravity.TOP,
                ),
            )
            addView(
                wheelBottomFade,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    context.dp(EDGE_FADE_DP),
                    Gravity.BOTTOM,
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
        panel.addView(
            wheelViewport,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f,
            ),
        )

        root.addView(
            panel,
            FrameLayout.LayoutParams(
                computePanelWidth(),
                ViewGroup.LayoutParams.MATCH_PARENT,
                Gravity.START,
            ),
        )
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

        return object : FrameLayout(context) {
            override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
                if (isSettingsTab || isCatchupTab || activeChannels.size <= 1) return false
                when (ev.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        val wasFlinging = wheelFlingActive
                        stopWheelFling()
                        downY = ev.y
                        lastY = ev.y
                        dragging = wasFlinging
                        recycleWheelTracker()
                        wheelTracker = VelocityTracker.obtain().apply { addMovement(ev) }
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
                if (isSettingsTab || isCatchupTab || activeChannels.size <= 1) {
                    return super.onTouchEvent(ev)
                }
                val stepPx = rowHeightPx().toFloat().coerceAtLeast(1f)
                when (ev.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        stopWheelFling()
                        downY = ev.y
                        lastY = ev.y
                        dragging = false
                        wheelTrack.animate().cancel()
                        recycleWheelTracker()
                        wheelTracker = VelocityTracker.obtain().apply { addMovement(ev) }
                        return true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        wheelTracker?.addMovement(ev)
                        val dy = ev.y - lastY
                        lastY = ev.y
                        if (!dragging && abs(ev.y - downY) > touchSlop) dragging = true
                        if (dragging) {
                            advanceWheelBy(dy)
                        }
                        return true
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        if (dragging) {
                            wheelTracker?.addMovement(ev)
                            val flingStarted = if (ev.actionMasked == MotionEvent.ACTION_UP) {
                                wheelTracker?.computeCurrentVelocity(1000, maxFlingVelocity.toFloat())
                                val vy = wheelTracker?.yVelocity ?: 0f
                                startWheelFling(vy)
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
                                    .setUpdateListener { updateWheelSlotAlpha() }
                                    .withEndAction { updateWheelSlotAlpha() }
                                    .start()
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
        CATCHUP,
        SETTINGS,
    }

    fun open(currentChannel: Channel?, initialTab: OpenTab = OpenTab.CHANNEL) {
        prepareOpen(currentChannel, initialTab)
        val wasOpen = isOpen
        isOpen = true
        panel.animate().cancel()
        if (root.visibility != View.VISIBLE) {
            panel.translationX = -panelWidth.toFloat()
            root.visibility = View.VISIBLE
        }
        panel.animate()
            .translationX(0f)
            .setDuration(Motion.DRAWER_OPEN_MS)
            .setInterpolator(Motion.FLUID_OUT)
            .withLayer()
            .start()
        if (!wasOpen) onVisibilityChanged(true)
    }

    /** 手机全屏向右滑动拉出侧边栏的起手：把面板摆到左边界外、准备好分组内容，等待跟手推进 */
    fun beginPullOpen(currentChannel: Channel?) {
        if (isOpen) return
        prepareOpen(currentChannel)
        panel.animate().cancel()
        panel.translationX = -panelWidth.toFloat()
        root.visibility = View.VISIBLE
    }

    /** 跟手向右拉出进度：[openFraction] 0 = 完全收起，1 = 完全展开 */
    fun updatePullOpen(openFraction: Float) {
        if (isOpen || root.visibility != View.VISIBLE) return
        val clamped = openFraction.coerceIn(0f, 1f)
        panel.translationX = -panelWidth * (1f - clamped)
    }

    /** 松手决定是否完成拉出；[commit] 为真从当前位置滑到展开，否则弹回屏幕外隐藏 */
    fun finishPullOpen(commit: Boolean) {
        if (isOpen || root.visibility != View.VISIBLE) return
        panel.animate().cancel()
        if (commit) {
            isOpen = true
            panel.animate()
                .translationX(0f)
                .setDuration(Motion.DRAWER_OPEN_MS)
                .setInterpolator(Motion.FLUID_OUT)
                .withLayer()
                .start()
            onVisibilityChanged(true)
        } else {
            stopProgressTicker()
            stopPlayingAnimations()
            settingsPanel.setVisible(false)
            catchupPanel.setVisible(false)
            panel.animate()
                .translationX(-panelWidth.toFloat())
                .setDuration(Motion.DRAWER_SNAP_BACK_MS)
                .setInterpolator(Motion.FLUID_OUT)
                .withLayer()
                .withEndAction {
                    if (!isOpen) root.visibility = View.GONE
                }
                .start()
        }
    }

    private fun prepareOpen(currentChannel: Channel?, initialTab: OpenTab = OpenTab.CHANNEL) {
        playingPid = currentChannel?.pid
        centerKeyDownInDrawer = false
        centerLongPressConsumed = false
        handler.removeCallbacks(centerLongPressRunnable)
        syncFavoritesFromStorage(keepGroupName = null)
        activeGroupIndex = when (initialTab) {
            OpenTab.CATCHUP -> catchupIndex
            OpenTab.SETTINGS -> settingsIndex
            OpenTab.CHANNEL -> currentChannel?.let { groups.indexOf(it.group) }?.takeIf { it >= 0 } ?: 0
        }
        updateLayoutForScreenWidth()
        renderActiveGroup()
        ProgramGuide.refresh(context, pids)
    }

    private fun buildVisibleGroups(): List<String> =
        if (favoritePids.any { it in channelByPid }) listOf(FAVORITE_GROUP) + baseGroups else baseGroups

    private fun rebuildTabViews() {
        tabRow.removeAllViews()
        groupTabs.clear()
        groups.forEachIndexed { index, group ->
            val tab = createGroupTab(group, index)
            groupTabs += tab
            tabRow.addView(tab.container)
        }
        val catchupTab = createGroupTab("节目单", catchupIndex)
        groupTabs += catchupTab
        tabRow.addView(catchupTab.container)
        val settingsTab = createGroupTab("设置", settingsIndex)
        groupTabs += settingsTab
        tabRow.addView(settingsTab.container)
        applyTabDensity()
    }

    /** 节目单行的激活：电视上确定键收起侧边栏再换内容；手机点选后侧边栏留着（和选台一个路数） */
    private fun activateCatchupRow(action: () -> Unit) {
        if (selectOnTap) action() else {
            close()
            action()
        }
    }

    private fun syncFavoritesFromStorage(keepGroupName: String?) {
        favoritePids = Channels.favoritePids(context).filter { it in channelByPid }
        val nextGroups = buildVisibleGroups()
        if (nextGroups != groups) {
            groups = nextGroups
            tabIndicatorPositioned = false
            rebuildTabViews()
            if (keepGroupName != null) {
                activeGroupIndex = when (keepGroupName) {
                    "设置" -> settingsIndex
                    "节目单" -> catchupIndex
                    else -> groups.indexOf(keepGroupName).takeIf { it >= 0 } ?: 0
                }
            }
        }
    }

    private fun toggleChannelFavorite(channel: Channel, animateStar: Boolean) {
        val currentGroupName = when {
            isSettingsTab -> "设置"
            isCatchupTab -> "节目单"
            else -> groups.getOrNull(activeGroupIndex)
        }
        val added = Channels.toggleFavorite(context, channel.pid)
        val hadFavorites = groups.firstOrNull() == FAVORITE_GROUP
        syncFavoritesFromStorage(keepGroupName = currentGroupName)
        val hasFavorites = groups.firstOrNull() == FAVORITE_GROUP

        if (currentGroupName == FAVORITE_GROUP) {
            if (!hasFavorites) {
                // 取消了最后一个收藏：「收藏」分组消失，平滑切回「央视」
                renderActiveGroup(transitionDirection = 1)
            } else {
                activeChannels = favoriteChannels()
                centerChannelIndex = centerChannelIndex.coerceIn(0, (activeChannels.size - 1).coerceAtLeast(0))
                bindWheelSlots()
                if (!selectOnTap) {
                    activeChannels.getOrNull(centerChannelIndex)?.let { next ->
                        if (next.pid != playingPid) {
                            playingPid = next.pid
                            bindWheelSlots()
                            onChannelPreview(next)
                        }
                    }
                }
            }
        } else {
            if (hadFavorites != hasFavorites) {
                updateGroupTabStyles(animateColor = false)
                tabRow.post {
                    if (isOpen) {
                        updateTabIndicator(
                            animate = false,
                            cursorVisible = !isSettingsTab || settingsPanel.isCursorOnTab,
                        )
                    }
                }
            }
            if (animateStar) {
                for (slot in wheelSlots) {
                    if (slot.boundPid == channel.pid) {
                        slot.starView.setStarred(added, animate = true)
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
        if (!isOpen || isSettingsTab || isCatchupTab) return
        bindWheelSlots()
    }

    /**
     * 「节目单」页的数据：取缓存；过期就经 CatchupGuides 后台拉一份，
     * 到了由播放页的 onUpdated 回调进来（[refreshCatchup]）。
     */
    private fun refreshCatchupPanel() {
        val pid = playingPid
        if (pid == null) {
            catchupPanel.showUnavailable("", unsupported = true)
            return
        }
        val name = channelByPid[pid]?.name.orEmpty()
        if (!CatchupPolicy.canCatchup(pid)) {
            // DRM / 服务端暂停信号的频道：直接不摆节目单，免得好不容易选中一档才发现放不了
            catchupPanel.showUnavailable(name, unsupported = true, message = CatchupPolicy.blockedMessage(pid))
            return
        }
        CatchupGuides.ensure(context, pid)
        val guide = CatchupGuides.guide(pid)
        when {
            guide != null && !guide.channelPlayable -> catchupPanel.showUnavailable(name, unsupported = true)
            guide != null -> catchupPanel.setData(pid, name, guide, watchingCatchupStartAtSec)
            CatchupGuides.isFailed(pid) -> catchupPanel.showUnavailable(name, unsupported = false)
            else -> catchupPanel.showLoading(name)
        }
    }

    /** 回看节目单到了/变了：正在看「节目单」页就就地刷新 */
    fun refreshCatchup() {
        if (!isOpen || !isCatchupTab) return
        refreshCatchupPanel()
    }

    /**
     * 播放页正在回看的起点（服务器时间，秒）；普通直播传 null。
     * 节目单页用它标「回看中」，也决定初次打开时光标停在哪一档。
     */
    fun setWatchingCatchup(startAtSec: Long?) {
        if (watchingCatchupStartAtSec == startAtSec) return
        watchingCatchupStartAtSec = startAtSec
        if (isOpen && isCatchupTab) refreshCatchupPanel()
    }

    /**
     * 播放页真的换到别的台了（出画、外部拉起等）：只把「正在播」的标记挪过去，
     * 滚轮停在原地不动——手机点选之后侧边栏不收起，滚动位置要留着让人接着挑。
     */
    fun setPlayingChannel(channel: Channel?) {
        val pid = channel?.pid ?: return
        if (pid == playingPid) return
        playingPid = pid
        if (!isOpen) return
        when {
            isCatchupTab -> refreshCatchupPanel()
            !isSettingsTab -> bindWheelSlots()
        }
    }

    fun close(immediate: Boolean = false) {
        val wasOpen = isOpen
        isOpen = false
        handler.removeCallbacks(centerLongPressRunnable)
        centerKeyDownInDrawer = false
        centerLongPressConsumed = false
        resetSwipeGesture()
        stopProgressTicker()
        stopPlayingAnimations()
        stopWheelFling()
        settingsPanel.setVisible(false)
        catchupPanel.setVisible(false)
        wheelTrack.animate().setUpdateListener(null).cancel()
        wheelTrack.translationX = 0f
        wheelTrack.translationY = 0f
        wheelTrack.alpha = 1f
        settingsPanel.view.animate().cancel()
        settingsPanel.view.translationX = 0f
        settingsPanel.view.alpha = 1f
        catchupPanel.view.animate().cancel()
        catchupPanel.view.translationX = 0f
        catchupPanel.view.alpha = 1f
        updateWheelSlotAlpha()
        panel.animate().cancel()
        if (immediate) {
            panel.translationX = -panelWidth.toFloat()
            root.visibility = View.GONE
        } else if (root.visibility == View.VISIBLE) {
            panel.animate()
                .translationX(-panelWidth.toFloat())
                .setDuration(Motion.DRAWER_CLOSE_MS)
                .setInterpolator(Motion.FLUID_OUT)
                .withLayer()
                .withEndAction {
                    if (!isOpen) root.visibility = View.GONE
                }
                .start()
        }
        if (wasOpen) onVisibilityChanged(false)
    }

    fun destroy() {
        resetSwipeGesture()
        handler.removeCallbacksAndMessages(null)
        stopPlayingAnimations()
        stopWheelFling()
        wheelTrack.animate().setUpdateListener(null).cancel()
        settingsPanel.view.animate().cancel()
        catchupPanel.view.animate().cancel()
        tabIndicator.animate().cancel()
        panel.animate().cancel()
        for (slot in wheelSlots) {
            slot.root.animate().cancel()
            slot.starView.animate().cancel()
        }
        isOpen = false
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

    fun setClockMode(mode: ClockMode) {
        settingsPanel.setClockMode(mode)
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
                KeyEvent.KEYCODE_MENU -> {
                    if (event.repeatCount == 0) {
                        root.playTvSound(SoundEffectConstants.CLICK)
                        close()
                    }
                    return true
                }
                KeyEvent.KEYCODE_DPAD_LEFT -> {
                    if (event.repeatCount == 0) {
                        root.playTvSound(SoundEffectConstants.NAVIGATION_LEFT)
                        moveSideways(-1)
                    }
                    return true
                }
                KeyEvent.KEYCODE_DPAD_RIGHT -> {
                    if (event.repeatCount == 0) {
                        root.playTvSound(SoundEffectConstants.NAVIGATION_RIGHT)
                        moveSideways(1)
                    }
                    return true
                }
                KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_CHANNEL_UP -> {
                    root.playTvSound(SoundEffectConstants.NAVIGATION_UP)
                    when {
                        isSettingsTab -> settingsPanel.step(-1)
                        isCatchupTab -> catchupPanel.step(-1)
                        else -> stepChannel(-1, rapid = event.repeatCount > 0)
                    }
                    return true
                }
                KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_CHANNEL_DOWN -> {
                    root.playTvSound(SoundEffectConstants.NAVIGATION_DOWN)
                    when {
                        isSettingsTab -> settingsPanel.step(1)
                        isCatchupTab -> catchupPanel.step(1)
                        else -> stepChannel(1, rapid = event.repeatCount > 0)
                    }
                    return true
                }
                KeyEvent.KEYCODE_DPAD_CENTER,
                KeyEvent.KEYCODE_ENTER,
                KeyEvent.KEYCODE_NUMPAD_ENTER,
                -> {
                    if (event.repeatCount == 0) {
                        if (isSettingsTab || isCatchupTab) {
                            centerKeyDownInDrawer = false
                            root.playTvSound(SoundEffectConstants.CLICK)
                            confirmCurrentSelection()
                        } else {
                            centerKeyDownInDrawer = true
                            centerLongPressConsumed = false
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
                    val pressedHere = centerKeyDownInDrawer
                    centerKeyDownInDrawer = false
                    if (pressedHere && !isSettingsTab && !isCatchupTab && !centerLongPressConsumed) {
                        root.playTvSound(SoundEffectConstants.CLICK)
                        confirmCurrentSelection()
                    }
                    centerLongPressConsumed = false
                    return true
                }
            }
        }
        return false
    }

    /** 按确定键：频道分组收起并换台；节目单页和设置页一样第一下就生效（节目/直播行由回调决定收不收起） */
    private fun confirmCurrentSelection() {
        when {
            isSettingsTab -> settingsPanel.selectFocused()
            isCatchupTab -> catchupPanel.selectFocused()
            else -> {
                val ch = activeChannels.getOrNull(centerChannelIndex)
                close()
                if (ch != null) onChannelSelected(ch)
            }
        }
    }

    /** 频道列表按上下键：首尾相连循环滚动，选中项固定在正中央，长按时缩短补间时长跟手加速 */
    private fun stepChannel(delta: Int, rapid: Boolean = false) {
        if (activeChannels.isEmpty()) return
        shiftCenterChannel(
            delta = delta,
            animate = true,
            preview = true,
            slideDurationMs = if (rapid) Motion.WHEEL_RAPID_MS else Motion.WHEEL_STEP_MS,
        )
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
        centerChannelIndex = nextIndex
        val target = activeChannels[centerChannelIndex]
        if (preview) {
            playingPid = target.pid
        }
        bindWheelSlots()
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
                .setUpdateListener { updateWheelSlotAlpha() }
                .withEndAction { updateWheelSlotAlpha() }
                .start()
        }
        if (preview) {
            onChannelPreview(target)
        } else {
            onChannelBrowsed(target)
        }
    }

    /**
     * 左右键：光标在「设置」标签上时切到相邻标签，和频道分组一样成环
     * （左到「卫视」，右绕回「央视」）。进了选项格就只在自己那一行里挪，不切分组。
     * 离开设置页走返回或第二下确定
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

    /** 切换分组：电视和手机都只翻页不顺手换台，避免从「央视」按右路过「卫视」去看「节目单」或「设置」时误切频道；切到新组后按上下键或确定键才换台 */
    private fun selectGroup(index: Int, direction: Int = 0) {
        val resolvedDir = if (direction != 0) direction else (index - activeGroupIndex).coerceIn(-1, 1)
        activeGroupIndex = index
        renderActiveGroup(transitionDirection = resolvedDir)
    }

    private fun resolveContainerWidth(availableWidthPx: Int = 0): Int =
        availableWidthPx.takeIf { it > 0 }
            ?: (root.parent as? View)?.width?.takeIf { it > 0 }
            ?: containerWidthPx.takeIf { it > 0 }
            ?: context.resources.displayMetrics.widthPixels

    private fun computePanelWidth(): Int {
        return (containerWidthPx * PANEL_WIDTH_RATIO).toInt().coerceAtLeast(context.dp(MIN_PANEL_WIDTH_DP))
    }

    private fun isCompactPanel(): Boolean = computePanelWidth() < context.dp(COMPACT_PANEL_THRESHOLD_DP)

    private fun rowHeightPx(): Int = context.dp(if (isCompactPanel()) ROW_COMPACT_H_DP else ROW_H_DP)

    private fun titleMaxWidth(isPlaying: Boolean): Int = if (isPlaying) {
        (titleTextWidth - context.dp(BARS_WIDTH_DP + BARS_MARGIN_START_DP)).coerceAtLeast(context.dp(48))
    } else {
        titleTextWidth
    }

    /**
     * 屏幕边缘的挖孔/刘海安全区。
     *
     * 面板贴着屏幕左边缘，横屏时挖孔正好可能压在上面；面板宽度不变，只把内边距往里让，
     * 右侧缩小预览和节目浮层都是按 [panelWidth] 从屏幕边缘算的，面板本身不能挪。
     * 面板只碰到左、上、下三个边，右侧安全区用不上。
     */
    fun setCutoutInsets(left: Int, top: Int, bottom: Int) {
        if (left == cutoutLeft && top == cutoutTop && bottom == cutoutBottom) return
        cutoutLeft = left
        cutoutTop = top
        cutoutBottom = bottom
        applyPanelPadding()
        applyWheelDensity()
    }

    private fun applyPanelPadding() {
        panel.setPadding(
            context.dp(PANEL_LEFT_PADDING_DP) + cutoutLeft,
            context.dp(PANEL_TOP_PADDING_DP) + cutoutTop,
            context.dp(PANEL_RIGHT_PADDING_DP),
            context.dp(PANEL_BOTTOM_PADDING_DP) + cutoutBottom,
        )
    }

    /** 窗口尺寸变化（分屏、折叠屏展开、投屏分辨率切换）时按实际容器宽度重算面板和滚轮尺寸 */
    fun updateLayoutForScreenWidth(availableWidthPx: Int = 0) {
        val screenWidth = resolveContainerWidth(availableWidthPx)
        if (screenWidth == lastScreenWidth) return
        lastScreenWidth = screenWidth
        containerWidthPx = screenWidth
        val width = computePanelWidth()
        (panel.layoutParams as? FrameLayout.LayoutParams)?.let { lp ->
            if (lp.width != width) {
                lp.width = width
                panel.layoutParams = lp
            }
        }
        applyWheelDensity()
        positionWheelSlots()
    }

    private fun applyWheelDensity() {
        val compact = isCompactPanel()
        catchupPanel.setCompact(compact)
        applyTabDensity()
        val thumbW = context.dp(if (compact) THUMB_COMPACT_W_DP else THUMB_W_DP)
        val thumbH = context.dp(if (compact) THUMB_COMPACT_H_DP else THUMB_H_DP)
        val rowH = rowHeightPx()
        titleTextWidth = (
            computePanelWidth() -
                context.dp(PANEL_LEFT_PADDING_DP + PANEL_RIGHT_PADDING_DP) -
                cutoutLeft -
                context.dp(ROW_H_PADDING_DP * 2) -
                thumbW -
                context.dp(NAME_MARGIN_START_DP) -
                context.dp(STAR_SLOT_W_DP)
            ).coerceAtLeast(context.dp(48))
        for (row in wheelSlots) {
            (row.root.layoutParams as? FrameLayout.LayoutParams)?.let { lp ->
                if (lp.height != rowH) {
                    lp.height = rowH
                    row.root.layoutParams = lp
                }
            }
            (row.thumbContainer.layoutParams as? LinearLayout.LayoutParams)?.let { lp ->
                if (lp.width != thumbW || lp.height != thumbH) {
                    lp.width = thumbW
                    lp.height = thumbH
                    row.thumbContainer.layoutParams = lp
                }
            }
            row.nameView.setTextSize(TypedValue.COMPLEX_UNIT_SP, if (compact) 16f else 17.5f)
            row.nameView.maxWidth = titleMaxWidth(isPlaying = row.playingBars.visibility == View.VISIBLE)
            row.programView.setTextSize(TypedValue.COMPLEX_UNIT_SP, if (compact) 12.5f else 13f)
            row.timeView.setTextSize(TypedValue.COMPLEX_UNIT_SP, if (compact) 11f else 12f)
        }
    }

    /** 把 7 个槽位以视口垂直正中为基准排布（offset = 0 永远锁定在视口正中央） */
    private fun positionWheelSlots() {
        val viewportH = wheelViewport.height.takeIf { it > 0 } ?: return
        val rowH = rowHeightPx()
        val centerTop = (viewportH - rowH) / 2
        for ((slotIndex, row) in wheelSlots.withIndex()) {
            val offset = slotIndex - WHEEL_CENTER_SLOT
            val lp = row.root.layoutParams as? FrameLayout.LayoutParams ?: continue
            val expectedTop = centerTop + offset * rowH
            if (lp.topMargin != expectedTop || lp.height != rowH) {
                lp.topMargin = expectedTop
                lp.height = rowH
                row.root.layoutParams = lp
            }
        }
        updateWheelSlotAlpha()
    }

    /**
     * 最上/最下两个槽位是给滑动过渡用的，静止时只露几像素，会被误看成一条残字。
     * 按露出比例淡入淡出：露出不到 30% 全透明，露到 55% 就全实。
     * 电视端同时按距中央的距离叠一层景深：居中行缩略图微放大、非居中行轻降透明度，3 米外一眼锁定焦点。
     */
    private fun updateWheelSlotAlpha() {
        val viewportH = wheelViewport.height
        if (viewportH <= 0) return
        val rowH = rowHeightPx().toFloat()
        val centerTop = (viewportH - rowH) / 2f
        val offsetY = wheelTrack.translationY
        for ((index, slot) in wheelSlots.withIndex()) {
            val top = centerTop + (index - WHEEL_CENTER_SLOT) * rowH + offsetY
            val visible = (min(top + rowH, viewportH.toFloat()) - max(top, 0f)).coerceAtLeast(0f)
            val fraction = visible / rowH
            val edgeAlpha = ((fraction - EDGE_SLOT_FADE_START) / (EDGE_SLOT_FADE_END - EDGE_SLOT_FADE_START))
                .coerceIn(0f, 1f)
            if (!selectOnTap) {
                val distSteps = abs(top - centerTop) / rowH
                val proximity = (1f - distSteps).coerceIn(0f, 1f)
                val depthAlpha = TV_OUTER_ROW_ALPHA + (1f - TV_OUTER_ROW_ALPHA) * proximity
                slot.root.alpha = edgeAlpha * depthAlpha
                val thumbScale = 1f + (TV_CENTER_THUMB_SCALE - 1f) * proximity
                slot.thumbContainer.scaleX = thumbScale
                slot.thumbContainer.scaleY = thumbScale
            } else {
                slot.root.alpha = edgeAlpha
            }
        }
    }

    private fun stopPlayingAnimations() {
        for (bars in activePlayingIndicators) {
            bars.setRunning(false)
        }
        activePlayingIndicators.clear()
    }

    private fun updateGroupTabStyles(animateColor: Boolean) {
        groupTabs.forEachIndexed { index, tab ->
            // 选中的分组红字加粗；短底杠由共享的 tabIndicator 弹性滑行指示
            val marked = index == activeGroupIndex
            Motion.animateTextColor(tab.label, if (marked) BRAND_RED else Color.WHITE, animate = animateColor)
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
        wheelTrack.animate().cancel()
        wheelTrack.translationX = 0f
        wheelTrack.translationY = 0f
        wheelTrack.alpha = 1f
        settingsPanel.view.animate().cancel()
        settingsPanel.view.translationX = 0f
        settingsPanel.view.alpha = 1f
        catchupPanel.view.animate().cancel()
        catchupPanel.view.translationX = 0f
        catchupPanel.view.alpha = 1f

        val enteringView: View
        if (isSettingsTab) {
            stopProgressTicker()
            catchupPanel.setVisible(false)
            wheelTrack.visibility = View.GONE
            wheelTopFade.visibility = View.GONE
            wheelBottomFade.visibility = View.GONE
            for (slot in wheelSlots) {
                SnapshotLoader.clearTarget(slot.thumbView)
            }
            settingsPanel.setVisible(true)
            enteringView = settingsPanel.view
        } else if (isCatchupTab) {
            stopProgressTicker()
            settingsPanel.setVisible(false)
            wheelTrack.visibility = View.GONE
            wheelTopFade.visibility = View.GONE
            wheelBottomFade.visibility = View.GONE
            for (slot in wheelSlots) {
                SnapshotLoader.clearTarget(slot.thumbView)
            }
            catchupPanel.setVisible(true)
            refreshCatchupPanel()
            enteringView = catchupPanel.view
        } else {
            settingsPanel.setVisible(false)
            catchupPanel.setVisible(false)
            wheelTrack.visibility = View.VISIBLE
            wheelTopFade.visibility = View.VISIBLE
            wheelBottomFade.visibility = View.VISIBLE
            val groupName = groups.getOrNull(activeGroupIndex) ?: return
            activeChannels = if (groupName == FAVORITE_GROUP) {
                favoriteChannels()
            } else {
                channelsByGroup[groupName].orEmpty()
            }
            val playingIdx = activeChannels.indexOfFirst { it.pid == playingPid }
            centerChannelIndex = if (playingIdx >= 0) playingIdx else 0
            applyWheelDensity()
            positionWheelSlots()
            bindWheelSlots()
            startProgressTicker()
            enteringView = wheelTrack
        }

        if (transitionDirection != 0) {
            enteringView.translationX = transitionDirection * context.dp(GROUP_SWITCH_SHIFT_DP).toFloat()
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

    /**
     * 只刷新进度和时间；节目名变了（跨到下一档）才重绑整轮，
     * 免得每 15 秒都把音浪动画和快照请求重置一遍。
     */
    private fun refreshProgress() {
        val count = activeChannels.size
        if (count == 0) return
        val now = ProgramGuide.nowSec()
        val tzOffsetMs = TimeZone.getDefault().getOffset(now * 1000L)
        val allowCircular = count >= MIN_CIRCULAR_ITEMS
        var programChanged = false
        for ((slotIndex, slot) in wheelSlots.withIndex()) {
            val offset = slotIndex - WHEEL_CENTER_SLOT
            val itemIdx = if (allowCircular) {
                circularIndex(centerChannelIndex, offset, count)
            } else {
                centerChannelIndex + offset
            }
            if (itemIdx !in 0 until count) continue
            val current = ProgramGuide.current(activeChannels[itemIdx].pid, now)
            if (current == null) {
                if (slot.programView.visibility == View.VISIBLE) programChanged = true
                continue
            }
            if (slot.programView.visibility != View.VISIBLE || slot.programView.tag != current.title) {
                programChanged = true
                continue
            }
            slot.timeView.text = ProgramOverlay.formatTimeRange(current.startAt, current.durationSec, tzOffsetMs)
            slot.progressBar.setProgress(ProgramOverlay.computeProgress(current.startAt, current.durationSec, now))
        }
        if (programChanged) bindWheelSlots()
    }

    private fun bindWheelSlots() {
        stopPlayingAnimations()
        val count = activeChannels.size
        if (count == 0) {
            for (slot in wheelSlots) {
                slot.root.visibility = View.GONE
                SnapshotLoader.clearTarget(slot.thumbView)
            }
            return
        }
        val now = ProgramGuide.nowSec()
        val tzOffsetMs = TimeZone.getDefault().getOffset(now * 1000L)
        val allowCircular = count >= MIN_CIRCULAR_ITEMS

        for ((slotIndex, slot) in wheelSlots.withIndex()) {
            val offset = slotIndex - WHEEL_CENTER_SLOT
            val itemIdx = if (allowCircular) {
                circularIndex(centerChannelIndex, offset, count)
            } else {
                centerChannelIndex + offset
            }
            if (itemIdx !in 0 until count) {
                slot.boundPid = null
                slot.root.visibility = View.INVISIBLE
                slot.root.setOnClickListener(null)
                slot.starView.setOnClickListener(null)
                slot.playingBars.setRunning(false)
                slot.playingBars.visibility = View.GONE
                SnapshotLoader.clearTarget(slot.thumbView)
                continue
            }

            val channel = activeChannels[itemIdx]
            val isCenter = offset == 0
            val isPlaying = channel.pid == playingPid
            val isFavorite = channel.pid in favoritePids
            slot.boundPid = channel.pid
            slot.root.visibility = View.VISIBLE
            slot.nameView.text = Typography.format(channel.name)
            slot.nameView.maxWidth = titleMaxWidth(isPlaying)
            slot.starView.setStarred(isFavorite, animate = false)
            if (selectOnTap) {
                slot.starView.setOnClickListener {
                    it.hapticConfirm()
                    toggleChannelFavorite(channel, animateStar = true)
                }
            } else {
                slot.starView.setOnClickListener(null)
            }

            if (isPlaying) {
                slot.playingBars.visibility = View.VISIBLE
                slot.playingBars.setRunning(isOpen)
                activePlayingIndicators.add(slot.playingBars)
            } else {
                slot.playingBars.setRunning(false)
                slot.playingBars.visibility = View.GONE
            }

            // 电视上红的是居中选中的那一项；手机上滚动只是浏览，红的始终是正在播的那个台
            applyChannelRowStyle(slot, selected = if (selectOnTap) isPlaying else isCenter)

            val current = ProgramGuide.current(channel.pid, now)
            if (current != null) {
                slot.programView.tag = current.title
                slot.programView.text = Typography.format(current.title)
                slot.programView.visibility = View.VISIBLE
                slot.timeView.text = ProgramOverlay.formatTimeRange(current.startAt, current.durationSec, tzOffsetMs)
                slot.timeView.visibility = View.VISIBLE
                slot.progressBar.setProgress(ProgramOverlay.computeProgress(current.startAt, current.durationSec, now))
                slot.progressBar.visibility = View.VISIBLE
            } else {
                slot.programView.tag = null
                slot.programView.visibility = View.GONE
                slot.timeView.visibility = View.GONE
                slot.progressBar.visibility = View.GONE
            }
            // 快照地址是按频道的实时截图，每档节目都是同一个；没有「正在播」时也照样有图
            SnapshotLoader.bind(slot.thumbView, ProgramGuide.snapshotUrl(channel.pid, now))

            slot.root.setOnClickListener {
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
        }
    }

    /** 无边框选中样式：选中条目整体变红（文字 + 缩略图进度条），其余条目保持白/灰 */
    private fun applyChannelRowStyle(row: ChannelRow, selected: Boolean) {
        if (selected) {
            row.nameView.setTextColor(BRAND_RED)
            row.programView.setTextColor(BRAND_RED_SUB)
            row.timeView.setTextColor(BRAND_RED_MUTED)
            row.progressBar.setFillColor(BRAND_RED)
        } else {
            row.nameView.setTextColor(Color.WHITE)
            row.programView.setTextColor(GRAY_SUB)
            row.timeView.setTextColor(GRAY_MUTED)
            row.progressBar.setFillColor(Color.WHITE)
        }
    }

    private fun createChannelRow(): ChannelRow {
        val rowRoot = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            clipChildren = false
            isClickable = true
            isFocusable = false
            setPadding(context.dp(ROW_H_PADDING_DP), 0, context.dp(ROW_H_PADDING_DP), 0)
            background = context.resources.getDrawable(R.drawable.channel_bg, context.theme)
            attachTouchPressScale()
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
        val thumbContainer = FrameLayout(context).apply {
            setBackgroundColor(THUMB_PLACEHOLDER_COLOR)
            outlineProvider = thumbOutlineProvider
            clipToOutline = true
            addView(
                thumbView,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                ),
            )
            addView(
                thumbBottomShade,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    context.dp(14),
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

        val nameView = TextView(context).apply {
            setTextColor(Color.WHITE)
            setTypeface(typeface, Typeface.BOLD)
            includeFontPadding = false
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        val playingBars = PlayingBarsView(context, BRAND_RED).apply {
            visibility = View.GONE
        }
        val titleRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(
                nameView,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ),
            )
            addView(
                playingBars,
                LinearLayout.LayoutParams(
                    context.dp(BARS_WIDTH_DP),
                    context.dp(BARS_HEIGHT_DP),
                ).apply { marginStart = context.dp(BARS_MARGIN_START_DP) },
            )
        }

        val programView = TextView(context).apply {
            setTextColor(GRAY_SUB)
            includeFontPadding = false
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        val timeView = TextView(context).apply {
            setTextColor(GRAY_MUTED)
            includeFontPadding = false
            maxLines = 1
            fontFeatureSettings = "tnum"
        }

        val textColumn = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            addView(titleRow)
            addView(
                programView,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = context.dp(4) },
            )
            addView(
                timeView,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = context.dp(3) },
            )
        }

        val starView = FavoriteStarView(context).apply {
            isClickable = selectOnTap
            isFocusable = false
            attachTouchPressScale(0.86f)
        }

        rowRoot.addView(
            thumbContainer,
            LinearLayout.LayoutParams(context.dp(THUMB_W_DP), context.dp(THUMB_H_DP)),
        )
        rowRoot.addView(
            textColumn,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = context.dp(NAME_MARGIN_START_DP)
            },
        )
        rowRoot.addView(
            starView,
            LinearLayout.LayoutParams(context.dp(STAR_SLOT_W_DP), context.dp(STAR_SLOT_H_DP)),
        )

        return ChannelRow(
            rowRoot,
            thumbContainer,
            thumbView,
            progressBar,
            nameView,
            playingBars,
            programView,
            timeView,
            starView,
        )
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
        }
    }

    private fun createGroupTab(title: String, index: Int): GroupTab {
        val label = TextView(context).apply {
            text = title
            setTextSize(TypedValue.COMPLEX_UNIT_SP, TAB_TEXT_SP)
            maxLines = 1
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
        }
        val weight = if (title.length >= 3) WIDE_TAB_WEIGHT else 1f
        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            isFocusable = false
            // 手机上把标签加到接近 48dp 的触摸目标；电视用遥控器，保持原来的紧凑高度
            val topPadding = context.dp(if (context.isTv()) 4 else 12)
            val bottomPadding = context.dp(if (context.isTv()) 10 else 15)
            setPadding(0, topPadding, 0, bottomPadding)
            layoutParams = LinearLayout.LayoutParams(
                0,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                weight,
            )
            addView(label)
            setOnClickListener {
                if (activeGroupIndex != index) {
                    selectGroup(index)
                }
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
        val thumbContainer: FrameLayout,
        val thumbView: ImageView,
        val progressBar: MiniProgressBar,
        val nameView: TextView,
        val playingBars: PlayingBarsView,
        val programView: TextView,
        val timeView: TextView,
        val starView: FavoriteStarView,
        var boundPid: String? = null,
    )

    /** 极简自绘五角星：未收藏空心暗灰描边，已收藏品牌红实心并带微弹性缩放 */
    private class FavoriteStarView(context: Context) : View(context) {
        private val density = resources.displayMetrics.density
        private val starPath = Path()
        private var lastSize = 0f
        private var starred = false
        private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = STAR_OUTLINE_COLOR
            style = Paint.Style.STROKE
            strokeWidth = (1.6f * density).coerceAtLeast(1.8f)
            strokeJoin = Paint.Join.ROUND
            strokeCap = Paint.Cap.ROUND
        }
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = BRAND_RED
            style = Paint.Style.FILL
        }

        fun setStarred(value: Boolean, animate: Boolean) {
            val changed = starred != value
            starred = value
            invalidate()
            if (animate && changed) {
                animate().cancel()
                scaleX = if (value) 0.72f else 0.85f
                scaleY = if (value) 0.72f else 0.85f
                animate()
                    .scaleX(1f)
                    .scaleY(1f)
                    .setDuration(Motion.PRESS_UP_MS)
                    .setInterpolator(Motion.FLUID_SPRING)
                    .start()
            }
        }

        override fun onDraw(canvas: Canvas) {
            val cx = width / 2f
            val cy = height / 2f
            val outerR = (STAR_ICON_DP * density) / 2f
            if (outerR <= 0f) return
            if (lastSize != outerR || starPath.isEmpty) {
                lastSize = outerR
                buildStarPath(cx, cy, outerR, outerR * 0.44f)
            }
            if (starred) {
                canvas.drawPath(starPath, fillPaint)
            } else {
                canvas.drawPath(starPath, strokePaint)
            }
        }

        private fun buildStarPath(cx: Float, cy: Float, outerR: Float, innerR: Float) {
            starPath.reset()
            for (i in 0 until 10) {
                val r = if (i % 2 == 0) outerR else innerR
                val angle = -PI / 2.0 + i * (PI / 5.0)
                val x = cx + (r * cos(angle)).toFloat()
                val y = cy + (r * sin(angle)).toFloat()
                if (i == 0) starPath.moveTo(x, y) else starPath.lineTo(x, y)
            }
            starPath.close()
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
        /** 滚轮惯性滑行上限：最多滑 12 行、不超过 780 ms，尾端减速更柔和 */
        private const val MAX_FLING_ROWS = 12
        private const val MAX_FLING_MS = 780
        /** 面板左滑收起：纵向位移是横向的 1.5 倍以上就归滚轮，不拦 */
        private const val SWIPE_DOMINANCE = 1.5f
        /** 拖过面板宽度的四分之一，或者甩得够快，就收起 */
        private const val CLOSE_DRAG_FRACTION = 0.25f
        private const val CLOSE_FLING_VELOCITY = 700f
        private const val PROGRESS_TICK_MS = 15_000L
        private const val MINUTES_PER_DAY = 24 * 60L

        private const val WHEEL_CENTER_SLOT = 3
        private const val WHEEL_SLOT_COUNT = WHEEL_CENTER_SLOT * 2 + 1
        private const val MIN_CIRCULAR_ITEMS = 5
        private const val EDGE_SLOT_FADE_START = 0.3f
        private const val EDGE_SLOT_FADE_END = 0.55f
        /** 电视端景深层级：居中行缩略图微放大、非居中行轻降透明度，随滚动连续插值 */
        private const val TV_OUTER_ROW_ALPHA = 0.72f
        private const val TV_CENTER_THUMB_SCALE = 1.05f

        private const val MIN_PANEL_WIDTH_DP = 216
        private const val COMPACT_PANEL_THRESHOLD_DP = 310
        /** 左侧选台栏保持精干（约 35.5%），把尽量大的空间留给右侧直播画面 */
        private const val PANEL_WIDTH_RATIO = 0.355f
        private const val PANEL_LEFT_PADDING_DP = 18
        private const val PANEL_RIGHT_PADDING_DP = 6
        private const val PANEL_TOP_PADDING_DP = 18
        private const val PANEL_BOTTOM_PADDING_DP = 10
        private const val EDGE_FADE_DP = 28

        // 严格四色体系：纯黑 #000000、品牌红 #FF4D4F、纯白 #FFFFFF、中性灰
        private const val BRAND_RED = 0xFFFF4D4F.toInt()
        private const val BRAND_RED_SUB = 0xCCFF4D4F.toInt()
        private const val BRAND_RED_MUTED = 0x88FF4D4F.toInt()
        private const val GRAY_SUB = 0xFFC9C9C9.toInt()
        private const val GRAY_MUTED = 0xFF9A9A9A.toInt()
        private const val THUMB_PLACEHOLDER_COLOR = 0xFF181818.toInt()

        private const val ROW_H_DP = 84
        private const val ROW_COMPACT_H_DP = 66
        private const val ROW_H_PADDING_DP = 4
        private const val THUMB_W_DP = 98
        private const val THUMB_H_DP = 55
        private const val THUMB_COMPACT_W_DP = 80
        private const val THUMB_COMPACT_H_DP = 45
        private const val THUMB_RADIUS_DP = 8
        private const val NAME_MARGIN_START_DP = 12
        private const val MINI_PROGRESS_HEIGHT_DP = 3
        private const val MINI_TRACK_COLOR = 0x55FFFFFF

        private const val FAVORITE_GROUP = "收藏"
        private const val LONG_PRESS_FAVORITE_MS = 420L
        private const val STAR_SLOT_W_DP = 40
        private const val STAR_SLOT_H_DP = 40
        private const val STAR_ICON_DP = 20f
        private const val STAR_OUTLINE_COLOR = 0xFF5C5C5C.toInt()

        private const val TAB_TEXT_SP = 17f
        private const val COMPACT_TAB_TEXT_SP = 14.5f
        private const val WIDE_TAB_WEIGHT = 1.25f
        private const val GROUP_SWITCH_SHIFT_DP = 18
        private const val SHORT_BAR_W_DP = 14
        private const val SHORT_BAR_H_DP = 2

        /**
         * 短底杠（14×2dp、圆头、品牌红）：分组标签下和设置页光标停着的选项下是同一条，
         * 尺寸和颜色只在这里定一次。默认不显示。
         */
        internal fun cursorBar(context: Context, topMargin: Int): View =
            View(context).apply {
                background = GradientDrawable().apply {
                    setColor(BRAND_RED)
                    cornerRadius = context.dp(2).toFloat()
                }
                visibility = View.INVISIBLE
                layoutParams = LinearLayout.LayoutParams(
                    context.dp(SHORT_BAR_W_DP),
                    context.dp(SHORT_BAR_H_DP).coerceAtLeast(3),
                ).apply { this.topMargin = topMargin }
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
