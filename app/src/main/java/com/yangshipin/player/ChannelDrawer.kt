package com.yangshipin.player

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Outline
import android.graphics.Paint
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
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.ViewTreeObserver
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.yangshipin.player.data.Channel
import com.yangshipin.player.data.Channels
import com.yangshipin.player.data.ProgramGuide
import com.yangshipin.player.data.SnapshotLoader
import com.yangshipin.player.data.YspClient
import com.yangshipin.player.player.AudioCapability.isPlayable
import java.util.TimeZone

/**
 * 播放页左侧选台侧边栏。
 *
 * 每个频道展示 16:9 实时节目快照（底部附细进度条）、频道名、当前节目与播出时间段；
 * 遥控器按确定键/菜单键呼出，左右键切分组（最后一页是画质），上下键移动焦点，
 * 确定键立即换台，返回键或 8 秒无操作自动收起。
 */
class ChannelDrawer(
    private val context: Context,
    channels: List<Channel>,
    private val pids: List<String>,
    private val onChannelSelected: (Channel) -> Unit,
    private val onQualitySelected: (YspClient.Definition) -> Unit,
    private val onVisibilityChanged: (Boolean) -> Unit = {},
) {

    private val groups: List<String> = Channels.groups(channels)
    private val channelsByGroup: Map<String, List<Channel>> = channels.groupBy { it.group }
    private val channelsByPid: Map<String, Channel> = channels.associateBy { it.pid }

    /** 当前分组里每个频道对应的复用行，节目单到达时就地更新文字、进度和快照 */
    private val activeRows = HashMap<String, ChannelRow>()

    /** 复用池：切分组或开关侧边栏时不反复创建几十个视图和 Drawable */
    private val channelRowPool = ArrayList<ChannelRow>()
    private val qualityViewPool = ArrayList<TextView>()
    private val emptyQualityTip: TextView by lazy { createEmptyQualityTip() }

    private val handler = Handler(Looper.getMainLooper())
    private val autoCloseRunnable = Runnable { close() }

    private val root: FrameLayout
    private val panel: LinearLayout
    private val panelWrapper: LinearLayout
    private val channelListContainer: LinearLayout
    private val channelScroll: ScrollView
    private val groupTabViews = ArrayList<TextView>()

    private val selectedTabBackground = GradientDrawable().apply {
        setColor(FOCUS_COLOR)
        cornerRadius = context.dp(8).toFloat()
    }

    private val thumbOutlineProvider = object : ViewOutlineProvider() {
        private val radiusPx = context.dp(THUMB_RADIUS_DP).toFloat()
        override fun getOutline(view: View, outline: Outline) {
            outline.setRoundRect(0, 0, view.width, view.height, radiusPx)
        }
    }

    private var activeGroupIndex = 0
    private var playingPid: String? = null
    private var lastScreenWidth = -1

    /** 当前频道的画质清单，服务端下发，随频道变化 */
    private var definitions: List<YspClient.Definition> = emptyList()

    /** 服务端实际给的那一档，画质页拿它标「正在看」 */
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
                scheduleAutoClose()
                return super.dispatchTouchEvent(ev)
            }
        }.apply {
            setBackgroundColor(Color.TRANSPARENT)
            visibility = View.GONE
            isClickable = true
            setOnClickListener { close() }
        }

        val panelPadding = context.dp(PANEL_PADDING_DP)
        panel = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(PANEL_COLOR)
            isClickable = true
            setPadding(panelPadding, context.dp(20), panelPadding, context.dp(14))
        }

        groupTabViews += groups.mapIndexed { index, group -> createGroupTab(group, index) }
        groupTabViews += createGroupTab("画质", qualityIndex)
        panel.addView(
            LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                groupTabViews.forEach { addView(it) }
            },
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = context.dp(12) },
        )

        panel.addView(
            View(context).apply { setBackgroundColor(DIVIDER_COLOR) },
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                context.dp(1).coerceAtLeast(1),
            ).apply { bottomMargin = context.dp(10) },
        )

        channelListContainer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }
        channelScroll = ScrollView(context).apply {
            isVerticalScrollBarEnabled = false
            addView(channelListContainer)
        }
        panel.addView(
            channelScroll,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f,
            ),
        )

        val hint = TextView(context).apply {
            text = if (context.isTv()) {
                "左右切分组 · 确定换台 · 返回关闭"
            } else {
                "点分组切换 · 上下滑换台 · 点右侧关闭"
            }
            setTextSize(TypedValue.COMPLEX_UNIT_SP, HINT_TEXT_SP)
            setTextColor(HINT_COLOR)
            gravity = Gravity.CENTER
            setPadding(0, context.dp(8), 0, 0)
        }
        panel.addView(
            hint,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )

        val rightDivider = View(context).apply { setBackgroundColor(RIGHT_DIVIDER_COLOR) }
        panelWrapper = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(panel, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
            addView(
                rightDivider,
                LinearLayout.LayoutParams(
                    context.dp(1).coerceAtLeast(1),
                    ViewGroup.LayoutParams.MATCH_PARENT,
                ),
            )
        }

        root.addView(
            panelWrapper,
            FrameLayout.LayoutParams(
                computePanelWidth(),
                ViewGroup.LayoutParams.MATCH_PARENT,
                Gravity.START,
            ),
        )
        updateLayoutForScreenWidth()
    }

    /** 正在播放的视频缩小到右侧展示时，右侧点击区域保持透明不压暗画面；未播放时铺一层半透暗底 */
    fun setVideoShrunkMode(shrunk: Boolean) {
        root.setBackgroundColor(if (shrunk) Color.TRANSPARENT else FALLBACK_BACKDROP_COLOR)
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
        scheduleAutoClose()
        if (!wasOpen) onVisibilityChanged(true)
    }

    /** 节目单到达后就地刷新当前分组的节目名、时间、进度条与快照，焦点和滚动位置不动 */
    fun refreshPrograms() {
        if (!isOpen) return
        val now = ProgramGuide.nowSec()
        val tzOffsetMs = TimeZone.getDefault().getOffset(now * 1000L)
        activeRows.forEach { (pid, row) ->
            val channel = channelsByPid[pid] ?: return@forEach
            bindChannelRow(row, channel, pid == playingPid, now, tzOffsetMs)
        }
    }

    fun close(immediate: Boolean = false) {
        handler.removeCallbacks(autoCloseRunnable)
        val wasOpen = isOpen
        isOpen = false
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
        root.animate().cancel()
        isOpen = false
    }

    fun setDefinitions(list: List<YspClient.Definition>, current: String) {
        definitions = list
        currentFn = current
        if (isOpen && activeGroupIndex == qualityIndex) {
            renderActiveGroup()
        }
    }

    private fun visibleDefinitions(): List<YspClient.Definition> =
        definitions.filter { isPlayable(it) }

    fun handleKeyEvent(event: KeyEvent): Boolean {
        if (!isOpen) return false
        if (event.action == KeyEvent.ACTION_DOWN) {
            scheduleAutoClose()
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
            }
        }
        return false
    }

    private fun switchGroup(delta: Int) {
        if (groupTabViews.size <= 1) return
        activeGroupIndex = (activeGroupIndex + delta + groupTabViews.size) % groupTabViews.size
        renderActiveGroup()
    }

    private fun computePanelWidth(): Int {
        val screenWidth = context.resources.displayMetrics.widthPixels
        return minOf(context.dp(MAX_PANEL_WIDTH_DP), (screenWidth * PANEL_WIDTH_RATIO).toInt())
    }

    private fun isCompactPanel(): Boolean = computePanelWidth() < context.dp(COMPACT_PANEL_THRESHOLD_DP)

    /** 屏幕尺寸变化（横竖屏过渡、折叠屏展开）时重算面板宽度与标签留白 */
    private fun updateLayoutForScreenWidth() {
        val screenWidth = context.resources.displayMetrics.widthPixels
        if (screenWidth == lastScreenWidth) return
        lastScreenWidth = screenWidth
        val width = computePanelWidth()
        (panelWrapper.layoutParams as? FrameLayout.LayoutParams)?.let { lp ->
            if (lp.width != width) {
                lp.width = width
                panelWrapper.layoutParams = lp
            }
        }
        val tabPadding = tabHorizontalPadding(width - 2 * context.dp(PANEL_PADDING_DP))
        val vPad = context.dp(7)
        for (tab in groupTabViews) {
            tab.setPadding(tabPadding, vPad, tabPadding, vPad)
        }
    }

    private fun recycleListViews() {
        for (i in 0 until channelListContainer.childCount) {
            val child = channelListContainer.getChildAt(i)
            val holder = child.tag as? ChannelRow
            if (holder != null) {
                child.setOnClickListener(null)
                SnapshotLoader.clearTarget(holder.thumbView)
                channelRowPool.add(holder)
            } else if (child !== emptyQualityTip && child is TextView) {
                child.setOnClickListener(null)
                qualityViewPool.add(child)
            }
        }
        channelListContainer.removeAllViews()
        activeRows.clear()
    }

    private fun renderActiveGroup() {
        groupTabViews.forEachIndexed { index, tab ->
            val selected = index == activeGroupIndex
            tab.setTextColor(if (selected) Color.WHITE else TAB_COLOR)
            tab.background = if (selected) selectedTabBackground else null
        }

        recycleListViews()

        var focusTarget: View? = null
        if (activeGroupIndex == qualityIndex) {
            val visible = visibleDefinitions()
            if (visible.isEmpty()) {
                channelListContainer.addView(emptyQualityTip)
            } else {
                visible.forEach { def ->
                    val isCurrent = def.fn == currentFn
                    val item = obtainQualityItem(
                        if (isCurrent) "▶ ${def.name}" else def.name,
                        isCurrent,
                    ) {
                        close()
                        onQualitySelected(def)
                    }
                    if (isCurrent) focusTarget = item
                    channelListContainer.addView(item)
                }
            }
        } else {
            val groupName = groups.getOrNull(activeGroupIndex) ?: return
            val now = ProgramGuide.nowSec()
            val tzOffsetMs = TimeZone.getDefault().getOffset(now * 1000L)
            val compact = isCompactPanel()
            channelsByGroup[groupName].orEmpty().forEach { channel ->
                val isCurrent = channel.pid == playingPid
                val row = obtainChannelRow(compact)
                bindChannelRow(row, channel, isCurrent, now, tzOffsetMs)
                row.root.setOnClickListener {
                    close()
                    onChannelSelected(channel)
                }
                if (isCurrent) focusTarget = row.root
                activeRows[channel.pid] = row
                channelListContainer.addView(row.root)
            }
        }
        focusCurrent(focusTarget ?: channelListContainer.getChildAt(0))
    }

    private fun bindChannelRow(
        row: ChannelRow,
        channel: Channel,
        isCurrent: Boolean,
        nowSec: Long,
        tzOffsetMs: Int,
    ) {
        val current = ProgramGuide.current(channel.pid, nowSec)
        row.isCurrentChannel = isCurrent
        row.nameView.text = if (isCurrent) "▶ ${channel.name}" else channel.name
        applyRowTextColors(row, row.root.isFocused)

        if (current != null) {
            row.programView.text = current.title
            row.programView.visibility = View.VISIBLE
            row.timeView.text = ProgramOverlay.formatTimeRange(current.startAt, current.durationSec, tzOffsetMs)
            row.timeView.visibility = View.VISIBLE
            row.progressBar.setProgress(ProgramOverlay.computeProgress(current.startAt, current.durationSec, nowSec))
            row.progressBar.visibility = View.VISIBLE
            SnapshotLoader.bind(row.thumbView, current.snapshotUrl)
        } else {
            row.programView.visibility = View.GONE
            row.timeView.visibility = View.GONE
            row.progressBar.visibility = View.GONE
            SnapshotLoader.clearTarget(row.thumbView)
        }
    }

    private fun applyRowTextColors(row: ChannelRow, focused: Boolean) {
        row.nameView.setTextColor(
            when {
                focused -> Color.WHITE
                row.isCurrentChannel -> CURRENT_COLOR
                else -> Color.WHITE
            },
        )
        row.programView.setTextColor(if (focused) FOCUSED_PROGRAM_COLOR else PROGRAM_COLOR)
        row.timeView.setTextColor(if (focused) FOCUSED_TIME_COLOR else TIME_COLOR)
    }

    private fun obtainChannelRow(compact: Boolean): ChannelRow {
        val row = if (channelRowPool.isNotEmpty()) {
            channelRowPool.removeAt(channelRowPool.lastIndex)
        } else {
            createChannelRow()
        }
        val thumbW = context.dp(if (compact) THUMB_COMPACT_W_DP else THUMB_W_DP)
        val thumbH = context.dp(if (compact) THUMB_COMPACT_H_DP else THUMB_H_DP)
        (row.thumbContainer.layoutParams as? LinearLayout.LayoutParams)?.let { lp ->
            if (lp.width != thumbW || lp.height != thumbH) {
                lp.width = thumbW
                lp.height = thumbH
                row.thumbContainer.layoutParams = lp
            }
        }
        row.nameView.setTextSize(TypedValue.COMPLEX_UNIT_SP, if (compact) 16f else 18f)
        row.programView.setTextSize(TypedValue.COMPLEX_UNIT_SP, if (compact) 12.5f else 13.5f)
        row.timeView.setTextSize(TypedValue.COMPLEX_UNIT_SP, if (compact) 11f else 12f)
        return row
    }

    private fun createChannelRow(): ChannelRow {
        val rowRoot = object : LinearLayout(context) {
            override fun onTouchEvent(event: MotionEvent): Boolean {
                if (event.actionMasked == MotionEvent.ACTION_UP && !isFocused) requestFocus()
                return super.onTouchEvent(event)
            }
        }.apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isFocusable = true
            isFocusableInTouchMode = true
            setPadding(context.dp(10), context.dp(9), context.dp(12), context.dp(9))
            background = context.resources.getDrawable(R.drawable.channel_bg, context.theme)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = context.dp(8) }
        }

        val thumbView = ImageView(context).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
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
        val programView = TextView(context).apply {
            setTextColor(PROGRAM_COLOR)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        val timeView = TextView(context).apply {
            setTextColor(TIME_COLOR)
            maxLines = 1
            fontFeatureSettings = "tnum"
        }

        val textColumn = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            addView(nameView)
            addView(
                programView,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = context.dp(3) },
            )
            addView(
                timeView,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = context.dp(2) },
            )
        }

        rowRoot.addView(
            thumbContainer,
            LinearLayout.LayoutParams(context.dp(THUMB_W_DP), context.dp(THUMB_H_DP)),
        )
        rowRoot.addView(
            textColumn,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = context.dp(12)
            },
        )

        val holder = ChannelRow(rowRoot, thumbContainer, thumbView, progressBar, nameView, programView, timeView)
        rowRoot.tag = holder
        rowRoot.setOnFocusChangeListener { _, hasFocus -> applyRowTextColors(holder, hasFocus) }
        return holder
    }

    private fun focusCurrent(target: View?) {
        if (target == null) return
        val observer = target.viewTreeObserver
        observer.addOnPreDrawListener(object : ViewTreeObserver.OnPreDrawListener {
            override fun onPreDraw(): Boolean {
                val activeObserver = if (observer.isAlive) observer else target.viewTreeObserver
                if (activeObserver.isAlive) activeObserver.removeOnPreDrawListener(this)
                if (!isOpen || !target.isAttachedToWindow) return true
                target.requestFocus()
                val scrollY = (target.top - channelScroll.height / FOCUS_ANCHOR_DENOMINATOR).coerceAtLeast(0)
                channelScroll.scrollTo(0, scrollY)
                return true
            }
        })
    }

    private fun createGroupTab(title: String, index: Int): TextView {
        return TextView(context).apply {
            text = title
            setTextSize(TypedValue.COMPLEX_UNIT_SP, TAB_TEXT_SP)
            maxLines = 1
            gravity = Gravity.CENTER
            isFocusable = false
            layoutParams = LinearLayout.LayoutParams(
                0,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                1f,
            ).apply {
                if (index > 0) leftMargin = context.dp(TAB_MARGIN_DP)
            }
            setOnClickListener {
                scheduleAutoClose()
                if (activeGroupIndex != index) {
                    activeGroupIndex = index
                    renderActiveGroup()
                }
            }
        }
    }

    private fun tabHorizontalPadding(contentWidth: Int): Int {
        val paint = Paint().apply {
            textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, TAB_TEXT_SP, context.resources.displayMetrics)
        }
        val widestTitle = (groups + "画质").maxOf { paint.measureText(it) }
        val count = groups.size + 1
        val spare = contentWidth - (count - 1) * context.dp(TAB_MARGIN_DP) - count * widestTitle
        return (spare / (2f * count)).toInt().coerceIn(0, context.dp(TAB_MAX_PADDING_DP))
    }

    private fun obtainQualityItem(
        label: CharSequence,
        isCurrent: Boolean,
        onClick: () -> Unit,
    ): TextView {
        val view = if (qualityViewPool.isNotEmpty()) {
            qualityViewPool.removeAt(qualityViewPool.lastIndex)
        } else {
            createQualityItem()
        }
        view.text = label
        view.setTextColor(if (isCurrent) CURRENT_COLOR else Color.WHITE)
        view.setOnClickListener { onClick() }
        return view
    }

    private fun createQualityItem(): TextView {
        return object : TextView(context) {
            override fun onTouchEvent(event: MotionEvent): Boolean {
                if (event.actionMasked == MotionEvent.ACTION_UP && !isFocused) requestFocus()
                return super.onTouchEvent(event)
            }
        }.apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, QUALITY_TEXT_SP)
            gravity = Gravity.CENTER_VERTICAL
            isFocusable = true
            isFocusableInTouchMode = true
            setPadding(context.dp(18), context.dp(14), context.dp(18), context.dp(14))
            background = context.resources.getDrawable(R.drawable.channel_bg, context.theme)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = context.dp(8) }
        }
    }

    private fun createEmptyQualityTip(): TextView {
        return TextView(context).apply {
            text = "暂时没有可选的画质"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            setTextColor(0xCCFFFFFF.toInt())
            gravity = Gravity.CENTER
            setPadding(context.dp(12), context.dp(24), context.dp(12), context.dp(24))
        }
    }

    private fun scheduleAutoClose() {
        handler.removeCallbacks(autoCloseRunnable)
        handler.postDelayed(autoCloseRunnable, AUTO_CLOSE_MS)
    }

    private class ChannelRow(
        val root: LinearLayout,
        val thumbContainer: FrameLayout,
        val thumbView: ImageView,
        val progressBar: MiniProgressBar,
        val nameView: TextView,
        val programView: TextView,
        val timeView: TextView,
        var isCurrentChannel: Boolean = false,
    )

    /** 缩略图底部极细进度条（onDraw 零分配）。 */
    private class MiniProgressBar(context: Context) : View(context) {
        private var progress: Float = 0f
        private val trackPaint = Paint().apply { color = MINI_TRACK_COLOR }
        private val fillPaint = Paint().apply { color = MINI_FILL_COLOR }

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
        private const val AUTO_CLOSE_MS = 8000L
        private const val FADE_MS = 150L
        private const val MINUTES_PER_DAY = 24 * 60L

        private const val FOCUS_ANCHOR_DENOMINATOR = 3

        private const val MAX_PANEL_WIDTH_DP = 400
        private const val COMPACT_PANEL_THRESHOLD_DP = 330
        private const val PANEL_WIDTH_RATIO = 0.44f
        private const val PANEL_PADDING_DP = 16
        private const val DIVIDER_COLOR = 0x26FFFFFF
        private const val RIGHT_DIVIDER_COLOR = 0x1FFFFFFF
        private const val PANEL_COLOR = 0xF50B0E13.toInt()
        private const val FALLBACK_BACKDROP_COLOR = 0x88000000.toInt()

        private const val THUMB_W_DP = 108
        private const val THUMB_H_DP = 61
        private const val THUMB_COMPACT_W_DP = 86
        private const val THUMB_COMPACT_H_DP = 48
        private const val THUMB_RADIUS_DP = 8
        private const val THUMB_PLACEHOLDER_COLOR = 0xFF1A2029.toInt()
        private const val MINI_PROGRESS_HEIGHT_DP = 3
        private const val MINI_TRACK_COLOR = 0x66000000
        private const val MINI_FILL_COLOR = 0xFFE53935.toInt()

        private const val TAB_TEXT_SP = 19f
        private const val TAB_MARGIN_DP = 6
        private const val TAB_MAX_PADDING_DP = 10
        private const val TAB_COLOR = 0xAAFFFFFF.toInt()
        private const val CURRENT_COLOR = 0xFFFFD54F.toInt()
        private const val FOCUS_COLOR = 0xFFC62828.toInt()
        private const val PROGRAM_COLOR = 0xCCFFFFFF.toInt()
        private const val FOCUSED_PROGRAM_COLOR = 0xF2FFFFFF.toInt()
        private const val TIME_COLOR = 0x8CFFFFFF.toInt()
        private const val FOCUSED_TIME_COLOR = 0xCCFFFFFF.toInt()

        private const val HINT_TEXT_SP = 13f
        private const val HINT_COLOR = 0x8CFFFFFF.toInt()

        private const val QUALITY_TEXT_SP = 21f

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
