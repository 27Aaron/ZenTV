package com.zentv.app

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.AbsListView
import android.widget.BaseAdapter
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import com.zentv.app.data.CatchupGuide
import com.zentv.app.data.CatchupProgram
import com.zentv.app.data.ProgramGuide
import java.util.Calendar
import java.util.TimeZone

/**
 * 右侧「节目单」页：当前频道的 7 天可回看节目列表（数据由 [GuidePanel] 从 CatchupGuides 取）。
 *
 * 采用原生 [ListView] 虚拟化复用：只保留屏幕内约十余个视图与 ViewHolder，
 * 避免 7 天 200+ 档节目一次性铺开上千个视图导致老盒子首开掉帧与内存飙升。
 *
 * 与频道滚轮、设置页共用严格的四色体系（纯黑、品牌红、纯白、中性灰）：
 * - 正在回看时顶行出现「回到直播」入口，普通直播时不占行；
 * - 往下按天分组列出节目（今天 / 昨天 / M月d日 周X），初次打开直接定位到正在回看或正在播的那档；
 * - 手机端只高亮正在观看的那档（红字加粗 + 音浪）；电视端光标行加左侧红色竖杠，与正在观看行区分开；
 * - 服务端标了不允许回看的和未开播节目置暗不可选，遥控器上下键自动跳过。
 */
