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
    private val channels: List<Channel>,
    private val onChannelSelected: (Channel) -> Unit,
    private val onQualitySelected: (YspClient.Definition) -> Unit,
) {

    private val groups: List<String> = Channels.groups(channels)
    private val channelsByGroup: Map<String, List<Channel>> = channels.groupBy { it.group }
    private val channelsByPid: Map<String, Channel> = channels.associateBy { it.pid }
    private val pids: List<String> = channels.map { it.pid }

    /** 当前分组里每个频道的条目，节目单更新时只改文字，不重建列表 */
    private val itemViews = HashMap<String, TextView>()

    private val handler = Handler(Looper.getMainLooper())
    private val autoCloseRunnable = Runnable { close() }

    private val root: FrameLayout
    private val channelListContainer: LinearLayout
    private val channelScroll: ScrollView
    private val groupTabViews = ArrayList<TextView>()

    /** 同一时刻只有一个分组标签是选中的，共用一个背景，不用每次渲染都新建 */
    private val selectedTabBackground = GradientDrawable().apply {
        setColor(FOCUS_COLOR)
        cornerRadius = context.dp(8).toFloat()
    }

    private var activeGroupIndex = 0
    private var playingPid: String? = null

    /** 当前频道的画质清单，服务端下发，随频道变化 */
    private var definitions: List<YspClient.Definition> = emptyList()

    /** 服务端实际给的那一档，画质页拿它标「正在看」 */
    private var currentFn: String = ""

    /** 画质页排在分组标签最后 */
    private val qualityIndex: Int get() = groups.size

    val view: View
        get() = root

    val isOpen: Boolean
        get() = root.visibility == View.VISIBLE

    init {
        root = object : FrameLayout(context) {
            override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
                // 手指在列表上滑动、翻看，都算还在操作，不能让自动收起把侧边栏收走
                scheduleAutoClose()
                return super.dispatchTouchEvent(ev)
            }
        }.apply {
            setBackgroundColor(0x66000000)
            visibility = View.GONE
            isClickable = true
            // 点右侧空白区域关闭选台条
            setOnClickListener { close() }
        }

        val panelPadding = context.dp(PANEL_PADDING_DP)
        val screenWidth = context.resources.displayMetrics.widthPixels
        // 窄屏（360dp 宽的手机和盒子很常见）上多占一点，分组标签才排得开
        val panelWidth = minOf(context.dp(340), (screenWidth * PANEL_WIDTH_RATIO).toInt())

        val panel = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(PANEL_COLOR)
            isClickable = true
            setPadding(panelPadding, context.dp(24), panelPadding, context.dp(16))
        }

        // 分组标签平分一行，两边留白按剩下的宽度算（见 tabHorizontalPadding）
        val tabPadding = tabHorizontalPadding(panelWidth - 2 * panelPadding)
        groupTabViews += groups.mapIndexed { index, group -> createGroupTab(group, index, tabPadding) }
        groupTabViews += createGroupTab("画质", qualityIndex, tabPadding)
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
            // 提示按遥控器还是触屏来说。电视盒子也常声明有触屏，不能只看有没有触屏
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
                panelWidth,
                ViewGroup.LayoutParams.MATCH_PARENT,
                Gravity.START,
            ),
        )
    }

    fun open(currentChannel: Channel?) {
        playingPid = currentChannel?.pid
        val groupIdx = currentChannel?.let { groups.indexOf(it.group) } ?: 0
        activeGroupIndex = if (groupIdx >= 0) groupIdx else 0

        root.visibility = View.VISIBLE
        renderActiveGroup()
        // 节目单最多 3 分钟一档，打开的时候顺手看看要不要重新取
        ProgramGuide.refresh(context, pids)
        scheduleAutoClose()
    }

    /** 节目单到了，只改文字，焦点和滚动位置不动 */
    fun refreshPrograms() {
        if (!isOpen) return
        itemViews.forEach { (pid, view) ->
            val channel = channelsByPid[pid] ?: return@forEach
            view.text = buildChannelLabel(channel, pid == playingPid)
        }
    }

    fun close() {
        handler.removeCallbacks(autoCloseRunnable)
        root.visibility = View.GONE
    }

    fun destroy() {
        handler.removeCallbacksAndMessages(null)
    }

    fun setDefinitions(list: List<YspClient.Definition>, current: String) {
        definitions = list
        currentFn = current
        if (isOpen && activeGroupIndex == qualityIndex) {
            renderActiveGroup()
        }
    }

    /**
     * 挑出要显示的档位：纯音轨没有画面，放不出声音的那档（AVS Audio Vivid 3A）选了也没用，都不摆。
     */
    private fun visibleDefinitions(): List<YspClient.Definition> =
        definitions.filter { isPlayable(it) }

    /**
     * 侧边栏打开时优先处理按键：左右切分组，菜单键关闭。
     * 上下键与确定键交回系统焦点处理（同时重置自动收起计时）。
     *
     * 返回键不走这里，由 [PlayerActivity.handleBackNavigation] 处理。
     */
    fun handleKeyEvent(event: KeyEvent): Boolean {
        if (!isOpen) return false
        if (event.action == KeyEvent.ACTION_DOWN) {
            scheduleAutoClose()
            when (event.keyCode) {
                KeyEvent.KEYCODE_MENU -> {
                    // 只认第一下：按住菜单键不放会连发，不能第一条就把侧边栏关掉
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

    private fun renderActiveGroup() {
        groupTabViews.forEachIndexed { index, tab ->
            val selected = index == activeGroupIndex
            tab.setTextColor(if (selected) Color.WHITE else TAB_COLOR)
            tab.background = if (selected) selectedTabBackground else null
        }

        channelListContainer.removeAllViews()
        itemViews.clear()
        var focusTarget: View? = null
        if (activeGroupIndex == qualityIndex) {
            val visible = visibleDefinitions()
            if (visible.isEmpty()) {
                channelListContainer.addView(createEmptyQualityTip())
            }
            visible.forEach { def ->
                val isCurrent = def.fn == currentFn
                val item = createListItem(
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
        } else {
            val groupName = groups.getOrNull(activeGroupIndex) ?: return
            channelsByGroup[groupName].orEmpty().forEach { channel ->
                val isCurrent = channel.pid == playingPid
                val item = createListItem(buildChannelLabel(channel, isCurrent), isCurrent, CHANNEL_TEXT_SP) {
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

    /**
     * 把焦点放到「正在看」的那一项上，并让它出现在列表上面三分之一处。
     * 等布局量完再做：侧边栏刚显示出来的时候高度还是 0，这时候算滚动位置会把它顶到最上面。
     */
    private fun focusCurrent(target: View?) {
        if (target == null) return
        val observer = target.viewTreeObserver
        observer.addOnPreDrawListener(object : ViewTreeObserver.OnPreDrawListener {
            override fun onPreDraw(): Boolean {
                // 期间已经被收起，或者换了分组（这一项从列表里拿掉了）：别再把焦点抢回去
                if (!isOpen || !target.isAttachedToWindow) {
                    observer.removeOnPreDrawListener(this)
                    return true
                }
                observer.removeOnPreDrawListener(this)
                target.requestFocus()
                val scrollY = (target.top - channelScroll.height / FOCUS_ANCHOR_DENOMINATOR).coerceAtLeast(0)
                channelScroll.scrollTo(0, scrollY)
                return true
            }
        })
    }

    /**
     * 分组标签：几个标签平分一行。
     * [horizontalPadding] 是标签两边的留白，由 [tabHorizontalPadding] 按剩下的宽度算：
     * 窄屏（360dp 宽）加上系统大字号的时候，按固定留白会把两个字折成两行，整个列表都被挤下去。
     */
    private fun createGroupTab(title: String, index: Int, horizontalPadding: Int): TextView {
        return TextView(context).apply {
            text = title
            setTextSize(TypedValue.COMPLEX_UNIT_SP, TAB_TEXT_SP)
            maxLines = 1
            gravity = Gravity.CENTER
            isFocusable = false
            setPadding(horizontalPadding, context.dp(8), horizontalPadding, context.dp(8))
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

    /** 平分之后每个标签扣掉文字还剩多宽，一半留作两边的留白：宽屏上最多 [TAB_MAX_PADDING_DP]，窄屏、大字号上可以不留 */
    private fun tabHorizontalPadding(contentWidth: Int): Int {
        val paint = Paint().apply {
            textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, TAB_TEXT_SP, context.resources.displayMetrics)
        }
        val widestTitle = (groups + "画质").maxOf { paint.measureText(it) }
        val count = groups.size + 1
        val spare = contentWidth - (count - 1) * context.dp(TAB_MARGIN_DP) - count * widestTitle
        return (spare / (2f * count)).toInt().coerceIn(0, context.dp(TAB_MAX_PADDING_DP))
    }

    /** 列表条目，频道和画质共用一个样子 */
    private fun createListItem(
        label: CharSequence,
        isCurrent: Boolean,
        textSp: Float,
        onClick: () -> Unit,
    ): TextView {
        // 触屏上点一下还没聚焦的条目，系统的做法是「这一下只拿焦点、不算点击」，得点第二次才换台。
        // 抢在它前面把焦点拿过来，它看到条目已经聚焦了，这一下就照常算点击
        return object : TextView(context) {
            override fun onTouchEvent(event: MotionEvent): Boolean {
                if (event.actionMasked == MotionEvent.ACTION_UP && !isFocused) requestFocus()
                return super.onTouchEvent(event)
            }
        }.apply {
            text = label
            setTextSize(TypedValue.COMPLEX_UNIT_SP, textSp)
            // 正在看的那个用金黄色；焦点另用红底表示，两者可以落在不同条目上
            setTextColor(if (isCurrent) CURRENT_COLOR else Color.WHITE)
            gravity = Gravity.CENTER_VERTICAL
            // 触屏模式下也要拿得到焦点：不少电视盒子声明了触屏，开机时系统是按触屏模式走的，
            // 这时候按上下键得先有一项是聚焦的，不然焦点会落到别处
            isFocusable = true
            isFocusableInTouchMode = true
            setPadding(context.dp(18), context.dp(14), context.dp(18), context.dp(14))
            background = context.resources.getDrawable(R.drawable.channel_bg, context.theme)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = context.dp(8) }
            setOnClickListener { onClick() }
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

    /**
     * 频道名下面加一行正在播出的节目，正在看的那个频道再多一行下一档。
     * 一个 TextView 里用 Spannable 拼，视图数量不变。
     */
    private fun buildChannelLabel(channel: Channel, isCurrent: Boolean): CharSequence {
        val now = ProgramGuide.nowSec()
        val current = ProgramGuide.current(channel.pid, now)
        val next = ProgramGuide.next(channel.pid, now)
        val text = SpannableStringBuilder(if (isCurrent) "▶ ${channel.name}" else channel.name)
        if (current != null) {
            text.append('\n')
            val start = text.length
            text.append("正在播：${current.title}")
            text.setSpan(
                ForegroundColorSpan(PROGRAM_COLOR),
                start, text.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
            )
            text.setSpan(RelativeSizeSpan(0.58f), start, text.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        if (isCurrent && next != null) {
            text.append('\n')
            val start = text.length
            text.append("下一档 ${formatClock(next.startAt)} ${next.title}")
            text.setSpan(
                ForegroundColorSpan(PROGRAM_COLOR),
                start, text.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
            )
            text.setSpan(RelativeSizeSpan(0.55f), start, text.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        return text
    }

    /** 本地时区的「时:分」。列表一次要给几十个频道各拼一条，不走 Calendar */
    private fun formatClock(epochSec: Long): String {
        val millis = epochSec * 1000
        val minutesOfDay = ((millis + TimeZone.getDefault().getOffset(millis)) / 60_000 % MINUTES_PER_DAY).toInt()
        val hour = minutesOfDay / 60
        val minute = minutesOfDay % 60
        val text = StringBuilder(5)
        if (hour < 10) text.append('0')
        text.append(hour).append(':')
        if (minute < 10) text.append('0')
        return text.append(minute).toString()
    }

    private fun scheduleAutoClose() {
        handler.removeCallbacks(autoCloseRunnable)
        handler.postDelayed(autoCloseRunnable, AUTO_CLOSE_MS)
    }

    companion object {
        private const val AUTO_CLOSE_MS = 8000L
        private const val MINUTES_PER_DAY = 24 * 60L

        /** 焦点落在「正在看」的那一项上时，把它放在列表的什么高度（自上往下第几分之一处） */
        private const val FOCUS_ANCHOR_DENOMINATOR = 3

        private const val PANEL_PADDING_DP = 20
        private const val PANEL_WIDTH_RATIO = 0.85f
        private const val DIVIDER_COLOR = 0x33FFFFFF
        private const val PANEL_COLOR = 0xEB101418.toInt()

        private const val TAB_TEXT_SP = 20f
        private const val TAB_MARGIN_DP = 6
        private const val TAB_MAX_PADDING_DP = 12
        private val TAB_COLOR = 0xAAFFFFFF.toInt()

        /** 正在看的那个条目的文字颜色 */
        private val CURRENT_COLOR = 0xFFFFD54F.toInt()

        /**
         * 焦点的红底。选这个红是让上面的白字（包括 14sp 的节目名）对比度够高：
         * 白字 5.6:1，金黄 4.0:1；换成更亮的 #E53935 就只剩 4.2:1 和 3.2:1。
         * 要改颜色的话连 res/drawable/channel_bg.xml 一起改。
         */
        private const val FOCUS_COLOR = 0xFFC62828.toInt()

        /** 节目名那一行的白，带一点透明。在红底上对比度 4.8:1，再淡就不够了 */
        private const val PROGRAM_COLOR = 0xE6FFFFFF.toInt()

        private const val HINT_TEXT_SP = 14f
        private const val HINT_COLOR = 0x99FFFFFF.toInt()

        private const val CHANNEL_TEXT_SP = 24f
        private const val QUALITY_TEXT_SP = 22f
    }
}
