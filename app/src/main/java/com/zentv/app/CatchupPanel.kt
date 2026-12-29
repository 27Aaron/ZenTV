package com.zentv.app

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.SpannedString
import android.text.style.ForegroundColorSpan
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
import kotlin.math.ceil

/**
 * 右侧「节目单」页：当前频道的 7 天可回看节目列表（数据由 [GuidePanel] 从 CatchupGuides 取）。
 *
 * 采用原生 [ListView] 虚拟化复用：只保留屏幕内约十余个视图与 ViewHolder，
 * 避免 7 天 200+ 档节目一次性铺开上千个视图导致老盒子首开掉帧与内存飙升。
 */
internal class CatchupPanel(
    private val context: Context,
    /** 选中一档节目（pid, program）：从它的片头开始回看 */
    private val onProgramSelected: (String, CatchupProgram) -> Unit,
    private val onLiveSelected: () -> Unit,
) {

    private val selectOnTap = !context.isTv()
    private val measurePaint = Paint()
    private val liveRowTitle: CharSequence = SpannableStringBuilder("● 回到直播").apply {
        setSpan(ForegroundColorSpan(BRAND_RED), 0, 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
    }.let(::SpannedString)

    private sealed class Entry {
        class DayHeader(
            val label: CharSequence,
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
            /** 预排版标题（含混排光学对齐），滚动复用 getView 零锁零排版分配 */
            val titleText: CharSequence,
            /** 光标能不能停在这一行、点下去有没有反应 */
            var selectable: Boolean = true,
            /** 当前正在看的那档（回看中那档，或直播时的正在播档） */
            var active: Boolean = false,
            var status: String = "",
        ) : Entry() {
            fun syncState(
                channelPlayable: Boolean,
                now: Long,
                watching: CatchupProgram?,
                onAir: CatchupProgram?,
            ) {
                if (isLiveRow) {
                    active = false
                    return
                }
                val p = program ?: return
                val future = p.startAt > now
                val playable = channelPlayable && p.playable && !future
                val isWatching = watching != null && p.startAt == watching.startAt
                val isOnAir = onAir != null && p.startAt == onAir.startAt
                selectable = playable
                active = if (watching != null) isWatching else isOnAir
                status = when {
                    isWatching -> WATCHING_TEXT
                    isOnAir -> ON_AIR_TEXT
                    !playable && !future -> UNPLAYABLE_TEXT
                    else -> ""
                }
            }
        }
    }

    /** 电视端按天分页的节目桶：顶部固定日期栏展示当前天，左右键直接翻页、上下键触边自动跨天 */
    private class DayBucket(
        val dayKey: Long,
        val label: CharSequence,
        val rows: ArrayList<Entry.ProgramRow> = ArrayList(),
    )

    private class HeaderHolder(val labelView: TextView)

    private class RowHolder(
        val root: LinearLayout,
        val focusBg: GradientDrawable?,
        val timeView: TextView,
        val titleView: TextView,
        val playingBars: PlayingBarsView,
        val statusView: TextView,
        var boundRow: Entry.ProgramRow? = null,
        var appliedCompact: Boolean = false,
    )

    private val headerTitleView = context.singleLineText(
        if (selectOnTap) SECTION_TEXT_SP else TV_SECTION_TEXT_SP,
        SECTION_TITLE_COLOR,
        ellipsizeEnd = true,
    ).apply {
        letterSpacing = 0.04f
    }

    /** 手机端回看态展示可点「回到直播」（带独立触控内边距）；电视端不占位，改由下方固定日期栏承接按天切换 */
    private val headerLiveAction: TextView? = if (selectOnTap) {
        context.singleLineText(
            SECTION_TEXT_SP,
            BRAND_RED,
            bold = true,
        ).apply {
            text = "回到直播"
            visibility = View.GONE
            isFocusable = false
            setPadding(
                context.dp(HEADER_ACTION_H_PAD_DP),
                context.dp(HEADER_ACTION_V_PAD_DP),
                context.dp(HEADER_ACTION_H_PAD_DP),
                context.dp(HEADER_ACTION_V_PAD_DP),
            )
            isClickable = true
            attachTouchPressScale(0.92f)
            setOnClickListener { onLiveSelected() }
        }
    } else {
        null
    }

    private val mediumTypeface: Typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)

    private val tvDayLabelView: TextView? = if (!selectOnTap) {
        context.singleLineText(TV_DAY_BAR_TEXT_SP, TV_DAY_BAR_TEXT_COLOR, ellipsizeEnd = true).apply {
            typeface = mediumTypeface
            letterSpacing = 0.02f
        }
    } else {
        null
    }

    private val tvDayPrevArrow: TextView? = if (!selectOnTap) {
        context.singleLineText(TV_DAY_ARROW_SP, TV_DAY_ARROW_DISABLED_COLOR).apply {
            text = "◀"
        }
    } else {
        null
    }

    private val tvDayNextArrow: TextView? = if (!selectOnTap) {
        context.singleLineText(TV_DAY_ARROW_SP, TV_DAY_ARROW_DISABLED_COLOR).apply {
            text = "▶"
        }
    } else {
        null
    }

    /** 电视端常驻在列表顶部的当前日期栏：清晰标出具体哪天，并在右侧以亮暗箭头提示左右键可翻方向 */
    private val tvDayBar: LinearLayout? = if (!selectOnTap) {
        LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            setPadding(
                context.dp(ROW_H_PADDING_DP),
                context.dp(TV_DAY_BAR_TOP_PADDING_DP),
                context.dp(ROW_H_PADDING_DP),
                context.dp(TV_DAY_BAR_BOTTOM_PADDING_DP),
            )
            tvDayLabelView?.let { label ->
                addView(label, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            }
            tvDayPrevArrow?.let { prev ->
                addView(
                    prev,
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        marginStart = context.dp(10)
                    },
                )
            }
            tvDayNextArrow?.let { next ->
                addView(
                    next,
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        marginStart = context.dp(TV_DAY_ARROW_GAP_DP)
                    },
                )
            }
        }
    } else {
        null
    }

    private val headerView = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        if (selectOnTap) {
            setPadding(
                context.dp(ROW_H_PADDING_DP),
                0,
                context.dp((ROW_H_PADDING_DP - HEADER_ACTION_H_PAD_DP).coerceAtLeast(0)),
                0,
            )
            headerTitleView.setPadding(
                0,
                context.dp(HEADER_ACTION_V_PAD_DP),
                context.dp(HEADER_ACTION_H_PAD_DP),
                context.dp(HEADER_ACTION_V_PAD_DP),
            )
        } else {
            setPadding(
                context.dp(ROW_H_PADDING_DP),
                context.dp(HEADER_TOP_PADDING_DP),
                context.dp(ROW_H_PADDING_DP),
                context.dp(TV_HEADER_BOTTOM_PADDING_DP),
            )
        }
        addView(headerTitleView, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        headerLiveAction?.let { action ->
            addView(
                action,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT),
            )
        }
    }

    private val tipView = context.panelTipText(ROW_H_PADDING_DP, 14, 8).apply {
        visibility = View.GONE
    }

    private val entries = ArrayList<Entry>()
    private val dayBuckets = ArrayList<DayBucket>()
    private var activeDayIndex = -1
    private var focusedIndex = -1
    private var boundPid: String? = null
    private var boundGuide: CatchupGuide? = null
    private var hasLiveRow = false
    private var isVisible = false
    private var compact = false
    /** null = 无待办滚动；0 = 居中焦点行；1 = 对齐顶部；-1 = 对齐底部 */
    private var pendingScrollMode: Int? = null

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

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View =
            when (val entry = entries[position]) {
                is Entry.DayHeader -> bindHeaderView(convertView, entry)
                is Entry.ProgramRow -> bindProgramRowView(convertView, entry, position)
            }
    }

    private val listView = ListView(context).apply {
        divider = null
        dividerHeight = 0
        selector = ColorDrawable(Color.TRANSPARENT)
        isVerticalScrollBarEnabled = false
        overScrollMode = View.OVER_SCROLL_NEVER
        isFocusable = false
        itemsCanFocus = false
        clipToPadding = false
        setPadding(
            0,
            context.dp(if (selectOnTap) 0 else TV_LIST_TOP_PADDING_DP),
            0,
            context.dp(CONTENT_BOTTOM_PADDING_DP),
        )
        adapter = listAdapter
        // 首次展开面板时 listView 可能尚未完成首轮测量，待布局结束后再 post 定位，避免布局期同步 setSelectionFromTop 被吞
        addOnLayoutChangeListener { _, _, top, _, bottom, _, _, _, _ ->
            val mode = pendingScrollMode
            if (bottom - top > 0 && mode != null && isVisible) {
                pendingScrollMode = null
                post { scrollToFocused(smooth = false, scrollMode = mode) }
            }
        }
    }

    private val edgeFade = BlackEdgeFadeHelper(context.dp(EDGE_FADE_DP))

    private val bodyHost = object : FrameLayout(context) {
        override fun dispatchDraw(canvas: Canvas) {
            super.dispatchDraw(canvas)
            if (listView.visibility == View.VISIBLE) {
                edgeFade.draw(
                    canvas,
                    width,
                    height,
                    showTop = listView.canScrollVertically(-1),
                    showBottom = listView.canScrollVertically(1),
                )
            }
        }
    }.apply {
        addView(
            listView,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT),
        )
        addView(
            tipView,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
        )
    }

    private val root = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        visibility = View.GONE
        addView(
            headerView,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
        )
        tvDayBar?.let { bar ->
            addView(
                bar,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
            )
        }
        addView(bodyHost, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
    }

    val view: View get() = root

    fun setVisible(visible: Boolean) {
        isVisible = visible
        root.visibility = if (visible) View.VISIBLE else View.GONE
        if (!visible) {
            pendingScrollMode = null
            cancelDayFlipAnimations()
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
        cancelDayFlipAnimations()
        for (i in 0 until listView.childCount) {
            val child = listView.getChildAt(i)
            if (selectOnTap) {
                child.animate().cancel()
                child.scaleX = 1f
                child.scaleY = 1f
            }
            (child.tag as? RowHolder)?.playingBars?.setRunning(false)
        }
        entries.clear()
        dayBuckets.clear()
        activeDayIndex = -1
        tvDayBar?.visibility = View.GONE
        boundPid = null
        boundGuide = null
        focusedIndex = -1
        listAdapter.notifyDataSetChanged()
    }

    private fun cancelDayFlipAnimations() {
        listView.animate().cancel()
        listView.translationX = 0f
        listView.alpha = 1f
        tvDayLabelView?.let { label ->
            label.animate().cancel()
            label.translationX = 0f
            label.alpha = 1f
        }
        tvDayPrevArrow?.let { arrow ->
            arrow.animate().cancel()
            arrow.scaleX = 1f
            arrow.scaleY = 1f
        }
        tvDayNextArrow?.let { arrow ->
            arrow.animate().cancel()
            arrow.scaleX = 1f
            arrow.scaleY = 1f
        }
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
        activeDayIndex = -1
        dayBuckets.clear()
        tvDayBar?.visibility = View.GONE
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
        dayBuckets.clear()
        activeDayIndex = -1
        if (selectOnTap) {
            entries.ensureCapacity(guide.programs.size + 10)
            var lastDayKey = Long.MIN_VALUE
            for (program in guide.programs) {
                cal.timeInMillis = program.startAt * 1000L
                val key = calendarDayKey(cal)
                if (key != lastDayKey) {
                    entries.add(
                        Entry.DayHeader(
                            label = Typography.format(formatDayLabel(cal, key, todayKey, yesterdayKey)),
                            isFirst = entries.isEmpty(),
                        ),
                    )
                    lastDayKey = key
                }
                entries.add(
                    Entry.ProgramRow(
                        program = program,
                        isLiveRow = false,
                        dayKey = key,
                        clockText = ChannelDrawer.formatClock(program.startAt, tzOffsetMs),
                        titleText = Typography.format(program.title),
                    ).apply {
                        syncState(guide.channelPlayable, now, watching, onAir)
                    },
                )
            }
            focusedIndex = resolveInitialFocus(watching, prevFocusedStartAt, onAir)
        } else {
            var liveRowInserted = false
            var currentBucket: DayBucket? = null
            for (program in guide.programs) {
                cal.timeInMillis = program.startAt * 1000L
                val key = calendarDayKey(cal)
                val bucket = if (currentBucket != null && currentBucket.dayKey == key) {
                    currentBucket
                } else {
                    DayBucket(
                        dayKey = key,
                        label = Typography.format(formatDayLabel(cal, key, todayKey, yesterdayKey)),
                    ).also {
                        dayBuckets.add(it)
                        currentBucket = it
                    }
                }
                val row = Entry.ProgramRow(
                    program = program,
                    isLiveRow = false,
                    dayKey = key,
                    clockText = ChannelDrawer.formatClock(program.startAt, tzOffsetMs),
                    titleText = Typography.format(program.title),
                ).apply {
                    syncState(guide.channelPlayable, now, watching, onAir)
                }
                bucket.rows.add(row)
                if (wantLiveRow && !liveRowInserted && onAir != null && program.startAt == onAir.startAt) {
                    bucket.rows.add(buildLiveRow())
                    liveRowInserted = true
                }
            }
            if (wantLiveRow && !liveRowInserted && dayBuckets.isNotEmpty()) {
                val targetBucket = dayBuckets.lastOrNull { b -> b.rows.any { it.selectable } } ?: dayBuckets.last()
                val insertAt = targetBucket.rows.indexOfLast { it.selectable } + 1
                targetBucket.rows.add(insertAt, buildLiveRow())
            }
            val (dayIdx, rowIdx) = resolveInitialTvFocus(watching, prevFocusedStartAt, onAir)
            activeDayIndex = dayIdx
            if (dayIdx in dayBuckets.indices) {
                entries.addAll(dayBuckets[dayIdx].rows)
            }
            focusedIndex = rowIdx
            syncTvDayBar(animateDelta = 0)
        }

        tipView.visibility = View.GONE
        listView.visibility = View.VISIBLE
        listAdapter.notifyDataSetChanged()
        if (wasEmpty || scrollToFocus || !selectOnTap) {
            pendingScrollMode = SCROLL_CENTER
            listView.post {
                val mode = pendingScrollMode
                if (mode != null) {
                    pendingScrollMode = null
                    requestScrollToFocused(smooth = false, scrollMode = mode)
                }
            }
        }
    }

    private fun buildLiveRow(): Entry.ProgramRow = Entry.ProgramRow(
        program = null,
        isLiveRow = true,
        dayKey = null,
        clockText = "现在",
        titleText = liveRowTitle,
    )

    private fun updateExistingRows(
        guide: CatchupGuide,
        now: Long,
        watching: CatchupProgram?,
        onAir: CatchupProgram?,
        resetFocus: Boolean,
        scrollToFocus: Boolean,
    ) {
        if (!selectOnTap) {
            for (bucket in dayBuckets) {
                for (row in bucket.rows) {
                    row.syncState(guide.channelPlayable, now, watching, onAir)
                }
            }
            val currentRowValid = (entries.getOrNull(focusedIndex) as? Entry.ProgramRow)?.selectable == true
            if (resetFocus || !currentRowValid) {
                val (dayIdx, rowIdx) = resolveInitialTvFocus(watching, prevFocusedStartAt = null, onAir = onAir)
                val dayChanged = dayIdx != activeDayIndex
                activeDayIndex = dayIdx
                focusedIndex = rowIdx
                if (dayChanged) {
                    entries.clear()
                    if (dayIdx in dayBuckets.indices) {
                        entries.addAll(dayBuckets[dayIdx].rows)
                    }
                    listAdapter.notifyDataSetChanged()
                } else {
                    refreshVisibleRows()
                }
                syncTvDayBar(animateDelta = 0)
                requestScrollToFocused(smooth = false, scrollMode = SCROLL_CENTER)
            } else {
                refreshVisibleRows()
                syncTvDayBar(animateDelta = 0)
            }
            return
        }
        for (entry in entries) {
            (entry as? Entry.ProgramRow)?.syncState(guide.channelPlayable, now, watching, onAir)
        }
        val currentRowValid = (entries.getOrNull(focusedIndex) as? Entry.ProgramRow)?.selectable == true
        if (resetFocus || !currentRowValid) {
            focusedIndex = resolveInitialFocus(watching, prevFocusedStartAt = null, onAir = onAir)
        }
        refreshVisibleRows()
        if (scrollToFocus) {
            requestScrollToFocused(smooth = false, scrollMode = SCROLL_CENTER)
        }
    }

    private fun resolveInitialTvFocus(
        watching: CatchupProgram?,
        prevFocusedStartAt: Long?,
        onAir: CatchupProgram?,
    ): Pair<Int, Int> {
        fun locateStartAt(startAt: Long): Pair<Int, Int>? {
            for ((dayIdx, bucket) in dayBuckets.withIndex()) {
                val rowIdx = bucket.rows.indexOfFirst { it.program?.startAt == startAt && it.selectable }
                if (rowIdx >= 0) return dayIdx to rowIdx
            }
            return null
        }
        prevFocusedStartAt?.let { locateStartAt(it) }?.let { return it }
        watching?.let { locateStartAt(it.startAt) }?.let { return it }
        onAir?.let { locateStartAt(it.startAt) }?.let { return it }
        for (dayIdx in dayBuckets.indices.reversed()) {
            val rowIdx = dayBuckets[dayIdx].rows.indexOfLast { it.selectable && !it.isLiveRow }
            if (rowIdx >= 0) return dayIdx to rowIdx
        }
        for ((dayIdx, bucket) in dayBuckets.withIndex()) {
            val rowIdx = bucket.rows.indexOfFirst { it.selectable }
            if (rowIdx >= 0) return dayIdx to rowIdx
        }
        return if (dayBuckets.isNotEmpty()) (dayBuckets.lastIndex to -1) else (-1 to -1)
    }

    private fun resolveInitialFocus(
        watching: CatchupProgram?,
        prevFocusedStartAt: Long?,
        onAir: CatchupProgram?,
    ): Int {
        fun indexOfStartAt(startAt: Long): Int = entries.indexOfFirst {
            it is Entry.ProgramRow && it.program?.startAt == startAt && it.selectable
        }
        if (prevFocusedStartAt != null) {
            val idx = indexOfStartAt(prevFocusedStartAt)
            if (idx >= 0) return idx
        }
        if (watching != null) {
            val idx = indexOfStartAt(watching.startAt)
            if (idx >= 0) return idx
        }
        if (onAir != null) {
            val idx = indexOfStartAt(onAir.startAt)
            if (idx >= 0) return idx
        }
        val lastPlayable = entries.indexOfLast { it is Entry.ProgramRow && it.selectable && !it.isLiveRow }
        if (lastPlayable >= 0) return lastPlayable
        return entries.indexOfFirst { it is Entry.ProgramRow && it.selectable }
    }

    /** 上下键：跳到上一个/下一个可选行；电视端触到当天头尾时自动平滑跨天，到 7 天尽头停住不循环 */
    fun step(delta: Int) {
        if (entries.isEmpty() || delta == 0) return
        var index = if (focusedIndex in entries.indices) {
            focusedIndex
        } else {
            if (delta > 0) -1 else entries.size
        }
        while (true) {
            index += delta
            if (index !in entries.indices) {
                if (!selectOnTap) {
                    val nextDay = findAdjacentPlayableDayIndex(delta)
                    if (nextDay >= 0) {
                        switchTvDay(
                            targetDayIndex = nextDay,
                            focusLastSelectable = delta < 0,
                            animateDelta = delta,
                        )
                    }
                }
                return
            }
            val row = entries[index] as? Entry.ProgramRow
            if (row != null && row.selectable) break
        }
        setFocus(index, smooth = true, scrollMode = SCROLL_CENTER)
    }

    /**
     * 左右键：跳到上一天/下一天的第一档可选节目。列表按时间升序，[delta] 为负往更早的日期走。
     * 跳过整天没有可选节目的日期，到头就停在原地。
     * @return 是否成功跳到了另一天；已经在尽头或无可跳日期时返回 false
     */
    fun stepDay(delta: Int): Boolean {
        if (delta == 0) return false
        if (!selectOnTap) {
            val targetDay = findAdjacentPlayableDayIndex(delta)
            if (targetDay < 0) return false
            switchTvDay(targetDayIndex = targetDay, focusLastSelectable = false, animateDelta = delta)
            return true
        }
        val current = entries.getOrNull(focusedIndex) as? Entry.ProgramRow ?: return false
        val currentKey = current.dayKey ?: dayKeyFor(ProgramGuide.nowSec(), TimeZone.getDefault())
        val target = findDayStepTarget(
            size = entries.size,
            currentKey = currentKey,
            delta = delta,
            isSelectable = { (entries[it] as? Entry.ProgramRow)?.selectable == true },
            dayKeyAt = { (entries[it] as? Entry.ProgramRow)?.dayKey },
        )
        if (target < 0) return false
        setFocus(target, smooth = false, scrollMode = SCROLL_TOP)
        animateDayFlip(delta)
        return true
    }

    private fun findAdjacentPlayableDayIndex(delta: Int): Int =
        findAdjacentPlayableDay(
            size = dayBuckets.size,
            currentDayIndex = activeDayIndex,
            delta = delta,
            hasSelectable = { idx -> dayBuckets[idx].rows.any { it.selectable } },
        )

    private fun switchTvDay(targetDayIndex: Int, focusLastSelectable: Boolean, animateDelta: Int) {
        if (targetDayIndex !in dayBuckets.indices) return
        activeDayIndex = targetDayIndex
        val bucket = dayBuckets[targetDayIndex]
        entries.clear()
        entries.addAll(bucket.rows)
        focusedIndex = if (focusLastSelectable) {
            bucket.rows.indexOfLast { it.selectable }
        } else {
            bucket.rows.indexOfFirst { it.selectable }
        }
        listAdapter.notifyDataSetChanged()
        syncTvDayBar(animateDelta = animateDelta)
        val scrollMode = if (focusLastSelectable) SCROLL_BOTTOM else SCROLL_TOP
        requestScrollToFocused(smooth = false, scrollMode = scrollMode)
        animateDayFlip(animateDelta)
    }

    private fun syncTvDayBar(animateDelta: Int) {
        val bar = tvDayBar ?: return
        val bucket = dayBuckets.getOrNull(activeDayIndex)
        if (bucket == null) {
            bar.visibility = View.GONE
            return
        }
        bar.visibility = View.VISIBLE
        tvDayLabelView?.text = bucket.label
        val hasPrev = findAdjacentPlayableDayIndex(-1) >= 0
        val hasNext = findAdjacentPlayableDayIndex(1) >= 0
        tvDayPrevArrow?.setTextColor(if (hasPrev) TV_DAY_ARROW_ENABLED_COLOR else TV_DAY_ARROW_DISABLED_COLOR)
        tvDayNextArrow?.setTextColor(if (hasNext) TV_DAY_ARROW_ENABLED_COLOR else TV_DAY_ARROW_DISABLED_COLOR)
        if (animateDelta != 0) {
            animateTvDayBar(animateDelta)
        }
    }

    private fun animateTvDayBar(delta: Int) {
        tvDayLabelView?.let { label ->
            label.animate().cancel()
            val shift = (if (delta > 0) 1 else -1) * context.dp(TV_DAY_LABEL_SHIFT_DP).toFloat()
            label.translationX = shift
            label.alpha = DAY_FLIP_START_ALPHA
            label.animate()
                .translationX(0f)
                .alpha(1f)
                .setDuration(DAY_FLIP_MS)
                .setInterpolator(Motion.FLUID_OUT)
                .start()
        }
        val arrow = if (delta < 0) tvDayPrevArrow else tvDayNextArrow
        arrow?.let { view ->
            view.animate().cancel()
            view.scaleX = TV_DAY_ARROW_PULSE_SCALE
            view.scaleY = TV_DAY_ARROW_PULSE_SCALE
            view.animate()
                .scaleX(1f)
                .scaleY(1f)
                .setDuration(DAY_FLIP_MS)
                .setInterpolator(Motion.FLUID_SPRING)
                .start()
        }
    }

    private fun animateDayFlip(delta: Int) {
        listView.animate().cancel()
        val shift = (if (delta > 0) 1 else -1) * context.dp(DAY_FLIP_SHIFT_DP).toFloat()
        listView.translationX = shift
        listView.alpha = DAY_FLIP_START_ALPHA
        listView.animate()
            .translationX(0f)
            .alpha(1f)
            .setDuration(DAY_FLIP_MS)
            .setInterpolator(Motion.FLUID_OUT)
            .start()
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

    private fun setFocus(index: Int, smooth: Boolean, scrollMode: Int) {
        if (index == focusedIndex) {
            if (scrollMode != SCROLL_CENTER) requestScrollToFocused(smooth = false, scrollMode = scrollMode)
            return
        }
        val prev = focusedIndex
        focusedIndex = index
        // 只刷新旧焦点与新焦点两行（若在屏幕内），避免每次按键遍历或重绑整张列表
        refreshVisiblePosition(prev)
        refreshVisiblePosition(index)
        requestScrollToFocused(smooth = smooth, scrollMode = scrollMode)
    }

    private fun requestScrollToFocused(smooth: Boolean, scrollMode: Int = SCROLL_CENTER) {
        if (!isVisible || focusedIndex !in entries.indices) return
        if (listView.height > 0) {
            pendingScrollMode = null
            scrollToFocused(smooth = smooth, scrollMode = scrollMode)
        } else {
            pendingScrollMode = scrollMode
        }
    }

    private fun bindHeader(channelName: String, inCatchup: Boolean) {
        val name = channelName.ifEmpty { "节目单" }
        headerTitleView.text = Typography.format("$name · 7 天回看")
        headerLiveAction?.visibility = if (selectOnTap && inCatchup) View.VISIBLE else View.GONE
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
        if (selectOnTap) {
            holder.root.animate().cancel()
            holder.root.scaleX = 1f
            holder.root.scaleY = 1f
        }
        holder.boundRow = row
        holder.timeView.text = row.clockText
        holder.titleView.text = row.titleText
        holder.statusView.text = row.status
        holder.statusView.visibility = if (row.status.isEmpty()) View.GONE else View.VISIBLE
        holder.root.isClickable = row.selectable
        applyRowStyle(holder, row, focused = !selectOnTap && position == focusedIndex && row.selectable)
        return holder.root
    }

    /**
     * 清晰区分「遥控器当前焦点」与「正在播放/回看」两层状态：
     * - 电视：焦点行统一使用中性透白圆角焦点框 + 粗体；正在播/回看行用品牌红文字 + 音浪，
     *   与选台滚轮、设置页保持完全一致的两色语义；
     * - 手机：没有遥控光标，正在看的行红字加粗 + 音浪，其余白字 / 暗灰。
     */
    private fun applyRowStyle(holder: RowHolder, row: Entry.ProgramRow, focused: Boolean) {
        holder.focusBg?.alpha = if (focused) 255 else 0

        val bold = if (selectOnTap) row.active || row.isLiveRow else focused || row.isLiveRow
        val titleColor = when {
            !row.selectable -> DISABLED_COLOR
            row.isLiveRow -> Color.WHITE
            row.active -> BRAND_RED
            focused -> TEXT_FOCUSED
            else -> TEXT_MAIN
        }
        val timeColor = when {
            !row.selectable -> DISABLED_COLOR
            row.active -> BRAND_RED_SUB
            focused || row.isLiveRow -> TIME_FOCUSED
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
        val childIndex = position - listView.firstVisiblePosition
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
     * - 跨天对齐顶/底（[SCROLL_TOP] / [SCROLL_BOTTOM]）：精确落到当天首档或末档可选节目；
     * - 上下相邻微调：目标在屏幕内且接近边缘时按精确像素 [ListView.smoothScrollBy] 轻滑；
     * - 首次打开或远距离跳转：直接居中落位。
     */
    private fun scrollToFocused(smooth: Boolean, scrollMode: Int = SCROLL_CENTER) {
        if (!isVisible || focusedIndex !in entries.indices) return
        val viewportH = listView.height
        if (viewportH <= 0) {
            pendingScrollMode = scrollMode
            return
        }
        if (scrollMode == SCROLL_TOP) {
            listView.setSelectionFromTop(focusedIndex, context.dp(if (selectOnTap) 4 else TV_LIST_TOP_PADDING_DP))
            return
        }
        if (scrollMode == SCROLL_BOTTOM) {
            val offset = (viewportH - estimateRowHeightPx() - context.dp(CONTENT_BOTTOM_PADDING_DP)).coerceAtLeast(0)
            listView.setSelectionFromTop(focusedIndex, offset)
            return
        }
        val childIndex = focusedIndex - listView.firstVisiblePosition
        if (childIndex in 0 until listView.childCount) {
            val child = listView.getChildAt(childIndex)
            val lookahead = child.height.coerceAtLeast(context.dp(36))
            if (child.top >= lookahead && child.bottom <= viewportH - lookahead) return
            if (smooth) {
                val dy = if (child.top < lookahead) child.top - lookahead else child.bottom - (viewportH - lookahead)
                listView.smoothScrollBy(dy, FOCUS_SCROLL_MS)
            } else {
                listView.setSelectionFromTop(focusedIndex, ((viewportH - child.height) / 2).coerceAtLeast(0))
            }
            return
        }
        val offset = ((viewportH - estimateRowHeightPx()) / 2).coerceAtLeast(0)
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
        val tv = context.panelSectionHeader(ROW_H_PADDING_DP, DAY_TOP_PADDING_DP, DAY_BOTTOM_PADDING_DP).apply {
            if (!selectOnTap) setTextSize(TypedValue.COMPLEX_UNIT_SP, TV_SECTION_TEXT_SP)
            layoutParams = AbsListView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
        }
        val holder = HeaderHolder(tv)
        tv.tag = holder
        return holder
    }

    private fun timeTextSp(): Float = when {
        compact -> COMPACT_TIME_TEXT_SP
        !selectOnTap -> TV_TIME_TEXT_SP
        else -> TIME_TEXT_SP
    }

    private fun timeColWidthDp(): Int = when {
        compact -> COMPACT_TIME_COL_WIDTH_DP
        !selectOnTap -> TV_TIME_COL_WIDTH_DP
        else -> TIME_COL_WIDTH_DP
    }

    /** 兼容系统大字号（sp）：常规字号保持既定列宽，调大字号时按实际数字宽度自动拓宽防止裁切 */
    private fun timeColWidthPx(): Int {
        measurePaint.textSize = TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_SP,
            timeTextSp(),
            context.resources.displayMetrics,
        )
        val measured = ceil(maxOf(measurePaint.measureText("00:00"), measurePaint.measureText("现在"))).toInt()
        return maxOf(context.dp(timeColWidthDp()), measured + context.dp(4))
    }

    private fun titleTextSp(): Float = when {
        compact -> COMPACT_TITLE_TEXT_SP
        !selectOnTap -> TV_TITLE_TEXT_SP
        else -> TITLE_TEXT_SP
    }

    private fun statusTextSp(): Float = when {
        compact -> COMPACT_STATUS_TEXT_SP
        !selectOnTap -> TV_STATUS_TEXT_SP
        else -> STATUS_TEXT_SP
    }

    private fun createRowView(): RowHolder {
        val timeView = context.singleLineText(timeTextSp(), GRAY_MUTED).apply {
            fontFeatureSettings = "tnum"
        }
        val titleView = context.singleLineText(titleTextSp(), TEXT_MAIN, ellipsizeEnd = true)
        val playingBars = PlayingBarsView(context, BRAND_RED).apply {
            visibility = View.GONE
        }
        val statusView = context.singleLineText(statusTextSp(), BRAND_RED_SUB)
        val vPad = context.dp(if (compact) COMPACT_ROW_VERTICAL_PADDING_DP else ROW_VERTICAL_PADDING_DP)
        val timeWidth = timeColWidthPx()
        val focusBg = if (selectOnTap) null else tvFocusCardDrawable(context).apply { alpha = 0 }
        val rowRoot = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isClickable = true
            isFocusable = false
            layoutParams = AbsListView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
            setPadding(context.dp(ROW_H_PADDING_DP), vPad, context.dp(ROW_H_PADDING_DP), vPad)
            background = focusBg ?: context.getDrawable(R.drawable.channel_bg)
            attachTouchPressScale(0.97f)
            addView(timeView, LinearLayout.LayoutParams(timeWidth, ViewGroup.LayoutParams.WRAP_CONTENT))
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
                ).apply {
                    marginStart = context.dp(6)
                    bottomMargin = context.dp(1)
                },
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
        holder.timeView.setTextSize(TypedValue.COMPLEX_UNIT_SP, timeTextSp())
        val width = timeColWidthPx()
        (holder.timeView.layoutParams as? LinearLayout.LayoutParams)?.let { lp ->
            if (lp.width != width) {
                lp.width = width
                holder.timeView.layoutParams = lp
            }
        }
        holder.titleView.setTextSize(TypedValue.COMPLEX_UNIT_SP, titleTextSp())
        holder.statusView.setTextSize(TypedValue.COMPLEX_UNIT_SP, statusTextSp())
    }

    internal companion object {
        private const val TYPE_HEADER = 0
        private const val TYPE_ROW = 1
        private const val SCROLL_CENTER = 0
        private const val SCROLL_TOP = 1
        private const val SCROLL_BOTTOM = -1
        private const val EDGE_FADE_DP = 24
        private const val FOCUS_SCROLL_MS = 120
        private const val DAY_FLIP_SHIFT_DP = 14
        private const val TV_DAY_LABEL_SHIFT_DP = 10
        private const val DAY_FLIP_START_ALPHA = 0.65f
        private const val DAY_FLIP_MS = 180L
        private const val TV_DAY_ARROW_PULSE_SCALE = 1.22f
        private const val WATCHING_TEXT = "回看中"
        private const val ON_AIR_TEXT = "正在播"
        private const val UNPLAYABLE_TEXT = "不可回看"
        private const val SECTION_TEXT_SP = 13f
        private const val TV_SECTION_TEXT_SP = 14f
        private const val TV_DAY_BAR_TEXT_SP = 15f
        private const val TV_DAY_BAR_TEXT_COLOR = 0xFFEBEBEB.toInt()
        private const val TV_DAY_ARROW_SP = 11.5f
        private const val TV_DAY_ARROW_ENABLED_COLOR = 0xCCFFFFFF.toInt()
        private const val TV_DAY_ARROW_DISABLED_COLOR = 0x2EFFFFFF
        private const val TV_DAY_ARROW_GAP_DP = 12
        private const val TIME_TEXT_SP = 13f
        private const val TV_TIME_TEXT_SP = 14f
        private const val COMPACT_TIME_TEXT_SP = 12f
        private const val TITLE_TEXT_SP = 15.5f
        private const val TV_TITLE_TEXT_SP = 16.5f
        private const val COMPACT_TITLE_TEXT_SP = 14.5f
        private const val STATUS_TEXT_SP = 11.5f
        private const val TV_STATUS_TEXT_SP = 12.5f
        private const val COMPACT_STATUS_TEXT_SP = 11f
        private const val HEADER_TOP_PADDING_DP = 4
        private const val TV_HEADER_BOTTOM_PADDING_DP = 4
        private const val TV_DAY_BAR_TOP_PADDING_DP = 4
        private const val TV_DAY_BAR_BOTTOM_PADDING_DP = 10
        private const val TV_LIST_TOP_PADDING_DP = 4
        private const val HEADER_ACTION_H_PAD_DP = 6
        private const val HEADER_ACTION_V_PAD_DP = 8
        private const val ROW_H_PADDING_DP = 10
        private const val ROW_VERTICAL_PADDING_DP = 10
        private const val COMPACT_ROW_VERTICAL_PADDING_DP = 9
        private const val TIME_COL_WIDTH_DP = 44
        private const val TV_TIME_COL_WIDTH_DP = 48
        private const val COMPACT_TIME_COL_WIDTH_DP = 40
        private const val PLAYING_BARS_SIZE_DP = 12
        private const val FIRST_DAY_TOP_PADDING_DP = 6
        private const val DAY_TOP_PADDING_DP = 14
        private const val DAY_BOTTOM_PADDING_DP = 4
        private const val CONTENT_BOTTOM_PADDING_DP = 14
        private const val TIME_FOCUSED = 0xFFD9D9D9.toInt()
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

        private inline fun findAdjacentPlayableDay(
            size: Int,
            currentDayIndex: Int,
            delta: Int,
            hasSelectable: (Int) -> Boolean,
        ): Int {
            if (delta == 0 || currentDayIndex !in 0 until size) return -1
            val step = if (delta > 0) 1 else -1
            var i = currentDayIndex + step
            while (i in 0 until size) {
                if (hasSelectable(i)) return i
                i += step
            }
            return -1
        }

        /** 按天分页下查找上一天（[delta] < 0）或下一天（[delta] > 0）中最近一个含可选节目的天索引 */
        internal fun findAdjacentPlayableDay(
            dayHasSelectable: List<Boolean>,
            currentDayIndex: Int,
            delta: Int,
        ): Int = findAdjacentPlayableDay(
            size = dayHasSelectable.size,
            currentDayIndex = currentDayIndex,
            delta = delta,
            hasSelectable = { dayHasSelectable[it] },
        )

        private inline fun findDayStepTarget(
            size: Int,
            currentKey: Long,
            delta: Int,
            isSelectable: (Int) -> Boolean,
            dayKeyAt: (Int) -> Long?,
        ): Int {
            if (delta == 0) return -1
            if (delta > 0) {
                for (i in 0 until size) {
                    if (isSelectable(i)) {
                        val key = dayKeyAt(i)
                        if (key != null && key > currentKey) return i
                    }
                }
                return -1
            }
            var targetKey = Long.MIN_VALUE
            var firstIdx = -1
            for (i in 0 until size) {
                if (isSelectable(i)) {
                    val key = dayKeyAt(i)
                    if (key != null && key < currentKey && key > targetKey) {
                        targetKey = key
                        firstIdx = i
                    }
                }
            }
            return firstIdx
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
            if (dayKeys.size != selectable.size) return -1
            return findDayStepTarget(
                size = dayKeys.size,
                currentKey = currentKey,
                delta = delta,
                isSelectable = { selectable[it] },
                dayKeyAt = { dayKeys[it] },
            )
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
            val cal = Calendar.getInstance(timeZone).apply { timeInMillis = nowSec * 1000L }
            val todayKey = calendarDayKey(cal)
            cal.add(Calendar.DAY_OF_YEAR, -1)
            val yesterdayKey = calendarDayKey(cal)
            cal.timeInMillis = dayStartSec * 1000L
            return formatDayLabel(cal, calendarDayKey(cal), todayKey, yesterdayKey)
        }
    }
}
