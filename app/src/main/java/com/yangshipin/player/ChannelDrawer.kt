package com.yangshipin.player

import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Color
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
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.yangshipin.player.data.Channel
import com.yangshipin.player.data.Channels
import com.yangshipin.player.data.ProgramGuide
import com.yangshipin.player.data.YspClient
import com.yangshipin.player.player.AudioCapability
import java.util.Calendar
import java.util.Locale

/**
 * 播放页左侧半透明选台侧边栏。
 *
 * 遥控器按确定键/菜单键呼出，左右键切分组（央视 / 卫视 / 国际 / 画质），
 * 上下键移动焦点，确定键立即换台，返回键或 8 秒无操作自动收起。
 */
class ChannelDrawer(
    private val context: Context,
    private val channels: List<Channel>,
    private val onChannelSelected: (Channel) -> Unit,
    private val onQualitySelected: (String) -> Unit,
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
    private val groupTabsRow: LinearLayout
    private val channelListContainer: LinearLayout
    private val channelScroll: ScrollView
    private val groupTabViews = ArrayList<TextView>()

    private var activeGroupIndex = 0
    private var playingPid: String? = null

    /** 当前频道的画质清单，服务端下发，随频道变化 */
    private var definitions: List<YspClient.Definition> = emptyList()
    private var currentFn: String = ""

    /** 画质页排在分组标签最后 */
    private val qualityIndex: Int get() = groups.size

    val view: View
        get() = root

    val isOpen: Boolean
        get() = root.visibility == View.VISIBLE

    init {
        root = FrameLayout(context).apply {
            setBackgroundColor(0x66000000)
            visibility = View.GONE
            isClickable = true
            // 点右侧空白区域关闭选台条
            setOnClickListener { close() }
        }

        val screenWidth = context.resources.displayMetrics.widthPixels
        val panelWidth = minOf(context.dp(340), (screenWidth * 0.78f).toInt())

        val panel = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xEB101418.toInt())
            isClickable = true
            setPadding(context.dp(20), context.dp(24), context.dp(20), context.dp(16))
        }

        groupTabsRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        groups.forEachIndexed { index, group ->
            val tab = createGroupTab(group, index)
            groupTabViews.add(tab)
            groupTabsRow.addView(tab)
        }
        val qualityTab = createGroupTab("画质", qualityIndex)
        groupTabViews.add(qualityTab)
        groupTabsRow.addView(qualityTab)
        panel.addView(
            groupTabsRow,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = context.dp(14) },
        )

        val divider = View(context).apply {
            setBackgroundColor(0x33FFFFFF)
        }
        panel.addView(
            divider,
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

        val hasTouchscreen = context.packageManager
            .hasSystemFeature(PackageManager.FEATURE_TOUCHSCREEN)
        val hint = TextView(context).apply {
            text = if (hasTouchscreen) {
                "点分组切换 · 上下滑换台 · 点空白关闭"
            } else {
                "左右切分组 · 确定换台 · 返回关闭"
            }
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTextColor(0x99FFFFFF.toInt())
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
     * 挑出要显示的档位：纯音轨没有画面，放不出声音的那档选了也没用，都不摆。
     */
    private fun visibleDefinitions(): List<YspClient.Definition> {
        return definitions.filter { def ->
            when {
                def.fn == "audio" -> false
                def.acode == AudioCapability.AC_AV3A && !AudioCapability.supportsAv3a() -> false
                else -> true
            }
        }
    }

    /**
     * 侧边栏打开时优先处理按键：左右切分组、返回/菜单关闭；
     * 上下键与确定键交回系统焦点处理（同时重置自动收起计时）。
     */
    fun handleKeyEvent(event: KeyEvent): Boolean {
        if (!isOpen) return false
        if (event.action == KeyEvent.ACTION_DOWN) {
            scheduleAutoClose()
            when (event.keyCode) {
                KeyEvent.KEYCODE_MENU -> {
                    close()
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
            tab.setTextColor(if (selected) Color.WHITE else 0xAAFFFFFF.toInt())
            tab.background = if (selected) {
                GradientDrawable().apply {
                    setColor(0xFFE53935.toInt())
                    cornerRadius = context.dp(8).toFloat()
                }
            } else {
                null
            }
        }

        channelListContainer.removeAllViews()
        itemViews.clear()
        if (activeGroupIndex == qualityIndex) {
            renderQualityList()
            return
        }

        val groupName = groups.getOrNull(activeGroupIndex) ?: return
        val groupChannels = channelsByGroup[groupName].orEmpty()

        var focusTarget: View? = null
        groupChannels.forEach { channel ->
            val isCurrent = channel.pid == playingPid
            val itemView = createChannelItem(channel, isCurrent)
            if (isCurrent) focusTarget = itemView
            itemViews[channel.pid] = itemView
            channelListContainer.addView(itemView)
        }

        val target = focusTarget ?: channelListContainer.getChildAt(0)
        target?.post {
            target.requestFocus()
            val scrollY = (target.top - channelScroll.height / 3).coerceAtLeast(0)
            channelScroll.scrollTo(0, scrollY)
        }
    }

    private fun renderQualityList() {
        val visible = visibleDefinitions()
        if (visible.isEmpty()) {
            val tip = TextView(context).apply {
                text = "暂时没有可选的画质"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
                setTextColor(0x99FFFFFF.toInt())
                gravity = Gravity.CENTER
                setPadding(context.dp(12), context.dp(24), context.dp(12), context.dp(24))
            }
            channelListContainer.addView(tip)
            return
        }

        var focusTarget: View? = null
        visible.forEach { def ->
            val isCurrent = def.fn == currentFn
            val itemView = createQualityItem(def, isCurrent)
            if (isCurrent) focusTarget = itemView
            channelListContainer.addView(itemView)
        }

        val target = focusTarget ?: channelListContainer.getChildAt(0)
        target?.post {
            target.requestFocus()
            val scrollY = (target.top - channelScroll.height / 3).coerceAtLeast(0)
            channelScroll.scrollTo(0, scrollY)
        }
    }

    private fun createGroupTab(title: String, index: Int): TextView {
        return TextView(context).apply {
            text = title
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            gravity = Gravity.CENTER
            isFocusable = false
            setPadding(context.dp(12), context.dp(8), context.dp(12), context.dp(8))
            layoutParams = LinearLayout.LayoutParams(
                0,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                1f,
            ).apply {
                if (index > 0) leftMargin = context.dp(6)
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

    private fun createChannelItem(channel: Channel, isCurrent: Boolean): TextView {
        return TextView(context).apply {
            text = buildChannelLabel(channel, isCurrent)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 24f)
            setTextColor(if (isCurrent) 0xFFFFD54F.toInt() else Color.WHITE)
            gravity = Gravity.CENTER_VERTICAL
            isFocusable = true
            isFocusableInTouchMode = false
            setPadding(context.dp(18), context.dp(14), context.dp(18), context.dp(14))
            background = context.resources.getDrawable(R.drawable.channel_bg, context.theme)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = context.dp(8) }
            setOnClickListener {
                close()
                onChannelSelected(channel)
            }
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
                ForegroundColorSpan(0xCCFFFFFF.toInt()),
                start, text.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
            )
            text.setSpan(RelativeSizeSpan(0.58f), start, text.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        if (isCurrent && next != null) {
            text.append('\n')
            val start = text.length
            text.append("下一档 ${formatClock(next.startAt)} ${next.title}")
            text.setSpan(
                ForegroundColorSpan(0x99FFFFFF.toInt()),
                start, text.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
            )
            text.setSpan(RelativeSizeSpan(0.55f), start, text.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        return text
    }

    private fun formatClock(epochSec: Long): String {
        val calendar = Calendar.getInstance()
        calendar.timeInMillis = epochSec * 1000
        return String.format(
            Locale.US,
            "%02d:%02d",
            calendar.get(Calendar.HOUR_OF_DAY),
            calendar.get(Calendar.MINUTE),
        )
    }

    /** 画质条目，显示名直接用服务端给的 fnname */
    private fun createQualityItem(def: YspClient.Definition, isCurrent: Boolean): TextView {
        return TextView(context).apply {
            text = if (isCurrent) "▶ ${def.name}" else def.name
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
            setTextColor(if (isCurrent) 0xFFFFD54F.toInt() else Color.WHITE)
            gravity = Gravity.CENTER_VERTICAL
            isFocusable = true
            isFocusableInTouchMode = false
            setPadding(context.dp(18), context.dp(14), context.dp(18), context.dp(14))
            background = context.resources.getDrawable(R.drawable.channel_bg, context.theme)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = context.dp(8) }
            setOnClickListener {
                close()
                onQualitySelected(def.fn)
            }
        }
    }

    private fun scheduleAutoClose() {
        handler.removeCallbacks(autoCloseRunnable)
        handler.postDelayed(autoCloseRunnable, AUTO_CLOSE_MS)
    }

    companion object {
        private const val AUTO_CLOSE_MS = 8000L
    }
}