internal class CatchupPanel(
    private val context: Context,
    /** 选中一档节目（pid, program）：从它的片头开始回看 */
    private val onProgramSelected: (String, CatchupProgram) -> Unit,
    private val onLiveSelected: () -> Unit,
) {

    private val selectOnTap = !context.isTv()

    private sealed class Entry {
        class DayHeader(
            val label: String,
            val isFirst: Boolean,
        ) : Entry()

        class ProgramRow(
            val program: CatchupProgram?,
            /** 顶部的「回到直播」快捷行 */
            val isLiveRow: Boolean,
            /** 缓存所属日期 key（供左右键按天跳转直接复用，不再重复建 Calendar）；直播行为 null */
            val dayKey: Long?,
            /** 格式化好的开播时刻（如 19:00 或「现在」） */
            val clockText: String,
            /** 光标能不能停在这一行、点下去有没有反应 */
            var selectable: Boolean,
            /** 当前正在看的那档（回看中那档，或直播时的正在播档） */
            var active: Boolean,
            var status: String,
        ) : Entry()
    }

    private class HeaderHolder(val labelView: TextView)

    private class RowHolder(
        val root: LinearLayout,
        val focusBg: GradientDrawable?,
        val cursorBar: View,
        val timeView: TextView,
        val titleView: TextView,
        val playingBars: PlayingBarsView,
        val statusView: TextView,
        var boundRow: Entry.ProgramRow? = null,
        var appliedCompact: Boolean = false,
    )

    private val headerTitleView = TextView(context).apply {
        setTextColor(SECTION_TITLE_COLOR)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, SECTION_TEXT_SP)
        letterSpacing = 0.04f
        includeFontPadding = false
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
    }

    private val headerLiveAction = TextView(context).apply {
        text = "回到直播"
        setTextColor(BRAND_RED)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, SECTION_TEXT_SP)
        setTypeface(typeface, Typeface.BOLD)
        includeFontPadding = false
        maxLines = 1
        visibility = View.GONE
        isFocusable = false
        if (selectOnTap) {
            isClickable = true
            attachTouchPressScale(0.92f)
            setOnClickListener { onLiveSelected() }
        }
    }

    private val headerView = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(
            context.dp(ROW_H_PADDING_DP),
            context.dp(HEADER_TOP_PADDING_DP),
            context.dp(ROW_H_PADDING_DP),
            context.dp(6),
        )
        addView(
            headerTitleView,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
        )
        addView(
            headerLiveAction,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { marginStart = context.dp(10) },
        )
    }

    private val tipView = TextView(context).apply {
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
        setTextColor(GRAY_MUTED)
        maxLines = 1
        setPadding(context.dp(ROW_H_PADDING_DP), context.dp(14), context.dp(ROW_H_PADDING_DP), context.dp(8))
        visibility = View.GONE
    }

    private val entries = ArrayList<Entry>()
    private var focusedIndex = -1
    private var boundPid: String? = null
    private var boundGuide: CatchupGuide? = null
    private var hasLiveRow = false
    private var isVisible = false
    private var compact = false
    private var pendingScrollToFocused = false
    private var pendingScrollAlignDayHeader = false

    private val listAdapter = object : BaseAdapter() {
        override fun getCount(): Int = entries.size

        override fun getItem(position: Int): Entry = entries[position]

        override fun getItemId(position: Int): Long = position.toLong()

        override fun getViewTypeCount(): Int = 2

        override fun getItemViewType(position: Int): Int =
            if (entries[position] is Entry.DayHeader) TYPE_HEADER else TYPE_ROW

        override fun areAllItemsEnabled(): Boolean = false

        override fun isEnabled(position: Int): Boolean =
            (entries.getOrNull(position) as? Entry.ProgramRow)?.selectable == true

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            return when (val entry = entries[position]) {
                is Entry.DayHeader -> bindHeaderView(convertView, entry)
                is Entry.ProgramRow -> bindProgramRowView(convertView, entry, position)
            }
        }
    }

    private val listView = ListView(context).apply {
        divider = null
        dividerHeight = 0
        selector = ColorDrawable(Color.TRANSPARENT)
        isVerticalScrollBarEnabled = false
        isVerticalFadingEdgeEnabled = true
        setFadingEdgeLength(context.dp(18))
        overScrollMode = View.OVER_SCROLL_NEVER
        isFocusable = false
        itemsCanFocus = false
        clipToPadding = false
        setPadding(0, 0, 0, context.dp(CONTENT_BOTTOM_PADDING_DP))
        adapter = listAdapter
        // 首次展开面板时 listView 可能尚未完成首轮测量，待有了真实高度后立刻补齐定位
        addOnLayoutChangeListener { _, _, top, _, bottom, _, _, _, _ ->
            if (bottom - top > 0 && pendingScrollToFocused && isVisible) {
                val alignHeader = pendingScrollAlignDayHeader
                pendingScrollToFocused = false
                pendingScrollAlignDayHeader = false
                scrollToFocused(smooth = false, alignDayHeaderTop = alignHeader)
            }
        }
    }

    private val bodyHost = FrameLayout(context).apply {
        addView(
            listView,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )
        addView(
            tipView,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )
    }

    private val root = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        visibility = View.GONE
        addView(
            headerView,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )
        addView(
            bodyHost,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f,
            ),
        )
    }

    val view: View get() = root

    fun setVisible(visible: Boolean) {
        isVisible = visible
        root.visibility = if (visible) View.VISIBLE else View.GONE
        if (!visible) {
            pendingScrollToFocused = false
            pendingScrollAlignDayHeader = false
        }
        syncVisiblePlayingBars()
    }

    fun setCompact(isCompact: Boolean) {
        if (compact == isCompact) return
        compact = isCompact
        for (i in 0 until listView.childCount) {
            val holder = listView.getChildAt(i).tag as? RowHolder ?: continue
            applyHolderDensity(holder)
        }
    }

    fun destroy() {
        isVisible = false
        root.visibility = View.GONE
        for (i in 0 until listView.childCount) {
            val child = listView.getChildAt(i)
            child.animate().cancel()
            child.scaleX = 1f
            child.scaleY = 1f
            (child.tag as? RowHolder)?.playingBars?.setRunning(false)
        }
        entries.clear()
        boundPid = null
        boundGuide = null
        focusedIndex = -1
        listAdapter.notifyDataSetChanged()
    }

    /** 打开页面还没数据时 */
    fun showLoading(channelName: String) {
        bindHeader(channelName, inCatchup = false)
        showTip("正在获取节目单…")
    }

    /** 节目单取不到，或者这个频道根本不支持回看；[message] 可以换成更具体的一句话 */
    fun showUnavailable(channelName: String, unsupported: Boolean, message: String? = null) {
        bindHeader(channelName, inCatchup = false)
        showTip(message ?: if (unsupported) "该频道暂不支持回看" else "节目单暂时取不到，稍后再试")
    }

    private fun showTip(text: String) {
        boundPid = null
        boundGuide = null
        hasLiveRow = false
        focusedIndex = -1
        if (entries.isNotEmpty()) {
            entries.clear()
            listAdapter.notifyDataSetChanged()
        }
        listView.visibility = View.GONE
        tipView.text = text
        tipView.visibility = View.VISIBLE
    }

    /**
     * 摆出节目单。[watchingStartAtSec] 是播放页正在回看的起点（服务器时间，秒），
     * 落在哪一档上就给哪档标「回看中」；普通直播传 null。
     * [resetFocus] 为真时（新打开面板或切换回看档位）强制把光标落回当前观看/在播档；
     * [scrollToFocus] 区分「打开面板（滚回焦点档）」与手机端「面板内点选（保持滚动位置）」；
     * [resetFocus] 为假时（面板开着收到后台刷新）保留用户当前浏览的光标行。
     */
    fun setData(
        pid: String,
        channelName: String,
        guide: CatchupGuide,
        watchingStartAtSec: Long?,
        resetFocus: Boolean = false,
        scrollToFocus: Boolean = !selectOnTap && resetFocus,
    ) {
        val inCatchup = watchingStartAtSec != null
        bindHeader(channelName, inCatchup = inCatchup)
        val now = ProgramGuide.nowSec()
        val timeZone = TimeZone.getDefault()
        val watching = watchingStartAtSec?.let { start ->
            guide.programs.lastOrNull { it.covers(start) }
        }
        val onAir = guide.programs.lastOrNull { it.covers(now) }
        // 手机端「回到直播」常驻在头部右侧，随时一点即回；
        // 电视端在今天「正在播」紧邻下方放一个「回到直播」入口，按上下顺手就能切回直播
        val wantLiveRow = !selectOnTap && inCatchup
        val sameChannel = boundPid == pid

        // 同一频道同一份节目单、只切了回看档位（例如手机上连点不同节目或重新展开面板）：就地改状态和样式，
        // 不拆装整张列表
        if (sameChannel && boundGuide === guide && hasLiveRow == wantLiveRow && entries.isNotEmpty()) {
            updateExistingRows(guide, now, watching, onAir, resetFocus = resetFocus, scrollToFocus = scrollToFocus)
            return
        }

        val wasEmpty = entries.isEmpty()
        val prevFocusedStartAt = if (sameChannel && !resetFocus) {
            (entries.getOrNull(focusedIndex) as? Entry.ProgramRow)?.program?.startAt
        } else {
            null
        }
        boundPid = pid
        boundGuide = guide
        hasLiveRow = wantLiveRow

        val tzOffsetMs = timeZone.getOffset(now * 1000L)
        val cal = Calendar.getInstance(timeZone).apply { timeInMillis = now * 1000L }
        val todayKey = calendarDayKey(cal)
        cal.add(Calendar.DAY_OF_YEAR, -1)
        val yesterdayKey = calendarDayKey(cal)

        entries.clear()
        entries.ensureCapacity(guide.programs.size + 10)
        var liveRowInserted = false
        var lastDayKey = Long.MIN_VALUE
        for (program in guide.programs) {
            cal.timeInMillis = program.startAt * 1000L
            val key = calendarDayKey(cal)
            if (key != lastDayKey) {
                entries.add(
                    Entry.DayHeader(
                        label = formatDayLabel(cal, key, todayKey, yesterdayKey),
                        isFirst = entries.isEmpty(),
                    ),
                )
                lastDayKey = key
            }
            val future = program.startAt > now
            val playable = guide.channelPlayable && program.playable && !future
            val isWatching = watching != null && program.startAt == watching.startAt
            val isOnAir = onAir != null && program.startAt == onAir.startAt
            val active = if (watching != null) isWatching else isOnAir
            val status = when {
                isWatching -> WATCHING_TEXT
                isOnAir -> ON_AIR_TEXT
                !playable && !future -> UNPLAYABLE_TEXT
                else -> ""
            }
            entries.add(
                Entry.ProgramRow(
                    program = program,
                    isLiveRow = false,
                    dayKey = key,
                    clockText = ChannelDrawer.formatClock(program.startAt, tzOffsetMs),
                    selectable = playable,
                    active = active,
                    status = status,
                ),
            )
            if (wantLiveRow && !liveRowInserted && isOnAir) {
                entries.add(buildLiveRow())
                liveRowInserted = true
            }
        }
        if (wantLiveRow && !liveRowInserted) {
            val insertAt = entries.indexOfLast { it is Entry.ProgramRow && it.selectable } + 1
            entries.add(insertAt, buildLiveRow())
        }

        tipView.visibility = View.GONE
        listView.visibility = View.VISIBLE
        focusedIndex = resolveInitialFocus(watching, prevFocusedStartAt, onAir)
        listAdapter.notifyDataSetChanged()
        if (wasEmpty || scrollToFocus || !selectOnTap) {
            pendingScrollToFocused = true
            pendingScrollAlignDayHeader = false
            listView.post {
                if (pendingScrollToFocused) requestScrollToFocused(smooth = false)
            }
        }
    }

    private fun buildLiveRow(): Entry.ProgramRow = Entry.ProgramRow(
        program = null,
        isLiveRow = true,
        dayKey = null,
        clockText = "现在",
        selectable = true,
        active = false,
        status = "",
    )

    private fun updateExistingRows(
        guide: CatchupGuide,
        now: Long,
        watching: CatchupProgram?,
        onAir: CatchupProgram?,
        resetFocus: Boolean,
        scrollToFocus: Boolean,
    ) {
        for (entry in entries) {
            val row = entry as? Entry.ProgramRow ?: continue
            if (row.isLiveRow) {
                row.active = false
                continue
            }
            val program = row.program ?: continue
            val future = program.startAt > now
            val playable = guide.channelPlayable && program.playable && !future
            val isWatching = watching != null && program.startAt == watching.startAt
            val isOnAir = onAir != null && program.startAt == onAir.startAt
            row.selectable = playable
            row.active = if (watching != null) isWatching else isOnAir
            row.status = when {
                isWatching -> WATCHING_TEXT
                isOnAir -> ON_AIR_TEXT
                !playable && !future -> UNPLAYABLE_TEXT
                else -> ""
            }
        }
        val currentRowValid = (entries.getOrNull(focusedIndex) as? Entry.ProgramRow)?.selectable == true
        if (resetFocus || !currentRowValid) {
            focusedIndex = resolveInitialFocus(watching, prevFocusedStartAt = null, onAir = onAir)
        }
        refreshVisibleRows()
        if (scrollToFocus || (!selectOnTap && (resetFocus || !currentRowValid))) {
            requestScrollToFocused(smooth = false)
        }
    }

    private fun resolveInitialFocus(
        watching: CatchupProgram?,
        prevFocusedStartAt: Long?,
        onAir: CatchupProgram?,
    ): Int {
        if (prevFocusedStartAt != null) {
            val idx = entries.indexOfFirst {
                it is Entry.ProgramRow && it.program?.startAt == prevFocusedStartAt && it.selectable
            }
            if (idx >= 0) return idx
        }
        if (watching != null) {
            val idx = entries.indexOfFirst {
                it is Entry.ProgramRow && it.program?.startAt == watching.startAt && it.selectable
            }
            if (idx >= 0) return idx
        }
        if (onAir != null) {
            val idx = entries.indexOfFirst {
                it is Entry.ProgramRow && it.program?.startAt == onAir.startAt && it.selectable
            }
            if (idx >= 0) return idx
        }
        val lastPlayable = entries.indexOfLast { it is Entry.ProgramRow && it.selectable && !it.isLiveRow }
        if (lastPlayable >= 0) return lastPlayable
        return entries.indexOfFirst { it is Entry.ProgramRow && it.selectable }
    }

    /** 上下键：跳到上一个/下一个可选行；到头就停住，不循环 */
    fun step(delta: Int) {
        if (entries.isEmpty() || delta == 0) return
        var index = if (focusedIndex in entries.indices) {
            focusedIndex
        } else {
            if (delta > 0) -1 else entries.size
        }
        while (true) {
            index += delta
            if (index !in entries.indices) return
            val row = entries[index] as? Entry.ProgramRow
            if (row != null && row.selectable) break
        }
        setFocus(index, smooth = true, alignDayHeaderTop = false)
    }

    /**
     * 左右键：跳到上一天/下一天的第一档可选节目。列表按时间升序，[delta] 为负往更早的日期走。
     * 「回到直播」行按今天算；跳过整天没有可选节目的日期，到头就停在原地。
     * @return 是否成功跳到了另一天；已经在尽头或无可跳日期时返回 false
     */
    fun stepDay(delta: Int): Boolean {
        if (delta == 0) return false
        val current = entries.getOrNull(focusedIndex) as? Entry.ProgramRow ?: return false
        val currentKey = current.dayKey ?: dayKeyFor(ProgramGuide.nowSec(), TimeZone.getDefault())
        val dayKeys = ArrayList<Long?>(entries.size)
        val selectable = ArrayList<Boolean>(entries.size)
        for (entry in entries) {
            val row = entry as? Entry.ProgramRow
            dayKeys.add(row?.dayKey)
            selectable.add(row?.selectable == true)
        }
        val target = findDayStepTarget(
            dayKeys = dayKeys,
            selectable = selectable,
            currentKey = currentKey,
            delta = delta,
        )
        if (target < 0) return false
        setFocus(target, smooth = false, alignDayHeaderTop = true)
        return true
    }

    /** 确定键/点击：直播行回到直播，节目行从片头开始回看；不可选行没有反应 */
    fun selectFocused() {
        val row = entries.getOrNull(focusedIndex) as? Entry.ProgramRow ?: return
        if (!row.selectable) return
        activateRow(row)
    }

    private fun activateRow(row: Entry.ProgramRow) {
        if (!row.selectable) return
        if (row.isLiveRow) {
            onLiveSelected()
        } else {
            val pid = boundPid
            val program = row.program
            if (pid != null && program != null) onProgramSelected(pid, program)
        }
    }

    private fun setFocus(index: Int, smooth: Boolean, alignDayHeaderTop: Boolean) {
        if (index == focusedIndex) {
            if (alignDayHeaderTop) requestScrollToFocused(smooth = false, alignDayHeaderTop = true)
            return
        }
        val prev = focusedIndex
        focusedIndex = index
        // 只刷新旧焦点与新焦点两行（若在屏幕内），避免每次按键遍历或重绑整张列表
        refreshVisiblePosition(prev)
        refreshVisiblePosition(index)
        requestScrollToFocused(smooth = smooth, alignDayHeaderTop = alignDayHeaderTop)
    }

    private fun requestScrollToFocused(smooth: Boolean, alignDayHeaderTop: Boolean = false) {
        if (!isVisible || focusedIndex !in entries.indices) return
        if (listView.height > 0) {
            pendingScrollToFocused = false
            pendingScrollAlignDayHeader = false
            scrollToFocused(smooth = smooth, alignDayHeaderTop = alignDayHeaderTop)
        } else {
            pendingScrollToFocused = true
            pendingScrollAlignDayHeader = alignDayHeaderTop
        }
    }

    private fun bindHeader(channelName: String, inCatchup: Boolean) {
        val name = channelName.ifEmpty { "节目单" }
        headerTitleView.text = Typography.format("$name · 7 天回看")
        headerLiveAction.visibility = if (selectOnTap && inCatchup) View.VISIBLE else View.GONE
    }

    private fun bindHeaderView(convertView: View?, entry: Entry.DayHeader): View {
        val holder = (convertView?.tag as? HeaderHolder) ?: createHeaderView()
        holder.labelView.text = entry.label
        val topPad = context.dp(if (entry.isFirst) FIRST_DAY_TOP_PADDING_DP else DAY_TOP_PADDING_DP)
        if (holder.labelView.paddingTop != topPad) {
            holder.labelView.setPadding(
                context.dp(ROW_H_PADDING_DP),
                topPad,
                context.dp(ROW_H_PADDING_DP),
                context.dp(DAY_BOTTOM_PADDING_DP),
            )
        }
        return holder.labelView
    }

    private fun bindProgramRowView(convertView: View?, row: Entry.ProgramRow, position: Int): View {
        val holder = (convertView?.tag as? RowHolder) ?: createRowView()
        if (holder.appliedCompact != compact) {
            applyHolderDensity(holder)
        }
        holder.root.animate().cancel()
        holder.root.scaleX = 1f
        holder.root.scaleY = 1f
        holder.boundRow = row
        holder.timeView.text = row.clockText
        holder.titleView.text = if (row.isLiveRow) "回到直播" else Typography.format(row.program?.title.orEmpty())
        holder.statusView.text = row.status
        holder.statusView.visibility = if (row.status.isEmpty()) View.GONE else View.VISIBLE
        holder.root.isClickable = row.selectable
        applyRowStyle(holder, row, focused = !selectOnTap && position == focusedIndex && row.selectable)
        return holder.root
    }

    /**
     * 清晰区分「遥控器当前焦点」与「正在播放/回看」两层状态：
     * - 电视：焦点行带圆角高亮底 + 左侧红杠 + 粗体（播中为红粗、其余为纯白粗）；
     *   正在播/回看但非焦点行保持透明底 + 红字 + 音浪，不再和焦点行撞色；
     * - 手机：没有遥控光标，正在看的行红字加粗 + 音浪，其余白字 / 暗灰。
     */
    private fun applyRowStyle(holder: RowHolder, row: Entry.ProgramRow, focused: Boolean) {
        holder.cursorBar.visibility = when {
            selectOnTap -> View.GONE
            focused -> View.VISIBLE
            else -> View.INVISIBLE
        }
        holder.focusBg?.setColor(
            when {
                !focused -> Color.TRANSPARENT
                row.active || row.isLiveRow -> FOCUS_ACTIVE_BG
                else -> FOCUS_BG
            },
        )

        val bold = if (selectOnTap) row.active || row.isLiveRow else focused
        val titleColor = when {
            !row.selectable -> DISABLED_COLOR
            row.active || row.isLiveRow -> BRAND_RED
            focused -> TEXT_FOCUSED
            else -> TEXT_MAIN
        }
        val timeColor = when {
            !row.selectable -> DISABLED_COLOR
            row.active || row.isLiveRow -> BRAND_RED_SUB
            focused -> TIME_FOCUSED
            else -> GRAY_MUTED
        }
        val statusColor = when {
            !row.selectable -> DISABLED_COLOR
            row.active -> BRAND_RED
            else -> BRAND_RED_SUB
        }
        holder.titleView.setTextColor(titleColor)
        holder.titleView.setTypeface(null, if (bold) Typeface.BOLD else Typeface.NORMAL)
        holder.timeView.setTextColor(timeColor)
        holder.statusView.setTextColor(statusColor)

        if (row.active) {
            holder.playingBars.visibility = View.VISIBLE
            holder.playingBars.setRunning(isVisible)
        } else {
            holder.playingBars.setRunning(false)
            holder.playingBars.visibility = View.GONE
        }
    }

    private fun refreshVisiblePosition(position: Int) {
        if (position !in entries.indices) return
        val first = listView.firstVisiblePosition
        val childIndex = position - first
        if (childIndex !in 0 until listView.childCount) return
        val holder = listView.getChildAt(childIndex).tag as? RowHolder ?: return
        val row = entries[position] as? Entry.ProgramRow ?: return
        holder.statusView.text = row.status
        holder.statusView.visibility = if (row.status.isEmpty()) View.GONE else View.VISIBLE
        holder.root.isClickable = row.selectable
        applyRowStyle(holder, row, focused = !selectOnTap && position == focusedIndex && row.selectable)
    }

    private fun refreshVisibleRows() {
        val first = listView.firstVisiblePosition
        for (i in 0 until listView.childCount) {
            refreshVisiblePosition(first + i)
        }
    }

    private fun syncVisiblePlayingBars() {
        val first = listView.firstVisiblePosition
        for (i in 0 until listView.childCount) {
            val holder = listView.getChildAt(i).tag as? RowHolder ?: continue
            val row = entries.getOrNull(first + i) as? Entry.ProgramRow ?: continue
            holder.playingBars.setRunning(isVisible && row.active)
        }
    }

    /**
     * 定位光标行：
     * - 跨天跳转（[alignDayHeaderTop]）：把目标日期标题和第一档节目精准对齐在顶部；
     * - 上下相邻微调：目标在屏幕内且接近边缘时按精确像素 [ListView.smoothScrollBy] 轻滑，避免 AOSP
     *   `smoothScrollToPositionFromTop` 在混合行高列表里频繁停偏或卡顿；
     * - 首次打开或远距离跳转：直接居中落位。
     */
    private fun scrollToFocused(smooth: Boolean, alignDayHeaderTop: Boolean = false) {
        if (!isVisible || focusedIndex !in entries.indices) return
        val viewportH = listView.height
        if (viewportH <= 0) {
            pendingScrollToFocused = true
            pendingScrollAlignDayHeader = alignDayHeaderTop
            return
        }
        if (alignDayHeaderTop) {
            val anchor = if (focusedIndex > 0 && entries[focusedIndex - 1] is Entry.DayHeader) {
                focusedIndex - 1
            } else {
                focusedIndex
            }
            listView.setSelectionFromTop(anchor, context.dp(4))
            return
        }
        val first = listView.firstVisiblePosition
        val childIndex = focusedIndex - first
        if (childIndex in 0 until listView.childCount) {
            val child = listView.getChildAt(childIndex)
            val lookahead = child.height.coerceAtLeast(context.dp(36))
            if (child.top >= lookahead && child.bottom <= viewportH - lookahead) return
            if (smooth) {
                val dy = when {
                    child.top < lookahead -> child.top - lookahead
                    else -> child.bottom - (viewportH - lookahead)
                }
                listView.smoothScrollBy(dy, FOCUS_SCROLL_MS)
            } else {
                val offset = ((viewportH - child.height) / 2).coerceAtLeast(0)
                listView.setSelectionFromTop(focusedIndex, offset)
            }
            return
        }
        val estimatedRowH = estimateRowHeightPx()
        val offset = ((viewportH - estimatedRowH) / 2).coerceAtLeast(0)
        listView.setSelectionFromTop(focusedIndex, offset)
    }

    private fun estimateRowHeightPx(): Int {
        for (i in 0 until listView.childCount) {
            val child = listView.getChildAt(i)
            if (child.tag is RowHolder && child.height > 0) return child.height
        }
        return context.dp(40)
    }

    private fun createHeaderView(): HeaderHolder {
        val tv = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, SECTION_TEXT_SP)
            setTextColor(SECTION_TITLE_COLOR)
            letterSpacing = 0.04f
            includeFontPadding = false
            maxLines = 1
            layoutParams = AbsListView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
            setPadding(
                context.dp(ROW_H_PADDING_DP),
                context.dp(DAY_TOP_PADDING_DP),
                context.dp(ROW_H_PADDING_DP),
                context.dp(DAY_BOTTOM_PADDING_DP),
            )
        }
        val holder = HeaderHolder(tv)
        tv.tag = holder
        return holder
    }

    private fun createRowView(): RowHolder {
        val cursorBar = View(context).apply {
            background = GradientDrawable().apply {
                setColor(BRAND_RED)
                cornerRadius = context.dp(2).toFloat()
            }
            visibility = if (selectOnTap) View.GONE else View.INVISIBLE
        }
        val timeView = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, if (compact) COMPACT_TIME_TEXT_SP else TIME_TEXT_SP)
            setTextColor(GRAY_MUTED)
            includeFontPadding = false
            maxLines = 1
            fontFeatureSettings = "tnum"
        }
        val titleView = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, if (compact) COMPACT_TITLE_TEXT_SP else TITLE_TEXT_SP)
            setTextColor(TEXT_MAIN)
            includeFontPadding = false
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        val playingBars = PlayingBarsView(context, BRAND_RED).apply {
            visibility = View.GONE
        }
        val statusView = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, if (compact) COMPACT_STATUS_TEXT_SP else STATUS_TEXT_SP)
            setTextColor(BRAND_RED_SUB)
            includeFontPadding = false
            maxLines = 1
        }
        val vPad = context.dp(if (compact) COMPACT_ROW_VERTICAL_PADDING_DP else ROW_VERTICAL_PADDING_DP)
        val timeWidth = context.dp(if (compact) COMPACT_TIME_COL_WIDTH_DP else TIME_COL_WIDTH_DP)
        val focusBg = if (selectOnTap) {
            null
        } else {
            GradientDrawable().apply {
                cornerRadius = context.dp(FOCUS_BG_RADIUS_DP).toFloat()
                setColor(Color.TRANSPARENT)
            }
        }
        val rowRoot = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isClickable = true
            isFocusable = false
            layoutParams = AbsListView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
            setPadding(
                context.dp(ROW_H_PADDING_DP),
                vPad,
                context.dp(ROW_H_PADDING_DP),
                vPad,
            )
            background = focusBg ?: context.resources.getDrawable(R.drawable.channel_bg, context.theme)
            attachTouchPressScale(0.97f)
            addView(
                cursorBar,
                LinearLayout.LayoutParams(
                    context.dp(CURSOR_BAR_W_DP).coerceAtLeast(3),
                    context.dp(CURSOR_BAR_H_DP),
                ).apply { marginEnd = context.dp(6) },
            )
            addView(
                timeView,
                LinearLayout.LayoutParams(timeWidth, ViewGroup.LayoutParams.WRAP_CONTENT),
            )
            addView(
                titleView,
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginStart = context.dp(8)
                },
            )
            addView(
                playingBars,
                LinearLayout.LayoutParams(
                    context.dp(PLAYING_BARS_SIZE_DP),
                    context.dp(PLAYING_BARS_SIZE_DP),
                ).apply { marginStart = context.dp(6) },
            )
            addView(
                statusView,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { marginStart = context.dp(6) },
            )
        }
        val holder = RowHolder(
            root = rowRoot,
            focusBg = focusBg,
            cursorBar = cursorBar,
            timeView = timeView,
            titleView = titleView,
            playingBars = playingBars,
            statusView = statusView,
            appliedCompact = compact,
        )
        rowRoot.tag = holder
        // 监听只绑一次，读 holder.boundRow，滚动复用零 lambda 分配
        rowRoot.setOnClickListener {
            holder.boundRow?.let { activateRow(it) }
        }
        return holder
    }

    private fun applyHolderDensity(holder: RowHolder) {
        holder.appliedCompact = compact
        val vPad = context.dp(if (compact) COMPACT_ROW_VERTICAL_PADDING_DP else ROW_VERTICAL_PADDING_DP)
        holder.root.setPadding(context.dp(ROW_H_PADDING_DP), vPad, context.dp(ROW_H_PADDING_DP), vPad)
        holder.timeView.setTextSize(TypedValue.COMPLEX_UNIT_SP, if (compact) COMPACT_TIME_TEXT_SP else TIME_TEXT_SP)
        val width = context.dp(if (compact) COMPACT_TIME_COL_WIDTH_DP else TIME_COL_WIDTH_DP)
        (holder.timeView.layoutParams as? LinearLayout.LayoutParams)?.let { lp ->
            if (lp.width != width) {
                lp.width = width
                holder.timeView.layoutParams = lp
            }
        }
        holder.titleView.setTextSize(TypedValue.COMPLEX_UNIT_SP, if (compact) COMPACT_TITLE_TEXT_SP else TITLE_TEXT_SP)
        holder.statusView.setTextSize(TypedValue.COMPLEX_UNIT_SP, if (compact) COMPACT_STATUS_TEXT_SP else STATUS_TEXT_SP)
    }

    internal companion object {
        private const val TYPE_HEADER = 0
        private const val TYPE_ROW = 1
        private const val FOCUS_SCROLL_MS = 120
        private const val FOCUS_BG_RADIUS_DP = 8
        private const val FOCUS_BG = 0x26FFFFFF
        private const val FOCUS_ACTIVE_BG = 0x2EFF4D4F
        private const val WATCHING_TEXT = "回看中"
        private const val ON_AIR_TEXT = "正在播"
        private const val UNPLAYABLE_TEXT = "不可回看"
        private const val SECTION_TEXT_SP = 13f
        private const val TIME_TEXT_SP = 13f
        private const val COMPACT_TIME_TEXT_SP = 12f
        private const val TITLE_TEXT_SP = 15.5f
        private const val COMPACT_TITLE_TEXT_SP = 14.5f
        private const val STATUS_TEXT_SP = 11.5f
        private const val COMPACT_STATUS_TEXT_SP = 11f
        private const val HEADER_TOP_PADDING_DP = 4
        private const val ROW_H_PADDING_DP = 8
        private const val ROW_VERTICAL_PADDING_DP = 10
        private const val COMPACT_ROW_VERTICAL_PADDING_DP = 9
        private const val TIME_COL_WIDTH_DP = 44
        private const val COMPACT_TIME_COL_WIDTH_DP = 40
        private const val CURSOR_BAR_W_DP = 3
        private const val CURSOR_BAR_H_DP = 16
        private const val PLAYING_BARS_SIZE_DP = 12
        private const val FIRST_DAY_TOP_PADDING_DP = 6
        private const val DAY_TOP_PADDING_DP = 14
        private const val DAY_BOTTOM_PADDING_DP = 4
        private const val CONTENT_BOTTOM_PADDING_DP = 14
        private const val BRAND_RED = 0xFFFF4D4F.toInt()
        private const val BRAND_RED_SUB = 0xCCFF4D4F.toInt()
        private const val SECTION_TITLE_COLOR = 0xFF8C8C8C.toInt()
        private const val GRAY_MUTED = 0xFF9A9A9A.toInt()
        private const val TIME_FOCUSED = 0xFFD9D9D9.toInt()
        private const val DISABLED_COLOR = 0xFF5C5C5C.toInt()
        private const val TEXT_MAIN = 0xD9FFFFFF.toInt()
        private const val TEXT_FOCUSED = Color.WHITE
        private val WEEK_DAY_NAMES = arrayOf("日", "一", "二", "三", "四", "五", "六")

        private fun calendarDayKey(calendar: Calendar): Long =
            calendar.get(Calendar.YEAR) * 1000L + calendar.get(Calendar.DAY_OF_YEAR)

        /** 指定时区的「天」编号（Calendar 本身按时区换算，不能再叠加 tzOffsetMs） */
        internal fun dayKeyFor(epochSec: Long, timeZone: TimeZone): Long {
            val calendar = Calendar.getInstance(timeZone).apply {
                timeInMillis = epochSec * 1000L
            }
            return calendarDayKey(calendar)
        }

        /**
         * 在按时间升序的节目列表里定位上一天（[delta] < 0）或下一天（[delta] > 0）的第一档可选节目。
         * 跳过整天都不可选的日期；没有目标日期返回 -1。
         */
        internal fun findDayStepTarget(
            dayKeys: List<Long?>,
            selectable: List<Boolean>,
            currentKey: Long,
            delta: Int,
        ): Int {
            if (delta == 0 || dayKeys.size != selectable.size) return -1
            if (delta > 0) {
                for ((index, key) in dayKeys.withIndex()) {
                    if (selectable[index] && key != null && key > currentKey) return index
                }
                return -1
            }
            var targetKey = Long.MIN_VALUE
            for ((index, key) in dayKeys.withIndex()) {
                if (selectable[index] && key != null && key < currentKey) {
                    targetKey = key
                }
            }
            if (targetKey == Long.MIN_VALUE) return -1
            for ((index, key) in dayKeys.withIndex()) {
                if (selectable[index] && key == targetKey) return index
            }
            return -1
        }

        /** 复用已定位到目标时刻的 Calendar 生成日期分组标题，避免 7 天列表循环里反复建 Calendar */
        private fun formatDayLabel(
            target: Calendar,
            targetKey: Long,
            todayKey: Long,
            yesterdayKey: Long,
        ): String {
            val month = target.get(Calendar.MONTH) + 1
            val day = target.get(Calendar.DAY_OF_MONTH)
            if (targetKey == todayKey) return "今天 · ${month}月${day}日"
            if (targetKey == yesterdayKey) return "昨天 · ${month}月${day}日"
            val weekDay = WEEK_DAY_NAMES[target.get(Calendar.DAY_OF_WEEK) - 1]
            return "${month}月${day}日 周$weekDay"
        }

        /** 日期分组标题：今天 / 昨天直观标注，其余显示「M月d日 周X」 */
        internal fun formatDayLabel(dayStartSec: Long, nowSec: Long, timeZone: TimeZone): String {
            val target = Calendar.getInstance(timeZone).apply { timeInMillis = dayStartSec * 1000L }
            val targetKey = calendarDayKey(target)
            val todayCal = Calendar.getInstance(timeZone).apply { timeInMillis = nowSec * 1000L }
            val todayKey = calendarDayKey(todayCal)
            todayCal.add(Calendar.DAY_OF_YEAR, -1)
            val yesterdayKey = calendarDayKey(todayCal)
            return formatDayLabel(target, targetKey, todayKey, yesterdayKey)
        }
    }
}
