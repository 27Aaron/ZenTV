package com.yangshipin.player

import android.content.Context
import android.graphics.Color
import android.graphics.Paint
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.yangshipin.player.data.Channel
import com.yangshipin.player.data.Channels
import com.yangshipin.player.data.ProgramGuide
import com.yangshipin.player.data.YspClient
import com.yangshipin.player.player.AudioCapability.isPlayable
import java.util.TimeZone

/**
 * 播放页左侧半透明选台侧边栏。
 *
 * 遥控器按确定键/菜单键呼出，左右键切分组（分组按清单里的分组来，最后一页是画质），
 * 上下键移动焦点，确定键立即换台，返回键或 8 秒无操作自动收起。
 * 返回键不在这里处理，由 [PlayerActivity] 先关侧边栏。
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

    /** 当前分组里每个频道的条目，节目单更新时只改文字，不重建列表 */
    private val itemViews = HashMap<String, TextView>()

    /** 复用条目视图池，打开侧边栏或切分组时不反复 new 几十个 TextView 和 Drawable */
    private val viewPool = ArrayList<TextView>()
    private val emptyQualityTip: TextView by lazy { createEmptyQualityTip() }

    private val handler = Handler(Looper.getMainLooper())
    private val autoCloseRunnable = Runnable { close() }

    private val root: FrameLayout
    private val panel: LinearLayout
    private val channelListContainer: LinearLayout
    private val channelScroll: ScrollView
    private val groupTabViews = ArrayList<TextView>()

    private val selectedTabBackground = GradientDrawable().apply {
        setColor(FOCUS_COLOR)
        cornerRadius = context.dp(8).toFloat()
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
            setBackgroundColor(0x66000000)
            visibility = View.GONE
            isClickable = true
            setOnClickListener { close() }
        }

        val panelPadding = context.dp(PANEL_PADDING_DP)
        panel = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(PANEL_COLOR)
            isClickable = true
            setPadding(panelPadding, context.dp(24), panelPadding, context.dp(16))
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
            ).apply { bottomMargin = context.dp(14) },
        )

        panel.addView(
            View(context).apply { setBackgroundColor(DIVIDER_COLOR) },
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                context.dp(1).coerceAtLeast(1),
            ).apply { bottomMargin = context.dp(12) },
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
                "点分组切换 · 上下滑换台 · 点空白关闭"
            }
            setTextSize(TypedValue.COMPLEX_UNIT_SP, HINT_TEXT_SP)
            setTextColor(HINT_COLOR)
            gravity = Gravity.CENTER
            setPadding(0, context.dp(10), 0, 0)
        }
        panel.addView(
            hint,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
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

    /** 节目单到了，只改文字，焦点和滚动位置不动 */
    fun refreshPrograms() {
        if (!isOpen) return
        val now = ProgramGuide.nowSec()
        itemViews.forEach { (pid, view) ->
            val channel = channelsByPid[pid] ?: return@forEach
            view.text = buildChannelLabel(channel, pid == playingPid, now)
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
        return minOf(context.dp(340), (screenWidth * PANEL_WIDTH_RATIO).toInt())
    }

    /** 屏幕尺寸变化（横竖屏过渡、折叠屏展开）时重算面板宽度与标签留白 */
    private fun updateLayoutForScreenWidth() {
        val screenWidth = context.resources.displayMetrics.widthPixels
        if (screenWidth == lastScreenWidth) return
        lastScreenWidth = screenWidth
        val panelWidth = computePanelWidth()
        (panel.layoutParams as? FrameLayout.LayoutParams)?.let { lp ->
            if (lp.width != panelWidth) {
                lp.width = panelWidth
                panel.layoutParams = lp
            }
        }
        val tabPadding = tabHorizontalPadding(panelWidth - 2 * context.dp(PANEL_PADDING_DP))
        val vPad = context.dp(8)
        for (tab in groupTabViews) {
            tab.setPadding(tabPadding, vPad, tabPadding, vPad)
        }
    }

    private fun renderActiveGroup() {
        groupTabViews.forEachIndexed { index, tab ->
            val selected = index == activeGroupIndex
            tab.setTextColor(if (selected) Color.WHITE else TAB_COLOR)
            tab.background = if (selected) selectedTabBackground else null
        }

        // 把当前挂着的条目收回视图池复用
        for (i in 0 until channelListContainer.childCount) {
            val child = channelListContainer.getChildAt(i)
            if (child !== emptyQualityTip && child is TextView) {
                child.setOnClickListener(null)
                viewPool.add(child)
            }
        }
        channelListContainer.removeAllViews()
        itemViews.clear()

        var focusTarget: View? = null
        if (activeGroupIndex == qualityIndex) {
            val visible = visibleDefinitions()
            if (visible.isEmpty()) {
                channelListContainer.addView(emptyQualityTip)
            } else {
                visible.forEach { def ->
                    val isCurrent = def.fn == currentFn
                    val item = obtainListItem(
                        if (isCurrent) "▶ ${def.name}" else def.name,
                        isCurrent,
                        QUALITY_TEXT_SP,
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
            channelsByGroup[groupName].orEmpty().forEach { channel ->
                val isCurrent = channel.pid == playingPid
                val item = obtainListItem(buildChannelLabel(channel, isCurrent, now), isCurrent, CHANNEL_TEXT_SP) {
                    close()
                    onChannelSelected(channel)
                }
                if (isCurrent) focusTarget = item
                itemViews[channel.pid] = item
                channelListContainer.addView(item)
            }
        }
        focusCurrent(focusTarget ?: channelListContainer.getChildAt(0))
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

    private fun obtainListItem(
        label: CharSequence,
        isCurrent: Boolean,
        textSp: Float,
        onClick: () -> Unit,
    ): TextView {
        val view = if (viewPool.isNotEmpty()) {
            viewPool.removeAt(viewPool.lastIndex)
        } else {
            createListItem()
        }
        view.text = label
        view.setTextSize(TypedValue.COMPLEX_UNIT_SP, textSp)
        view.setTextColor(if (isCurrent) CURRENT_COLOR else Color.WHITE)
        view.setOnClickListener { onClick() }
        return view
    }

    private fun createListItem(): TextView {
        return object : TextView(context) {
            override fun onTouchEvent(event: MotionEvent): Boolean {
                if (event.actionMasked == MotionEvent.ACTION_UP && !isFocused) requestFocus()
                return super.onTouchEvent(event)
            }
        }.apply {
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

    private fun buildChannelLabel(channel: Channel, isCurrent: Boolean, now: Long): CharSequence {
        val current = ProgramGuide.current(channel.pid, now)
        val next = if (isCurrent) ProgramGuide.next(channel.pid, now) else null
        val headline = if (isCurrent) "▶ ${channel.name}" else channel.name
        if (current == null && next == null) return headline
        val text = SpannableStringBuilder(headline)
        if (current != null) appendSubLine(text, "正在播：${current.title}", 0.58f)
        if (next != null) {
            val clock = formatClock(next.startAt, TimeZone.getDefault().getOffset(next.startAt * 1000L))
            appendSubLine(text, "下一档 $clock ${next.title}", 0.55f)
        }
        return text
    }

    private fun appendSubLine(sb: SpannableStringBuilder, line: String, relativeSize: Float) {
        sb.append('\n')
        val start = sb.length
        sb.append(line)
        sb.setSpan(ForegroundColorSpan(PROGRAM_COLOR), start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        sb.setSpan(RelativeSizeSpan(relativeSize), start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
    }

    private fun scheduleAutoClose() {
        handler.removeCallbacks(autoCloseRunnable)
        handler.postDelayed(autoCloseRunnable, AUTO_CLOSE_MS)
    }

    companion object {
        private const val AUTO_CLOSE_MS = 8000L
        private const val FADE_MS = 150L
        private const val MINUTES_PER_DAY = 24 * 60L

        private const val FOCUS_ANCHOR_DENOMINATOR = 3

        private const val PANEL_PADDING_DP = 20
        private const val PANEL_WIDTH_RATIO = 0.85f
        private const val DIVIDER_COLOR = 0x33FFFFFF
        private const val PANEL_COLOR = 0xEB101418.toInt()

        private const val TAB_TEXT_SP = 20f
        private const val TAB_MARGIN_DP = 6
        private const val TAB_MAX_PADDING_DP = 12
        private const val TAB_COLOR = 0xAAFFFFFF.toInt()
        private const val CURRENT_COLOR = 0xFFFFD54F.toInt()
        private const val FOCUS_COLOR = 0xFFC62828.toInt()
        private const val PROGRAM_COLOR = 0xE6FFFFFF.toInt()

        private const val HINT_TEXT_SP = 14f
        private const val HINT_COLOR = 0x99FFFFFF.toInt()

        private const val CHANNEL_TEXT_SP = 24f
        private const val QUALITY_TEXT_SP = 22f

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
