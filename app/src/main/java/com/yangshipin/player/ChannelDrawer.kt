package com.yangshipin.player

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.ViewTreeObserver
import android.view.animation.LinearInterpolator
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
import kotlin.math.PI
import kotlin.math.sin

/**
 * 播放页左侧选台侧边栏（严格四色体系：纯黑、品牌红、纯白、中性灰）。
 *
 * - 顶部标签：选中为红色加粗 + 红色短底杠，未选中为纯白；
 * - 列表条目：无边框无方框，当前聚焦选中的条目整体变为红色，其余为纯白/中性灰；
 * - 正在播放的频道旁挂动态跳动三柱音浪符号；
 * - 展开后不自动收起，选台、按返回/菜单键或点右侧空白时收起。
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
    private val qualityRowPool = ArrayList<QualityRow>()
    private val activePlayingIndicators = ArrayList<PlayingBarsView>()
    private val emptyQualityTip: TextView by lazy { createEmptyQualityTip() }

    private val root: FrameLayout
    private val panel: LinearLayout
    private val panelWrapper: LinearLayout
    private val channelListContainer: LinearLayout
    private val channelScroll: ScrollView
    private val groupTabs = ArrayList<GroupTab>()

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

        val panelPadding = context.dp(PANEL_PADDING_DP)
        panel = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.BLACK)
            isClickable = true
            setPadding(panelPadding, context.dp(18), panelPadding, context.dp(14))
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
            ).apply { bottomMargin = context.dp(10) },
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
            setTextColor(GRAY_MUTED)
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

        val rightDivider = View(context).apply { setBackgroundColor(DIVIDER_COLOR) }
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

    /** 正在播放的视频缩小到右侧展示时，右侧点击区域保持透明不压暗画面；未播放时铺一层半透黑底 */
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
        val wasOpen = isOpen
        isOpen = false
        stopPlayingAnimations()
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
        stopPlayingAnimations()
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
        if (groupTabs.size <= 1) return
        activeGroupIndex = (activeGroupIndex + delta + groupTabs.size) % groupTabs.size
        renderActiveGroup()
    }

    private fun computePanelWidth(): Int {
        val screenWidth = context.resources.displayMetrics.widthPixels
        return minOf(context.dp(MAX_PANEL_WIDTH_DP), (screenWidth * PANEL_WIDTH_RATIO).toInt())
    }

    private fun isCompactPanel(): Boolean = computePanelWidth() < context.dp(COMPACT_PANEL_THRESHOLD_DP)

    /** 屏幕尺寸变化（横竖屏过渡、折叠屏展开）时重算面板宽度 */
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
    }

    private fun stopPlayingAnimations() {
        for (bars in activePlayingIndicators) {
            bars.setRunning(false)
        }
        activePlayingIndicators.clear()
    }

    private fun recycleListViews() {
        stopPlayingAnimations()
        for (i in 0 until channelListContainer.childCount) {
            val child = channelListContainer.getChildAt(i)
            when (val holder = child.tag) {
                is ChannelRow -> {
                    child.setOnClickListener(null)
                    holder.playingBars.setRunning(false)
                    SnapshotLoader.clearTarget(holder.thumbView)
                    channelRowPool.add(holder)
                }
                is QualityRow -> {
                    child.setOnClickListener(null)
                    holder.playingBars.setRunning(false)
                    qualityRowPool.add(holder)
                }
            }
        }
        channelListContainer.removeAllViews()
        activeRows.clear()
    }

    private fun renderActiveGroup() {
        groupTabs.forEachIndexed { index, tab ->
            val selected = index == activeGroupIndex
            tab.label.setTextColor(if (selected) BRAND_RED else Color.WHITE)
            tab.label.setTypeface(null, if (selected) Typeface.BOLD else Typeface.NORMAL)
            tab.indicator.visibility = if (selected) View.VISIBLE else View.INVISIBLE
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
                    val row = obtainQualityRow(def.name, isCurrent) {
                        close()
                        onQualitySelected(def)
                    }
                    if (isCurrent) {
                        focusTarget = row.root
                        activePlayingIndicators.add(row.playingBars)
                    }
                    channelListContainer.addView(row.root)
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
                if (isCurrent) {
                    focusTarget = row.root
                    activePlayingIndicators.add(row.playingBars)
                }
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
        row.nameView.text = channel.name
        if (isCurrent) {
            row.playingBars.visibility = View.VISIBLE
            row.playingBars.setRunning(isOpen)
        } else {
            row.playingBars.setRunning(false)
            row.playingBars.visibility = View.GONE
        }
        applyChannelRowStyle(row, row.root.isFocused)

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

    /** 无边框聚焦样式：被选中的条目整体变红（文字 + 缩略图进度条），未选中保持干净白/灰 */
    private fun applyChannelRowStyle(row: ChannelRow, focused: Boolean) {
        if (focused) {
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

    private fun applyQualityRowStyle(row: QualityRow, focused: Boolean) {
        row.nameView.setTextColor(if (focused) BRAND_RED else Color.WHITE)
        row.nameView.setTypeface(null, if (focused) Typeface.BOLD else Typeface.NORMAL)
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
            setPadding(context.dp(8), context.dp(9), context.dp(8), context.dp(9))
            background = context.resources.getDrawable(R.drawable.channel_bg, context.theme)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = context.dp(4) }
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
                ).apply { marginStart = context.dp(8) },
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

        val holder = ChannelRow(
            rowRoot,
            thumbContainer,
            thumbView,
            progressBar,
            nameView,
            playingBars,
            programView,
            timeView,
        )
        rowRoot.tag = holder
        rowRoot.setOnFocusChangeListener { _, hasFocus -> applyChannelRowStyle(holder, hasFocus) }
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
                ).apply { topMargin = context.dp(6) },
            )
            setOnClickListener {
                if (activeGroupIndex != index) {
                    activeGroupIndex = index
                    renderActiveGroup()
                }
            }
        }
        return GroupTab(container, label, indicator)
    }

    private fun obtainQualityRow(
        label: CharSequence,
        isCurrent: Boolean,
        onClick: () -> Unit,
    ): QualityRow {
        val row = if (qualityRowPool.isNotEmpty()) {
            qualityRowPool.removeAt(qualityRowPool.lastIndex)
        } else {
            createQualityRow()
        }
        row.nameView.text = label
        if (isCurrent) {
            row.playingBars.visibility = View.VISIBLE
            row.playingBars.setRunning(isOpen)
        } else {
            row.playingBars.setRunning(false)
            row.playingBars.visibility = View.GONE
        }
        applyQualityRowStyle(row, row.root.isFocused)
        row.root.setOnClickListener { onClick() }
        return row
    }

    private fun createQualityRow(): QualityRow {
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
            setPadding(context.dp(14), context.dp(14), context.dp(14), context.dp(14))
            background = context.resources.getDrawable(R.drawable.channel_bg, context.theme)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = context.dp(4) }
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
        val holder = QualityRow(rowRoot, nameView, playingBars)
        rowRoot.tag = holder
        rowRoot.setOnFocusChangeListener { _, hasFocus -> applyQualityRowStyle(holder, hasFocus) }
        return holder
    }

    private fun createEmptyQualityTip(): TextView {
        return TextView(context).apply {
            text = "暂时没有可选的画质"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            setTextColor(GRAY_SUB)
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
     * 正在播放频道旁的三柱动态音浪符号（零三方依赖、onDraw 零分配）：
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
        private const val MINUTES_PER_DAY = 24 * 60L

        private const val FOCUS_ANCHOR_DENOMINATOR = 3

        private const val MAX_PANEL_WIDTH_DP = 400
        private const val COMPACT_PANEL_THRESHOLD_DP = 330
        private const val PANEL_WIDTH_RATIO = 0.44f
        private const val PANEL_PADDING_DP = 16

        // 严格四色体系：纯黑 (#000000)、品牌红 (#FF4D4F)、纯白 (#FFFFFF)、中性灰
        private const val BRAND_RED = 0xFFFF4D4F.toInt()
        private const val BRAND_RED_SUB = 0xCCFF4D4F.toInt()
        private const val BRAND_RED_MUTED = 0x88FF4D4F.toInt()
        private const val GRAY_SUB = 0xFFB0B0B0.toInt()
        private const val GRAY_MUTED = 0xFF737373.toInt()
        private const val DIVIDER_COLOR = 0xFF1F1F1F.toInt()
        private const val THUMB_PLACEHOLDER_COLOR = 0xFF181818.toInt()
        private const val FALLBACK_BACKDROP_COLOR = 0x99000000.toInt()

        private const val THUMB_W_DP = 108
        private const val THUMB_H_DP = 61
        private const val THUMB_COMPACT_W_DP = 86
        private const val THUMB_COMPACT_H_DP = 48
        private const val THUMB_RADIUS_DP = 8
        private const val MINI_PROGRESS_HEIGHT_DP = 3
        private const val MINI_TRACK_COLOR = 0x66000000

        private const val BARS_WIDTH_DP = 13
        private const val BARS_HEIGHT_DP = 13
        private const val BARS_CYCLE_MS = 900L
        private val BAR_PHASE_OFFSETS = doubleArrayOf(0.0, 2.1, 4.2)

        private const val TAB_TEXT_SP = 19f
        private const val TAB_INDICATOR_W_DP = 18
        private const val TAB_INDICATOR_H_DP = 3

        private const val HINT_TEXT_SP = 13f
        private const val QUALITY_TEXT_SP = 20f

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
