package com.zentv.app

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.animation.DecelerateInterpolator
import android.view.animation.LinearInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.zentv.app.data.Channel
import com.zentv.app.data.Channels
import com.zentv.app.data.ProgramGuide
import com.zentv.app.data.SnapshotLoader
import com.zentv.app.data.YspClient
import com.zentv.app.player.AudioCapability.isPlayable
import java.util.TimeZone
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * 播放页左侧选台侧边栏（严格四色体系：纯黑、品牌红、纯白、中性灰）。
 *
 * - 顶部标签：选中为红色加粗 + 红色短底杠，未选中为纯白；
 * - 频道列表采用首尾相连的环形滚轮：当前选中频道永远固定在正中央，上下始终完整露出相邻频道；
 * - 上下键在频道列表与画质列表中都直接实时切换（无需再按确定），动态音浪同步跟随；
 * - 展开后常驻不自动收起，按确定/返回/菜单键或点右侧区域收起并恢复全屏。
 */
class ChannelDrawer(
    private val context: Context,
    channels: List<Channel>,
    private val pids: List<String>,
    private val onChannelSelected: (Channel) -> Unit,
    private val onChannelPreview: (Channel) -> Unit,
    private val onQualitySelected: (YspClient.Definition) -> Unit,
    private val onQualityPreview: (YspClient.Definition) -> Unit,
    private val onVisibilityChanged: (Boolean) -> Unit = {},
) {

    private val groups: List<String> = Channels.groups(channels)
    private val channelsByGroup: Map<String, List<Channel>> = channels.groupBy { it.group }

    /** 环形频道滚轮固定的 7 个槽位（偏移 -3..+3，中间 5 个可见、首尾 2 个供丝滑过渡） */
    private val wheelSlots = ArrayList<ChannelRow>(WHEEL_SLOT_COUNT)
    private val qualityRows = ArrayList<QualityRow>()
    private val qualityRowPool = ArrayList<QualityRow>()
    private val activePlayingIndicators = ArrayList<PlayingBarsView>()
    private val emptyQualityTip: TextView by lazy { createEmptyQualityTip() }

    private val root: FrameLayout
    private val panel: LinearLayout
    private val wheelViewport: FrameLayout
    private val wheelTrack: FrameLayout
    private val qualityListContainer: LinearLayout
    private val groupTabs = ArrayList<GroupTab>()

    private val slideInterpolator = DecelerateInterpolator(1.6f)
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private val handler = Handler(Looper.getMainLooper())

    /** 侧边栏常驻不收起，进度条要自己往前爬：15 秒一格，只动进度和时间，不重建行 */
    private val progressTicker = object : Runnable {
        override fun run() {
            if (!isOpen || activeGroupIndex == qualityIndex) return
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

    private var activeQualities: List<YspClient.Definition> = emptyList()
    private var focusedQualityIndex = 0

    private var containerWidthPx = context.resources.displayMetrics.widthPixels
    private var lastScreenWidth = -1
    private var lastViewportHeight = -1

    /** 频道名这一列可用的宽度，长名字在这之前省略，别把右边的音浪挤出去 */
    private var titleTextWidth = 0

    /** 当前频道的画质清单，服务端下发，随频道变化 */
    private var definitions: List<YspClient.Definition> = emptyList()

    /** 服务端实际给的那一档，画质页拿它标正在播放的动态音浪 */
    private var currentFn: String = ""

    /** 画质页排在分组标签最后 */
    private val qualityIndex: Int get() = groups.size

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

        panel = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.BLACK)
            isClickable = true
            setPadding(context.dp(PANEL_LEFT_PADDING_DP), context.dp(18), context.dp(PANEL_RIGHT_PADDING_DP), context.dp(10))
        }

        groupTabs += groups.mapIndexed { index, group -> createGroupTab(group, index) }
        groupTabs += createGroupTab("画质", qualityIndex)
        panel.addView(
            LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                groupTabs.forEach { addView(it.container) }
            },
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = context.dp(8) },
        )

        wheelTrack = FrameLayout(context).apply {
            clipChildren = false
        }
        repeat(WHEEL_SLOT_COUNT) { slotIndex ->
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
            row.slotIndex = slotIndex
        }

        qualityListContainer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
        }

        val topFade = View(context).apply {
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(Color.BLACK, Color.TRANSPARENT),
            )
        }
        val bottomFade = View(context).apply {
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
                qualityListContainer,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                ),
            )
            addView(
                topFade,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    context.dp(EDGE_FADE_DP),
                    Gravity.TOP,
                ),
            )
            addView(
                bottomFade,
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

    /** 触屏在左侧滚轮区上下滑动可无限循环切台，轻点任意行直接选台并收起 */
    private fun createWheelViewport(): FrameLayout {
        var downY = 0f
        var lastY = 0f
        var dragging = false
        var draggedSteps = false

        return object : FrameLayout(context) {
            override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
                if (activeGroupIndex == qualityIndex || activeChannels.size <= 1) return false
                when (ev.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        downY = ev.y
                        lastY = ev.y
                        dragging = false
                        draggedSteps = false
                    }
                    MotionEvent.ACTION_MOVE -> {
                        if (abs(ev.y - downY) > touchSlop) {
                            dragging = true
                            lastY = ev.y
                            wheelTrack.animate().cancel()
                            return true
                        }
                    }
                }
                return false
            }

            override fun onTouchEvent(ev: MotionEvent): Boolean {
                if (activeGroupIndex == qualityIndex || activeChannels.size <= 1) {
                    return super.onTouchEvent(ev)
                }
                val stepPx = rowHeightPx().toFloat().coerceAtLeast(1f)
                when (ev.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        downY = ev.y
                        lastY = ev.y
                        dragging = false
                        draggedSteps = false
                        wheelTrack.animate().cancel()
                        return true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dy = ev.y - lastY
                        lastY = ev.y
                        if (!dragging && abs(ev.y - downY) > touchSlop) dragging = true
                        if (dragging) {
                            var tx = wheelTrack.translationY + dy
                            var delta = 0
                            while (tx <= -stepPx) {
                                tx += stepPx
                                delta++
                            }
                            while (tx >= stepPx) {
                                tx -= stepPx
                                delta--
                            }
                            wheelTrack.translationY = tx
                            updateWheelSlotAlpha()
                            if (delta != 0) {
                                draggedSteps = true
                                shiftCenterChannel(delta, animate = false, preview = true)
                            }
                        }
                        return true
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        if (dragging) {
                            var extra = 0
                            if (wheelTrack.translationY <= -stepPx * 0.45f) extra = 1
                            else if (wheelTrack.translationY >= stepPx * 0.45f) extra = -1
                            if (extra != 0) {
                                wheelTrack.translationY += extra * stepPx
                                shiftCenterChannel(extra, animate = false, preview = true)
                            } else if (draggedSteps) {
                                // 已在拖动中切过台，回到对齐位置即可
                            }
                            wheelTrack.animate()
                                .translationY(0f)
                                .setDuration(SLIDE_MS)
                                .setInterpolator(slideInterpolator)
                                .setUpdateListener { updateWheelSlotAlpha() }
                                .withEndAction { updateWheelSlotAlpha() }
                                .start()
                        }
                        dragging = false
                        return true
                    }
                }
                return super.onTouchEvent(ev)
            }
        }
    }

    fun open(currentChannel: Channel?) {
        playingPid = currentChannel?.pid
        val groupIdx = currentChannel?.let { groups.indexOf(it.group) } ?: 0
        activeGroupIndex = if (groupIdx >= 0) groupIdx else 0

        updateLayoutForScreenWidth()
        val wasOpen = isOpen
        isOpen = true
        root.animate().cancel()
        if (root.visibility != View.VISIBLE) {
            root.alpha = 0f
            root.visibility = View.VISIBLE
        }
        root.animate().alpha(1f).setDuration(FADE_MS).start()
        renderActiveGroup()
        ProgramGuide.refresh(context, pids)
        if (!wasOpen) onVisibilityChanged(true)
    }

    /** 节目单到达后就地刷新滚轮上的节目名、时间、进度条与快照 */
    fun refreshPrograms() {
        if (!isOpen || activeGroupIndex == qualityIndex) return
        bindWheelSlots()
    }

    fun close(immediate: Boolean = false) {
        val wasOpen = isOpen
        isOpen = false
        stopProgressTicker()
        stopPlayingAnimations()
        wheelTrack.animate().setUpdateListener(null).cancel()
        wheelTrack.translationY = 0f
        updateWheelSlotAlpha()
        root.animate().cancel()
        if (immediate) {
            root.alpha = 0f
            root.visibility = View.GONE
        } else if (root.visibility == View.VISIBLE) {
            root.animate()
                .alpha(0f)
                .setDuration(FADE_MS)
                .withEndAction {
                    if (!isOpen) root.visibility = View.GONE
                }
                .start()
        }
        if (wasOpen) onVisibilityChanged(false)
    }

    fun destroy() {
        handler.removeCallbacksAndMessages(null)
        stopPlayingAnimations()
        wheelTrack.animate().setUpdateListener(null).cancel()
        root.animate().cancel()
        isOpen = false
    }

    /** 退后台或低内存时把缩略图从视图上摘掉；图片缓存由 SnapshotLoader.trim 一起释放 */
    fun clearSnapshots() {
        for (slot in wheelSlots) {
            SnapshotLoader.clearTarget(slot.thumbView)
        }
    }

    fun setDefinitions(list: List<YspClient.Definition>, current: String) {
        val changed = definitions != list || currentFn != current
        definitions = list
        currentFn = current
        if (changed && isOpen && activeGroupIndex == qualityIndex) {
            renderActiveGroup()
        }
    }

    private fun visibleDefinitions(): List<YspClient.Definition> =
        definitions.filter { isPlayable(it) }

    fun handleKeyEvent(event: KeyEvent): Boolean {
        if (!isOpen) return false
        if (event.action == KeyEvent.ACTION_DOWN) {
            when (event.keyCode) {
                KeyEvent.KEYCODE_MENU -> {
                    if (event.repeatCount == 0) close()
                    return true
                }
                KeyEvent.KEYCODE_DPAD_LEFT -> {
                    if (event.repeatCount == 0) switchGroup(-1)
                    return true
                }
                KeyEvent.KEYCODE_DPAD_RIGHT -> {
                    if (event.repeatCount == 0) switchGroup(1)
                    return true
                }
                KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_CHANNEL_UP -> {
                    if (activeGroupIndex == qualityIndex) stepQuality(-1) else stepChannel(-1)
                    return true
                }
                KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_CHANNEL_DOWN -> {
                    if (activeGroupIndex == qualityIndex) stepQuality(1) else stepChannel(1)
                    return true
                }
                KeyEvent.KEYCODE_DPAD_CENTER,
                KeyEvent.KEYCODE_ENTER,
                KeyEvent.KEYCODE_NUMPAD_ENTER,
                -> {
                    if (event.repeatCount == 0) confirmCurrentSelection()
                    return true
                }
            }
        }
        return false
    }

    /** 按确定键：若停在别的分组还没切过则先切过去，然后收起侧边栏放大全屏 */
    private fun confirmCurrentSelection() {
        if (activeGroupIndex == qualityIndex) {
            val def = activeQualities.getOrNull(focusedQualityIndex)
            close()
            if (def != null) onQualitySelected(def)
        } else {
            val ch = activeChannels.getOrNull(centerChannelIndex)
            close()
            if (ch != null) onChannelSelected(ch)
        }
    }

    /** 频道列表按上下键：首尾相连循环滚动，选中项永远固定在正中央，并立刻实时换台 */
    private fun stepChannel(delta: Int) {
        if (activeChannels.isEmpty()) return
        shiftCenterChannel(delta, animate = true, preview = true)
    }

    private fun shiftCenterChannel(delta: Int, animate: Boolean, preview: Boolean) {
        val count = activeChannels.size
        if (count == 0) return
        centerChannelIndex = circularIndex(centerChannelIndex, delta, count)
        val target = activeChannels[centerChannelIndex]
        if (preview) {
            playingPid = target.pid
        }
        bindWheelSlots()
        if (animate) {
            val stepPx = rowHeightPx().toFloat()
            wheelTrack.animate().cancel()
            val startOffset = (wheelTrack.translationY + delta * stepPx)
                .coerceIn(-stepPx * 2f, stepPx * 2f)
            wheelTrack.translationY = startOffset
            wheelTrack.animate()
                .translationY(0f)
                .setDuration(SLIDE_MS)
                .setInterpolator(slideInterpolator)
                .setUpdateListener { updateWheelSlotAlpha() }
                .withEndAction { updateWheelSlotAlpha() }
                .start()
        }
        if (preview) {
            onChannelPreview(target)
        }
    }

    /** 画质列表按上下键：首尾循环并立刻切换画质，动态音浪同步跟随，无需再按确定 */
    private fun stepQuality(delta: Int) {
        val count = activeQualities.size
        if (count <= 1) return
        focusedQualityIndex = circularIndex(focusedQualityIndex, delta, count)
        val target = activeQualities[focusedQualityIndex]
        currentFn = target.fn
        updateQualityRowStates()
        onQualityPreview(target)
    }

    private fun switchGroup(delta: Int) {
        if (groupTabs.size <= 1) return
        selectGroup((activeGroupIndex + delta + groupTabs.size) % groupTabs.size)
    }

    /** 切换分组：落到频道分组且当前播放台不在该组时，直接实时切到该组居中的第一个频道 */
    private fun selectGroup(index: Int) {
        activeGroupIndex = index
        renderActiveGroup()
        if (activeGroupIndex != qualityIndex) {
            val target = activeChannels.getOrNull(centerChannelIndex)
            if (target != null && target.pid != playingPid) {
                playingPid = target.pid
                bindWheelSlots()
                onChannelPreview(target)
            }
        }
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
        val thumbW = context.dp(if (compact) THUMB_COMPACT_W_DP else THUMB_W_DP)
        val thumbH = context.dp(if (compact) THUMB_COMPACT_H_DP else THUMB_H_DP)
        val rowH = rowHeightPx()
        titleTextWidth = (
            computePanelWidth() -
                context.dp(PANEL_LEFT_PADDING_DP + PANEL_RIGHT_PADDING_DP) -
                context.dp(ROW_H_PADDING_DP * 2) -
                thumbW -
                context.dp(NAME_MARGIN_START_DP)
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
        for (slotIndex in 0 until wheelSlots.size) {
            val offset = slotIndex - WHEEL_CENTER_SLOT
            val row = wheelSlots[slotIndex]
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
     * 滚轮最上/最下那两个槽位是给滑动过渡用的，静止时只露出几像素会被误看成一条残字。
     * 按当前露出比例淡入淡出：露出不到 30% 完全透明，露到 55% 就完全实。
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
            slot.root.alpha = ((fraction - EDGE_SLOT_FADE_START) / (EDGE_SLOT_FADE_END - EDGE_SLOT_FADE_START))
                .coerceIn(0f, 1f)
        }
    }

    private fun stopPlayingAnimations() {
        for (bars in activePlayingIndicators) {
            bars.setRunning(false)
        }
        activePlayingIndicators.clear()
    }

    private fun recycleQualityRows() {
        for (row in qualityRows) {
            row.root.setOnClickListener(null)
            row.playingBars.setRunning(false)
            qualityRowPool.add(row)
        }
        qualityRows.clear()
        qualityListContainer.removeAllViews()
    }

    private fun renderActiveGroup() {
        groupTabs.forEachIndexed { index, tab ->
            val selected = index == activeGroupIndex
            tab.label.setTextColor(if (selected) BRAND_RED else Color.WHITE)
            tab.label.setTypeface(null, if (selected) Typeface.BOLD else Typeface.NORMAL)
            tab.indicator.visibility = if (selected) View.VISIBLE else View.INVISIBLE
        }

        stopPlayingAnimations()
        wheelTrack.animate().cancel()
        wheelTrack.translationY = 0f

        if (activeGroupIndex == qualityIndex) {
            stopProgressTicker()
            wheelTrack.visibility = View.GONE
            qualityListContainer.visibility = View.VISIBLE
            for (slot in wheelSlots) {
                SnapshotLoader.clearTarget(slot.thumbView)
            }
            renderQualityList()
        } else {
            recycleQualityRows()
            qualityListContainer.visibility = View.GONE
            wheelTrack.visibility = View.VISIBLE
            val groupName = groups.getOrNull(activeGroupIndex) ?: return
            activeChannels = channelsByGroup[groupName].orEmpty()
            val playingIdx = activeChannels.indexOfFirst { it.pid == playingPid }
            centerChannelIndex = if (playingIdx >= 0) playingIdx else 0
            applyWheelDensity()
            positionWheelSlots()
            bindWheelSlots()
            startProgressTicker()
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
     * 只刷新正在播的进度和时间；节目名变了（跨到下一档）才重绑整轮，
     * 免得每 15 秒都把音浪动画和快照请求重置一遍。
     */
    private fun refreshProgress() {
        val count = activeChannels.size
        if (count == 0) return
        val now = ProgramGuide.nowSec()
        val tzOffsetMs = TimeZone.getDefault().getOffset(now * 1000L)
        val allowCircular = count >= MIN_CIRCULAR_ITEMS
        var programChanged = false
        for (slotIndex in 0 until wheelSlots.size) {
            val offset = slotIndex - WHEEL_CENTER_SLOT
            val itemIdx = if (allowCircular) {
                circularIndex(centerChannelIndex, offset, count)
            } else {
                centerChannelIndex + offset
            }
            if (itemIdx !in 0 until count) continue
            val slot = wheelSlots[slotIndex]
            val current = ProgramGuide.current(activeChannels[itemIdx].pid, now)
            if (current == null) {
                if (slot.programView.visibility == View.VISIBLE) programChanged = true
                continue
            }
            if (slot.programView.text != current.title) {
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

        for (slotIndex in 0 until wheelSlots.size) {
            val offset = slotIndex - WHEEL_CENTER_SLOT
            val slot = wheelSlots[slotIndex]
            val itemIdx = if (allowCircular) {
                circularIndex(centerChannelIndex, offset, count)
            } else {
                centerChannelIndex + offset
            }
            if (itemIdx !in 0 until count) {
                slot.root.visibility = View.INVISIBLE
                slot.root.setOnClickListener(null)
                slot.playingBars.setRunning(false)
                slot.playingBars.visibility = View.GONE
                SnapshotLoader.clearTarget(slot.thumbView)
                continue
            }

            val channel = activeChannels[itemIdx]
            val isCenter = offset == 0
            val isPlaying = channel.pid == playingPid
            slot.root.visibility = View.VISIBLE
            slot.nameView.text = channel.name
            slot.nameView.maxWidth = titleMaxWidth(isPlaying)

            if (isPlaying) {
                slot.playingBars.visibility = View.VISIBLE
                slot.playingBars.setRunning(isOpen)
                activePlayingIndicators.add(slot.playingBars)
            } else {
                slot.playingBars.setRunning(false)
                slot.playingBars.visibility = View.GONE
            }

            applyChannelRowStyle(slot, selected = isCenter)

            val current = ProgramGuide.current(channel.pid, now)
            if (current != null) {
                slot.programView.text = current.title
                slot.programView.visibility = View.VISIBLE
                slot.timeView.text = ProgramOverlay.formatTimeRange(current.startAt, current.durationSec, tzOffsetMs)
                slot.timeView.visibility = View.VISIBLE
                slot.progressBar.setProgress(ProgramOverlay.computeProgress(current.startAt, current.durationSec, now))
                slot.progressBar.visibility = View.VISIBLE
                SnapshotLoader.bind(slot.thumbView, current.snapshotUrl)
            } else {
                slot.programView.visibility = View.GONE
                slot.timeView.visibility = View.GONE
                slot.progressBar.visibility = View.GONE
                SnapshotLoader.clearTarget(slot.thumbView)
            }

            slot.root.setOnClickListener {
                close()
                onChannelSelected(channel)
            }
        }
    }

    private fun renderQualityList() {
        recycleQualityRows()
        activeQualities = visibleDefinitions()
        if (activeQualities.isEmpty()) {
            qualityListContainer.addView(emptyQualityTip)
            return
        }
        val currentIdx = activeQualities.indexOfFirst { it.fn == currentFn }
        focusedQualityIndex = if (currentIdx >= 0) currentIdx else 0
        activeQualities.forEachIndexed { idx, def ->
            val row = obtainQualityRow(def.name) {
                focusedQualityIndex = idx
                currentFn = def.fn
                close()
                onQualitySelected(def)
            }
            qualityRows.add(row)
            qualityListContainer.addView(row.root)
        }
        updateQualityRowStates()
    }

    private fun updateQualityRowStates() {
        stopPlayingAnimations()
        qualityRows.forEachIndexed { idx, row ->
            val selected = idx == focusedQualityIndex
            val isCurrent = activeQualities.getOrNull(idx)?.fn == currentFn
            row.nameView.setTextColor(if (selected) BRAND_RED else Color.WHITE)
            row.nameView.setTypeface(null, if (selected) Typeface.BOLD else Typeface.NORMAL)
            if (isCurrent) {
                row.playingBars.visibility = View.VISIBLE
                row.playingBars.setRunning(isOpen)
                activePlayingIndicators.add(row.playingBars)
            } else {
                row.playingBars.setRunning(false)
                row.playingBars.visibility = View.GONE
            }
        }
    }

    /** 无边框选中样式：中心选中条目整体变红（文字 + 缩略图进度条），相邻条目保持干净白/灰 */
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
            isClickable = true
            isFocusable = false
            setPadding(context.dp(ROW_H_PADDING_DP), 0, context.dp(ROW_H_PADDING_DP), 0)
            background = context.resources.getDrawable(R.drawable.channel_bg, context.theme)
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
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        val timeView = TextView(context).apply {
            setTextColor(GRAY_MUTED)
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

        return ChannelRow(
            rowRoot,
            thumbContainer,
            thumbView,
            progressBar,
            nameView,
            playingBars,
            programView,
            timeView,
        )
    }

    private fun createGroupTab(title: String, index: Int): GroupTab {
        val label = TextView(context).apply {
            text = title
            setTextSize(TypedValue.COMPLEX_UNIT_SP, TAB_TEXT_SP)
            maxLines = 1
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
        }
        val indicator = View(context).apply {
            background = GradientDrawable().apply {
                setColor(BRAND_RED)
                cornerRadius = context.dp(2).toFloat()
            }
            visibility = View.INVISIBLE
        }
        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            isFocusable = false
            setPadding(0, context.dp(4), 0, context.dp(4))
            layoutParams = LinearLayout.LayoutParams(
                0,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                1f,
            )
            addView(label)
            addView(
                indicator,
                LinearLayout.LayoutParams(
                    context.dp(TAB_INDICATOR_W_DP),
                    context.dp(TAB_INDICATOR_H_DP).coerceAtLeast(3),
                ).apply { topMargin = context.dp(5) },
            )
            setOnClickListener {
                if (activeGroupIndex != index) {
                    selectGroup(index)
                }
            }
        }
        return GroupTab(container, label, indicator)
    }

    private fun obtainQualityRow(
        label: CharSequence,
        onClick: () -> Unit,
    ): QualityRow {
        val row = if (qualityRowPool.isNotEmpty()) {
            qualityRowPool.removeAt(qualityRowPool.lastIndex)
        } else {
            createQualityRow()
        }
        row.nameView.text = label
        row.root.setOnClickListener { onClick() }
        return row
    }

    private fun createQualityRow(): QualityRow {
        val rowRoot = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            isClickable = true
            isFocusable = false
            setPadding(context.dp(12), context.dp(16), context.dp(12), context.dp(16))
            background = context.resources.getDrawable(R.drawable.channel_bg, context.theme)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = context.dp(6) }
        }
        val nameView = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, QUALITY_TEXT_SP)
            setTextColor(Color.WHITE)
            maxLines = 1
        }
        val playingBars = PlayingBarsView(context, BRAND_RED).apply {
            visibility = View.GONE
        }
        rowRoot.addView(nameView)
        rowRoot.addView(
            playingBars,
            LinearLayout.LayoutParams(
                context.dp(BARS_WIDTH_DP),
                context.dp(BARS_HEIGHT_DP),
            ).apply { marginStart = context.dp(10) },
        )
        return QualityRow(rowRoot, nameView, playingBars)
    }

    private fun createEmptyQualityTip(): TextView {
        return TextView(context).apply {
            text = "暂时没有可选的画质"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setTextColor(GRAY_MUTED)
            gravity = Gravity.CENTER
            setPadding(context.dp(12), context.dp(24), context.dp(12), context.dp(24))
        }
    }

    private class GroupTab(
        val container: LinearLayout,
        val label: TextView,
        val indicator: View,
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
        var slotIndex: Int = 0,
    )

    private class QualityRow(
        val root: LinearLayout,
        val nameView: TextView,
        val playingBars: PlayingBarsView,
    )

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

    /**
     * 正在播放频道/画质旁的三柱动态音浪符号（零三方依赖、onDraw 零分配）：
     * 只在侧边栏展开且挂在窗口上时运行动画，关闭或回收入池立即停掉，不占后台电量和 CPU。
     */
    private class PlayingBarsView(context: Context, color: Int) : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = color
            style = Paint.Style.FILL
        }
        private val barRect = RectF()
        private var phase: Float = 0.2f
        private var wantRunning: Boolean = false
        private val animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = BARS_CYCLE_MS
            repeatCount = ValueAnimator.INFINITE
            interpolator = LinearInterpolator()
            addUpdateListener { anim ->
                phase = anim.animatedValue as Float
                invalidate()
            }
        }

        fun setRunning(running: Boolean) {
            wantRunning = running
            syncAnimator()
        }

        override fun onAttachedToWindow() {
            super.onAttachedToWindow()
            syncAnimator()
        }

        override fun onDetachedFromWindow() {
            animator.cancel()
            super.onDetachedFromWindow()
        }

        override fun onVisibilityChanged(changedView: View, visibility: Int) {
            super.onVisibilityChanged(changedView, visibility)
            syncAnimator()
        }

        private fun syncAnimator() {
            val active = wantRunning && isAttachedToWindow && visibility == VISIBLE
            if (active) {
                if (!animator.isRunning) animator.start()
            } else if (animator.isRunning) {
                animator.cancel()
            }
        }

        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return
            val barW = w / 5f
            val gap = barW
            val radius = barW / 2f
            for (i in 0 until 3) {
                val angle = 2.0 * PI * phase + BAR_PHASE_OFFSETS[i]
                val fraction = 0.25f + 0.75f * (0.5f + 0.5f * sin(angle).toFloat())
                val barH = (h * fraction).coerceAtLeast(barW)
                val left = i * (barW + gap)
                barRect.set(left, h - barH, left + barW, h)
                canvas.drawRoundRect(barRect, radius, radius, paint)
            }
        }
    }

    companion object {
        private const val FADE_MS = 150L
        private const val SLIDE_MS = 150L
        private const val PROGRESS_TICK_MS = 15_000L
        private const val MINUTES_PER_DAY = 24 * 60L

        private const val WHEEL_CENTER_SLOT = 3
        private const val WHEEL_SLOT_COUNT = WHEEL_CENTER_SLOT * 2 + 1
        private const val MIN_CIRCULAR_ITEMS = 5
        private const val EDGE_SLOT_FADE_START = 0.3f
        private const val EDGE_SLOT_FADE_END = 0.55f

        private const val MIN_PANEL_WIDTH_DP = 216
        private const val COMPACT_PANEL_THRESHOLD_DP = 310
        /** 左侧选台栏保持精干（约 35.5%），把尽量大的空间留给右侧直播画面 */
        private const val PANEL_WIDTH_RATIO = 0.355f
        private const val PANEL_LEFT_PADDING_DP = 18
        private const val PANEL_RIGHT_PADDING_DP = 6
        private const val EDGE_FADE_DP = 28

        // 严格四色体系：纯黑 (#000000)、品牌红 (#FF4D4F)、纯白 (#FFFFFF)、中性灰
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

        private const val BARS_WIDTH_DP = 13
        private const val BARS_HEIGHT_DP = 13
        private const val BARS_MARGIN_START_DP = 8
        private const val BARS_CYCLE_MS = 900L
        private val BAR_PHASE_OFFSETS = doubleArrayOf(0.0, 2.1, 4.2)

        private const val TAB_TEXT_SP = 17f
        private const val TAB_INDICATOR_W_DP = 14
        private const val TAB_INDICATOR_H_DP = 2

        private const val QUALITY_TEXT_SP = 20f

        /** 首尾相连的环形下标换算（支持任意正负偏移，结果始终落在 0..size-1）。 */
        internal fun circularIndex(center: Int, offset: Int, size: Int): Int {
            if (size <= 0) return 0
            return (((center + offset) % size) + size) % size
        }

        /** 本地时区的「时:分」（兼容 API 21 的欧几里得取模，负数时间戳或负时区偏移也不会产出负数）。 */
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
