package com.zentv.app

import android.content.Context
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.zentv.app.data.CatchupGuide
import com.zentv.app.data.CatchupProgram
import com.zentv.app.data.ProgramGuide
import java.util.Calendar
import java.util.TimeZone

/**
 * 侧边栏「节目单」页：当前频道的可回看节目列表（数据由 [ChannelDrawer] 从 CatchupGuides 取）。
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

    private class Row(
        val view: LinearLayout,
        var program: CatchupProgram?,
        /** 顶部的「回到直播」快捷行 */
        var isLiveRow: Boolean,
        /** 光标能不能停在这一行、点下去有没有反应 */
        var selectable: Boolean,
        /** 当前正在看的那档（回看中那档，或直播时的正在播档） */
        var active: Boolean,
        val cursorBar: View,
        val timeView: TextView,
        val titleView: TextView,
        val playingBars: PlayingBarsView,
        val statusView: TextView,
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

    private val content = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(0, 0, 0, context.dp(CONTENT_BOTTOM_PADDING_DP))
    }

    private val scrollView = ScrollView(context).apply {
        isFillViewport = true
        isVerticalScrollBarEnabled = false
        isVerticalFadingEdgeEnabled = true
        setFadingEdgeLength(context.dp(18))
        overScrollMode = View.OVER_SCROLL_NEVER
        isFocusable = false
        addView(
            content,
            ViewGroup.LayoutParams(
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
            scrollView,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f,
            ),
        )
    }

    private val rows = ArrayList<Row>()
    private val rowPool = ArrayList<LinearLayout>()
    private val activePlayingBars = ArrayList<PlayingBarsView>()
    private var focusedIndex = -1
    private var boundPid: String? = null
    private var boundGuide: CatchupGuide? = null
    private var hasLiveRow = false
    private var isVisible = false
    private var compact = false

    val view: View get() = root

    fun setVisible(visible: Boolean) {
        isVisible = visible
        root.visibility = if (visible) View.VISIBLE else View.GONE
        for (bars in activePlayingBars) {
            bars.setRunning(visible)
        }
    }

    fun setCompact(isCompact: Boolean) {
        if (compact == isCompact) return
        compact = isCompact
        applyRowDensity(rows)
        for (pooled in rowPool) {
            applyPooledDensity(pooled)
        }
    }

    /** 打开页面还没数据时 */
    fun showLoading(channelName: String) {
        bindHeader(channelName, inCatchup = false)
        boundPid = null
        boundGuide = null
        hasLiveRow = false
        focusedIndex = -1
        recycleRows()
        content.addView(tipView("正在获取节目单…"))
    }

    /** 节目单取不到，或者这个频道根本不支持回看；[message] 可以换成更具体的一句话 */
    fun showUnavailable(channelName: String, unsupported: Boolean, message: String? = null) {
        bindHeader(channelName, inCatchup = false)
        boundPid = null
        boundGuide = null
        hasLiveRow = false
        focusedIndex = -1
        recycleRows()
        content.addView(
            tipView(message ?: if (unsupported) "该频道暂不支持回看" else "节目单暂时取不到，稍后再试"),
        )
    }

    /**
     * 摆出节目单。[watchingStartAtSec] 是播放页正在回看的起点（服务器时间，秒），
     * 落在哪一档上就给哪档标「回看中」；普通直播传 null。
     */
    fun setData(
        pid: String,
        channelName: String,
        guide: CatchupGuide,
        watchingStartAtSec: Long?,
    ) {
        val inCatchup = watchingStartAtSec != null
        bindHeader(channelName, inCatchup = inCatchup)
        val now = ProgramGuide.nowSec()
        val timeZone = TimeZone.getDefault()
        val watching = watchingStartAtSec?.let { start ->
            guide.programs.lastOrNull { it.covers(start) }
        }
        val onAir = guide.programs.lastOrNull { it.covers(now) }
        // 手机端「回到直播」常驻在头部右侧，随时一点即回，不必在滚动列表里翻 100 行；
        // 电视端用遥控器操作，在列表顶行也留一个可选的「回到直播」入口
        val wantLiveRow = !selectOnTap && inCatchup
        val sameChannel = boundPid == pid

        // 同一频道同一份节目单、只切了回看档位（例如手机上连点不同节目）：就地改状态和样式，
        // 不拆装整张列表，滚动位置纹丝不动
        if (sameChannel && boundGuide === guide && hasLiveRow == wantLiveRow && rows.isNotEmpty()) {
            updateExistingRows(guide, now, watching, onAir)
            return
        }

        val prevFocusedStartAt = if (sameChannel) rows.getOrNull(focusedIndex)?.program?.startAt else null
        boundPid = pid
        boundGuide = guide
        hasLiveRow = wantLiveRow

        val items = ArrayList<Item>(guide.programs.size + 8)
        if (wantLiveRow) {
            items.add(Item(program = null, isLiveRow = true, selectable = true, active = false, status = ""))
        }
        var lastDayKey = Long.MIN_VALUE
        for (program in guide.programs) {
            val key = dayKeyFor(program.startAt, timeZone)
            if (key != lastDayKey) {
                items.add(Item(program = null, isLiveRow = false, selectable = false, active = false, status = ""))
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
            items.add(
                Item(
                    program = program,
                    isLiveRow = false,
                    selectable = playable,
                    active = active,
                    status = status,
                ),
            )
        }

        rebuildRows(items, now, timeZone)
        focusedIndex = resolveInitialFocus(watching, prevFocusedStartAt, onAir)
        updateRowStyles()
        scrollView.post { scrollToFocused(smooth = false) }
    }

    private fun updateExistingRows(
        guide: CatchupGuide,
        now: Long,
        watching: CatchupProgram?,
        onAir: CatchupProgram?,
    ) {
        for (row in rows) {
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
            val status = when {
                isWatching -> WATCHING_TEXT
                isOnAir -> ON_AIR_TEXT
                !playable && !future -> UNPLAYABLE_TEXT
                else -> ""
            }
            row.statusView.text = status
            row.statusView.visibility = if (status.isEmpty()) View.GONE else View.VISIBLE
        }
        if (watching != null) {
            val idx = rows.indexOfFirst { it.program?.startAt == watching.startAt }
            if (idx >= 0) focusedIndex = idx
        }
        updateRowStyles()
        scrollToFocused(smooth = true)
    }

    private fun resolveInitialFocus(
        watching: CatchupProgram?,
        prevFocusedStartAt: Long?,
        onAir: CatchupProgram?,
    ): Int {
        if (watching != null) {
            val idx = rows.indexOfFirst { it.program?.startAt == watching.startAt && it.selectable }
            if (idx >= 0) return idx
        }
        if (prevFocusedStartAt != null) {
            val idx = rows.indexOfFirst { it.program?.startAt == prevFocusedStartAt && it.selectable }
            if (idx >= 0) return idx
        }
        if (onAir != null) {
            val idx = rows.indexOfFirst { it.program?.startAt == onAir.startAt && it.selectable }
            if (idx >= 0) return idx
        }
        val lastPlayable = rows.indexOfLast { it.selectable && !it.isLiveRow }
        if (lastPlayable >= 0) return lastPlayable
        return rows.indexOfFirst { it.selectable }
    }

    private class Item(
        val program: CatchupProgram?,
        val isLiveRow: Boolean,
        val selectable: Boolean,
        val active: Boolean,
        val status: String,
    )

    /** 上下键：跳到上一个/下一个可选行；到头就停住，不循环 */
    fun step(delta: Int) {
        if (rows.isEmpty()) return
        var index = focusedIndex
        while (true) {
            index += delta
            if (index !in rows.indices) return
            if (rows[index].selectable) break
        }
        setFocus(index)
    }

    /**
     * 左右键：跳到上一天/下一天的第一档可选节目。列表按时间升序，[delta] 为负往更早的日期走。
     * 「回到直播」行按今天算；跳过整天没有可选节目的日期，到头就停在原地。
     */
    fun stepDay(delta: Int) {
        if (delta == 0) return
        val current = rows.getOrNull(focusedIndex) ?: return
        val timeZone = TimeZone.getDefault()
        val baseStart = current.program?.startAt ?: ProgramGuide.nowSec()
        val currentKey = dayKeyFor(baseStart, timeZone)
        val target = findDayStepTarget(
            dayKeys = rows.map { row -> row.program?.let { dayKeyFor(it.startAt, timeZone) } },
            selectable = rows.map { it.selectable },
            currentKey = currentKey,
            delta = delta,
        )
        if (target >= 0) setFocus(target)
    }

    /** 确定键/点击：直播行回到直播，节目行从片头开始回看；不可选行没有反应 */
    fun selectFocused() {
        val row = rows.getOrNull(focusedIndex) ?: return
        if (!row.selectable) return
        if (row.isLiveRow) {
            onLiveSelected()
        } else {
            val pid = boundPid
            val program = row.program
            if (pid != null && program != null) onProgramSelected(pid, program)
        }
    }

    private fun setFocus(index: Int) {
        if (index == focusedIndex) return
        focusedIndex = index
        updateRowStyles()
        scrollToFocused(smooth = true)
    }

    private fun bindHeader(channelName: String, inCatchup: Boolean) {
        val name = channelName.ifEmpty { "节目单" }
        headerTitleView.text = Typography.format("$name · 7 天回看")
        headerLiveAction.visibility = if (selectOnTap && inCatchup) View.VISIBLE else View.GONE
    }

    private fun rebuildRows(items: List<Item>, nowSec: Long, timeZone: TimeZone) {
        val tzOffsetMs = timeZone.getOffset(nowSec * 1000L)
        recycleRows()
        var lastDayKey = Long.MIN_VALUE
        for ((itemIndex, item) in items.withIndex()) {
            if (item.program == null && !item.isLiveRow) {
                val dayStart = dayStartOf(items, itemIndex) ?: continue
                val key = dayKeyFor(dayStart, timeZone)
                if (key == lastDayKey) continue
                lastDayKey = key
                val isFirstSection = content.childCount == 0
                content.addView(dayLabel(dayStart, nowSec, timeZone, isFirst = isFirstSection))
                continue
            }
            val row = obtainRow()
            bindRow(row, item, tzOffsetMs)
            rows.add(row)
            content.addView(row.view)
        }
        applyRowDensity(rows)
    }

    /** 分组标题行的日期取它下面第一条节目；取不到就跳过这个标题 */
    private fun dayStartOf(items: List<Item>, index: Int): Long? =
        items.drop(index + 1).firstOrNull { it.program != null }?.program?.startAt

    private fun bindRow(row: Row, item: Item, tzOffsetMs: Int) {
        row.program = item.program
        row.isLiveRow = item.isLiveRow
        row.selectable = item.selectable
        row.active = item.active
        if (item.isLiveRow) {
            row.timeView.text = "现在"
            row.titleView.text = "回到直播"
            row.statusView.text = ""
            row.statusView.visibility = View.GONE
        } else {
            val program = item.program ?: return
            row.timeView.text = ChannelDrawer.formatClock(program.startAt, tzOffsetMs)
            row.titleView.text = Typography.format(program.title)
            row.statusView.text = item.status
            row.statusView.visibility = if (item.status.isEmpty()) View.GONE else View.VISIBLE
        }
        row.view.isClickable = item.selectable
        row.view.setOnClickListener {
            if (!row.selectable) return@setOnClickListener
            if (row.isLiveRow) {
                onLiveSelected()
            } else {
                val pid = boundPid
                val program = row.program
                if (pid != null && program != null) onProgramSelected(pid, program)
            }
        }
    }

    /**
     * 与频道滚轮、设置页统一的四色层次：
     * - 电视：光标行红字加粗 + 左侧红杠；正在看的行红字 + 音浪；普通可选白字；不可回看/未播暗灰；
     * - 手机：没有遥控光标，正在看的行与顶部「回到直播」红字加粗 + 音浪，其余白字 / 暗灰。
     */
    private fun updateRowStyles() {
        stopPlayingBars()
        for ((index, row) in rows.withIndex()) {
            val focused = !selectOnTap && index == focusedIndex && row.selectable
            val highlighted = focused || row.active || (selectOnTap && row.isLiveRow)
            val bold = focused || (selectOnTap && (row.active || row.isLiveRow))

            row.cursorBar.visibility = when {
                selectOnTap -> View.GONE
                focused -> View.VISIBLE
                else -> View.INVISIBLE
            }

            val titleColor = when {
                highlighted -> BRAND_RED
                row.selectable -> TEXT_MAIN
                else -> DISABLED_COLOR
            }
            val timeColor = when {
                highlighted -> BRAND_RED_SUB
                row.selectable -> GRAY_MUTED
                else -> DISABLED_COLOR
            }
            val statusColor = when {
                highlighted -> BRAND_RED
                row.selectable -> BRAND_RED_SUB
                else -> DISABLED_COLOR
            }
            row.titleView.setTextColor(titleColor)
            row.titleView.setTypeface(null, if (bold) Typeface.BOLD else Typeface.NORMAL)
            row.timeView.setTextColor(timeColor)
            row.statusView.setTextColor(statusColor)

            if (row.active) {
                row.playingBars.visibility = View.VISIBLE
                row.playingBars.setRunning(isVisible)
                activePlayingBars.add(row.playingBars)
            } else {
                row.playingBars.setRunning(false)
                row.playingBars.visibility = View.GONE
            }
        }
    }

    private fun stopPlayingBars() {
        for (bars in activePlayingBars) {
            bars.setRunning(false)
        }
        activePlayingBars.clear()
    }

    /** 光标行完整可见就不动；被挡住时滚到视口中间 */
    private fun scrollToFocused(smooth: Boolean) {
        if (!isVisible || focusedIndex !in rows.indices) return
        val row = rows[focusedIndex]
        val viewportH = scrollView.height
        val rowH = row.view.height
        if (viewportH <= 0 || rowH <= 0) return
        val top = row.view.top
        val bottom = top + rowH
        val scrollY = scrollView.scrollY
        if (top >= scrollY && bottom <= scrollY + viewportH) return
        val target = top - (viewportH - rowH) / 2
        val maxScroll = (content.height - viewportH).coerceAtLeast(0)
        val clamped = target.coerceIn(0, maxScroll)
        if (smooth) scrollView.smoothScrollTo(0, clamped) else scrollView.scrollTo(0, clamped)
    }

    private fun recycleRows() {
        stopPlayingBars()
        for (row in rows) {
            row.view.setOnClickListener(null)
            row.playingBars.setRunning(false)
            (row.view.parent as? ViewGroup)?.removeView(row.view)
            rowPool.add(row.view)
        }
        rows.clear()
        content.removeAllViews()
    }

    private fun obtainRow(): Row {
        val reused = rowPool.removeLastOrNull()
        val rowRoot = reused ?: createRowView()
        return Row(
            view = rowRoot,
            program = null,
            isLiveRow = false,
            selectable = false,
            active = false,
            cursorBar = rowRoot.findViewWithTag(TAG_CURSOR),
            timeView = rowRoot.findViewWithTag(TAG_TIME),
            titleView = rowRoot.findViewWithTag(TAG_TITLE),
            playingBars = rowRoot.findViewWithTag(TAG_BARS),
            statusView = rowRoot.findViewWithTag(TAG_STATUS),
        )
    }

    private fun createRowView(): LinearLayout {
        val cursorBar = View(context).apply {
            tag = TAG_CURSOR
            background = GradientDrawable().apply {
                setColor(BRAND_RED)
                cornerRadius = context.dp(2).toFloat()
            }
            visibility = if (selectOnTap) View.GONE else View.INVISIBLE
        }
        val timeView = TextView(context).apply {
            tag = TAG_TIME
            setTextSize(TypedValue.COMPLEX_UNIT_SP, if (compact) COMPACT_TIME_TEXT_SP else TIME_TEXT_SP)
            setTextColor(GRAY_MUTED)
            includeFontPadding = false
            maxLines = 1
            fontFeatureSettings = "tnum"
        }
        val titleView = TextView(context).apply {
            tag = TAG_TITLE
            setTextSize(TypedValue.COMPLEX_UNIT_SP, if (compact) COMPACT_TITLE_TEXT_SP else TITLE_TEXT_SP)
            setTextColor(TEXT_MAIN)
            includeFontPadding = false
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        val playingBars = PlayingBarsView(context, BRAND_RED).apply {
            tag = TAG_BARS
            visibility = View.GONE
        }
        val statusView = TextView(context).apply {
            tag = TAG_STATUS
            setTextSize(TypedValue.COMPLEX_UNIT_SP, if (compact) COMPACT_STATUS_TEXT_SP else STATUS_TEXT_SP)
            setTextColor(BRAND_RED_SUB)
            includeFontPadding = false
            maxLines = 1
        }
        val vPad = context.dp(if (compact) COMPACT_ROW_VERTICAL_PADDING_DP else ROW_VERTICAL_PADDING_DP)
        val timeWidth = context.dp(if (compact) COMPACT_TIME_COL_WIDTH_DP else TIME_COL_WIDTH_DP)
        return LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isClickable = true
            isFocusable = false
            setPadding(
                context.dp(ROW_H_PADDING_DP),
                vPad,
                context.dp(ROW_H_PADDING_DP),
                vPad,
            )
            background = context.resources.getDrawable(R.drawable.channel_bg, context.theme)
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
    }

    private fun applyRowDensity(targetRows: List<Row>) {
        for (row in targetRows) {
            applyPooledDensity(row.view)
        }
    }

    private fun applyPooledDensity(rowRoot: LinearLayout) {
        val vPad = context.dp(if (compact) COMPACT_ROW_VERTICAL_PADDING_DP else ROW_VERTICAL_PADDING_DP)
        rowRoot.setPadding(context.dp(ROW_H_PADDING_DP), vPad, context.dp(ROW_H_PADDING_DP), vPad)
        val timeView = rowRoot.findViewWithTag<TextView>(TAG_TIME)
        val titleView = rowRoot.findViewWithTag<TextView>(TAG_TITLE)
        val statusView = rowRoot.findViewWithTag<TextView>(TAG_STATUS)
        timeView?.let { tv ->
            tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, if (compact) COMPACT_TIME_TEXT_SP else TIME_TEXT_SP)
            val width = context.dp(if (compact) COMPACT_TIME_COL_WIDTH_DP else TIME_COL_WIDTH_DP)
            (tv.layoutParams as? LinearLayout.LayoutParams)?.let { lp ->
                if (lp.width != width) {
                    lp.width = width
                    tv.layoutParams = lp
                }
            }
        }
        titleView?.setTextSize(TypedValue.COMPLEX_UNIT_SP, if (compact) COMPACT_TITLE_TEXT_SP else TITLE_TEXT_SP)
        statusView?.setTextSize(TypedValue.COMPLEX_UNIT_SP, if (compact) COMPACT_STATUS_TEXT_SP else STATUS_TEXT_SP)
    }

    private fun dayLabel(
        startAtSec: Long,
        nowSec: Long,
        timeZone: TimeZone,
        isFirst: Boolean,
    ): TextView = TextView(context).apply {
        text = formatDayLabel(startAtSec, nowSec, timeZone)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, SECTION_TEXT_SP)
        setTextColor(SECTION_TITLE_COLOR)
        letterSpacing = 0.04f
        includeFontPadding = false
        maxLines = 1
        setPadding(
            context.dp(ROW_H_PADDING_DP),
            context.dp(if (isFirst) FIRST_DAY_TOP_PADDING_DP else DAY_TOP_PADDING_DP),
            context.dp(ROW_H_PADDING_DP),
            context.dp(DAY_BOTTOM_PADDING_DP),
        )
    }

    private fun tipView(text: String): TextView = TextView(context).apply {
        this.text = text
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
        setTextColor(GRAY_MUTED)
        maxLines = 1
        setPadding(context.dp(ROW_H_PADDING_DP), context.dp(14), context.dp(ROW_H_PADDING_DP), context.dp(8))
    }

    internal companion object {
        private const val TAG_CURSOR = "cursor"
        private const val TAG_TIME = "time"
        private const val TAG_TITLE = "title"
        private const val TAG_BARS = "bars"
        private const val TAG_STATUS = "status"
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
        private const val CURSOR_BAR_W_DP = 2
        private const val CURSOR_BAR_H_DP = 15
        private const val PLAYING_BARS_SIZE_DP = 12
        private const val FIRST_DAY_TOP_PADDING_DP = 6
        private const val DAY_TOP_PADDING_DP = 14
        private const val DAY_BOTTOM_PADDING_DP = 4
        private const val CONTENT_BOTTOM_PADDING_DP = 14
        private const val BRAND_RED = 0xFFFF4D4F.toInt()
        private const val BRAND_RED_SUB = 0xCCFF4D4F.toInt()
        private const val SECTION_TITLE_COLOR = 0xFF8C8C8C.toInt()
        private const val GRAY_MUTED = 0xFF9A9A9A.toInt()
        private const val DISABLED_COLOR = 0xFF5C5C5C.toInt()
        private const val TEXT_MAIN = 0xFFFFFFFF.toInt()
        private val WEEK_DAY_NAMES = arrayOf("日", "一", "二", "三", "四", "五", "六")

        /** 指定时区的「天」编号（Calendar 本身按时区换算，不能再叠加 tzOffsetMs） */
        internal fun dayKeyFor(epochSec: Long, timeZone: TimeZone): Long {
            val calendar = Calendar.getInstance(timeZone).apply {
                timeInMillis = epochSec * 1000L
            }
            return calendar.get(Calendar.YEAR) * 1000L + calendar.get(Calendar.DAY_OF_YEAR)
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

        /** 日期分组标题：今天 / 昨天直观标注，其余显示「M月d日 周X」 */
        internal fun formatDayLabel(dayStartSec: Long, nowSec: Long, timeZone: TimeZone): String {
            val target = Calendar.getInstance(timeZone).apply { timeInMillis = dayStartSec * 1000L }
            val month = target.get(Calendar.MONTH) + 1
            val day = target.get(Calendar.DAY_OF_MONTH)
            val targetKey = target.get(Calendar.YEAR) * 1000L + target.get(Calendar.DAY_OF_YEAR)

            val todayCal = Calendar.getInstance(timeZone).apply { timeInMillis = nowSec * 1000L }
            val todayKey = todayCal.get(Calendar.YEAR) * 1000L + todayCal.get(Calendar.DAY_OF_YEAR)
            if (targetKey == todayKey) return "今天 · ${month}月${day}日"

            todayCal.add(Calendar.DAY_OF_YEAR, -1)
            val yesterdayKey = todayCal.get(Calendar.YEAR) * 1000L + todayCal.get(Calendar.DAY_OF_YEAR)
            if (targetKey == yesterdayKey) return "昨天 · ${month}月${day}日"

            val weekDay = WEEK_DAY_NAMES[target.get(Calendar.DAY_OF_WEEK) - 1]
            return "${month}月${day}日 周$weekDay"
        }
    }
}
