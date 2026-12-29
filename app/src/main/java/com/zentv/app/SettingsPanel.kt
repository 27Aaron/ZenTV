package com.zentv.app

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import kotlin.math.roundToInt
import com.zentv.app.data.AspectMode
import com.zentv.app.data.AutoStartMode
import com.zentv.app.data.ClockMode
import com.zentv.app.data.DecoderMode
import com.zentv.app.data.YspClient

/** 设置页里的一项（去掉 data 修饰符，避免 -keep 规则强留 ~35 个合成方法） */
internal sealed interface SettingsEntry {
    class Quality(
        val definition: YspClient.Definition,
        val title: String,
        val detail: String,
    ) : SettingsEntry

    class Decoder(val mode: DecoderMode, val label: String) : SettingsEntry

    class Aspect(val mode: AspectMode, val label: String) : SettingsEntry

    class Clock(val mode: ClockMode, val label: String) : SettingsEntry

    class AutoStart(val mode: AutoStartMode, val label: String) : SettingsEntry

    /** 命令项：按确定执行，不参与「生效中」的红字和两次确定关闭的规则 */
    object Update : SettingsEntry
}

/**
 * 设置页：分组标题 + 一行三项的选项格，整页可滚动。
 *
 * 上下键在行之间移动，左右键在同一行里移动；到行头/行尾就停住，不循环也不切分组。
 * 确定键分两下：第一下让光标停着的选项生效并保存，页面留着；
 * 再按一次同一个选项才收起侧边栏、回到全屏播放。
 * 最后一组「版本更新」是一条命令项：名字占第一列、状态占后两列，两段文字同一行同高，字号比选项小一档。
 */
internal class SettingsPanel(
    private val context: Context,
    private val onSelected: (SettingsEntry) -> Unit,
    private val onClose: () -> Unit,
    /** 光标停上/离开顶上的「设置」标签。标签归侧边栏管，短底杠跟着光标挪 */
    private val onTabCursor: (Boolean) -> Unit,
) {
    private class Section(
        val title: String,
        val entries: List<SettingsEntry>,
        val emptyText: String? = null,
    )

    private class OptionCell(
        val root: LinearLayout,
        val label: TextView,
        val detail: TextView,
        val cursorBar: View,
        /** 「检查更新」这种整行命令项：横向布局，不复用选项格的池子 */
        val action: Boolean = false,
    )

    private val isTvDevice = context.isTv()
    private val measurePaint = Paint()
    private val edgeFade = BlackEdgeFadeHelper(context.dp(EDGE_FADE_DP))
    /** TV 端浮游圆角胶囊焦点框：跨格时平滑飞向目标格并融合底色/描边，按确定时轻弹确认脉冲，零 requestLayout */
    private val tvFocusPill: FocusPillView? = if (isTvDevice) {
        FocusPillView(
            context,
            cornerRadiusPx = context.dp(FOCUS_BG_RADIUS_DP).toFloat(),
            strokeWidthPx = context.dp(1).coerceAtLeast(1).toFloat(),
        )
    } else {
        null
    }
    private val focusRectScratch = RectF()

    private val content = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.TOP
        clipChildren = false
        setPadding(
            context.dp(CONTENT_H_PADDING_DP),
            context.dp(CONTENT_TOP_PADDING_DP),
            context.dp(CONTENT_H_PADDING_DP),
            context.dp(CONTENT_BOTTOM_PADDING_DP),
        )
    }

    private val scrollHost = FrameLayout(context).apply {
        clipChildren = false
        clipToPadding = false
        tvFocusPill?.let { pill ->
            addView(
                pill,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                ),
            )
        }
        addView(
            content,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )
    }

    private val scrollView = object : ScrollView(context) {
        override fun dispatchDraw(canvas: Canvas) {
            super.dispatchDraw(canvas)
            val showTop = canScrollVertically(-1)
            val showBottom = canScrollVertically(1)
            if (showTop || showBottom) {
                canvas.save()
                canvas.translate(scrollX.toFloat(), scrollY.toFloat())
                edgeFade.draw(canvas, width, height, showTop, showBottom)
                canvas.restore()
            }
        }
    }.apply {
        isFillViewport = true
        isVerticalScrollBarEnabled = false
        overScrollMode = View.OVER_SCROLL_NEVER
        isFocusable = false
        addView(
            scrollHost,
            ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )
    }

    private val root = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        visibility = View.GONE
        // 版本号离底边留一点，别贴着面板边缘
        setPadding(0, 0, 0, context.dp(ROOT_BOTTOM_PADDING_DP))
        addView(scrollView, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
    }

    private val cells = ArrayList<OptionCell>()
    private val cellPool = ArrayList<OptionCell>()
    private var updateCell: OptionCell? = null

    private var sections: List<Section> = emptyList()
    private var entries: List<SettingsEntry> = emptyList()
    /** 每行的选项在 [entries] 里的下标区间，和屏幕上一行三项对齐 */
    private var rows: List<IntRange> = emptyList()
    private var qualities: List<YspClient.Definition> = emptyList()
    private var currentFn: String = ""
    private var decoderMode: DecoderMode = DecoderMode.AUTO
    private var aspectMode: AspectMode = AspectMode.FIT
    private var clockMode: ClockMode = ClockMode.HIDDEN
    private var autoStartMode: AutoStartMode = AutoStartMode.OFF
    private val showAutoStart: Boolean = isTvDevice
    private var focusedEntry: SettingsEntry? = null
    private var focusedIndex = 0
    private var lastRenderedFocusedIndex = -1

    /** 「版本更新」那格下面的一行状态：当前版本 / 正在检查 / 有新版本 / 下载进度 */
    private var updateDetail = ""
    private var updateHighlight = false

    /** 光标这会儿停在顶上的「设置」标签上，还没进选项格 */
    private var cursorOnTab = false
    private var isVisible = false
    private var dirty = true
    private var mainTextSp = OPTION_TEXT_SP
    private var lastRootWidth = -1

    val view: View get() = root

    /** 光标是否停在顶上的「设置」标签上 */
    val isCursorOnTab: Boolean get() = cursorOnTab

    init {
        root.addView(
            createVersionFooter(),
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )
        scrollView.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            if (isVisible) scrollToFocused()
        }
        content.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            if (isVisible && isTvDevice && !cursorOnTab && tvFocusPill?.isMoving != true) {
                syncFocusPill(animate = false)
            }
        }
        // 一行三项：面板窄（小屏手机横屏）时统一缩一档字号，宽窄只影响字号
        root.addOnLayoutChangeListener { _, left, _, right, _, _, _, _, _ ->
            val width = right - left
            if (width <= 0 || width == lastRootWidth) return@addOnLayoutChangeListener
            lastRootWidth = width
            val nextSp = if (width / COLUMNS_PER_ROW < context.dp(COMPACT_COLUMN_WIDTH_DP)) {
                COMPACT_OPTION_TEXT_SP
            } else {
                OPTION_TEXT_SP
            }
            if (nextSp != mainTextSp) {
                mainTextSp = nextSp
                for (cell in cells) {
                    cell.label.setTextSize(
                        TypedValue.COMPLEX_UNIT_SP,
                        if (cell.action) actionLabelSp() else mainTextSp,
                    )
                    if (cell.action) {
                        cell.detail.setTextSize(TypedValue.COMPLEX_UNIT_SP, actionDetailSp())
                    }
                }
            }
        }
    }

    /** 服务端下发的画质清单。不可播的档位由调用方先滤掉，这里按高画质优先排序（蓝光 → 超清 → 高清） */
    fun setQualities(list: List<YspClient.Definition>, current: String) {
        val sorted = sortQualitiesDescending(list)
        if (sorted == qualities) {
            applySetting(currentFn != current) { currentFn = current }
            return
        }
        qualities = sorted
        currentFn = current
        rebuild()
        dirty = true
        if (isVisible) render()
    }

    fun setDecoderMode(mode: DecoderMode) = applySetting(decoderMode != mode) { decoderMode = mode }

    fun setAspectMode(mode: AspectMode) = applySetting(aspectMode != mode) { aspectMode = mode }

    fun setClockMode(mode: ClockMode) = applySetting(clockMode != mode) { clockMode = mode }

    fun setAutoStartMode(mode: AutoStartMode) = applySetting(autoStartMode != mode) { autoStartMode = mode }

    private inline fun applySetting(changed: Boolean, update: () -> Unit) {
        if (!changed) return
        update()
        if (isVisible) updateCellStates()
    }

    /** 「版本更新」下面的状态行；有新版本或正在下载时整格标红 */
    fun setUpdateState(detail: String, highlight: Boolean) {
        if (updateDetail == detail && updateHighlight == highlight) return
        updateDetail = detail
        updateHighlight = highlight
        if (!isVisible) return
        applyUpdateDetailToCell()
        updateCellStates()
    }

    /** 状态行在面板不可见时也会变（预建之后、打开之前查到新版本），打开时要补上 */
    private fun applyUpdateDetailToCell() {
        val cell = updateCell ?: return
        cell.detail.text = updateDetail
        cell.detail.visibility = if (updateDetail.isEmpty()) View.GONE else View.VISIBLE
    }

    fun setVisible(visible: Boolean) {
        if (isVisible == visible) {
            if (visible) {
                if (dirty) {
                    render()
                } else {
                    applyUpdateDetailToCell()
                    updateCellStates()
                    postScrollToFocused()
                }
            }
            return
        }
        isVisible = visible
        root.visibility = if (visible) View.VISIBLE else View.GONE
        if (visible) {
            // 刚进设置页：光标先停在顶上的「设置」标签上，按往下才进选项格
            cursorOnTab = true
            if (dirty) {
                render()
            } else {
                applyUpdateDetailToCell()
                updateCellStates()
            }
            onTabCursor(true)
        }
    }

    /**
     * 上下键：在行之间移动光标，列号尽量保持；到顶/到底就停住，不循环。
     * 最上面一行是「设置」标签：往下从标签进选项格，第一行再往上回到标签。
     */
    fun step(delta: Int) {
        if (cursorOnTab) {
            if (delta > 0) {
                setCursorOnTab(false)
                updateCellStates(animateCursor = true)
                postScrollToFocused()
            }
            return
        }
        val rowIndex = rowIndexOf(focusedIndex)
        val targetRow = rowIndex + delta
        if (rowIndex < 0) return
        if (targetRow < 0) {
            setCursorOnTab(true)
            updateCellStates(animateCursor = true)
            return
        }
        if (targetRow !in rows.indices) {
            nudgeFocusedCell(dx = 0f, dy = delta * context.dp(BOUNDARY_BUMP_DP).toFloat())
            return
        }
        val row = rows[targetRow]
        val column = focusedIndex - rows[rowIndex].first
        setFocus(row.first + column.coerceAtMost(row.last - row.first))
    }

    /**
     * 左右键：在同一行里移动光标；到行头/行尾就停住并轻弹提示撞墙，不切分组也不循环。
     * 光标在标签上时不动，那时由侧边栏切标签
     */
    fun moveHorizontal(delta: Int) {
        if (cursorOnTab) return
        val row = rows.getOrNull(rowIndexOf(focusedIndex)) ?: return
        val next = focusedIndex + delta
        if (next !in row) {
            nudgeFocusedCell(dx = delta * context.dp(BOUNDARY_BUMP_DP).toFloat(), dy = 0f)
            return
        }
        setFocus(next)
    }

    /** 光标走到行头/行尾或最底行再按方向键时，轻弹一下再回位，告知用户已到边界 */
    private fun nudgeFocusedCell(dx: Float, dy: Float) {
        val target = cells.getOrNull(focusedIndex)?.root ?: return
        nudgeView(target, dx, dy)
        tvFocusPill?.let { nudgeView(it, dx, dy) }
    }

    private fun nudgeView(view: View, dx: Float, dy: Float) {
        view.animate().cancel()
        view.animate()
            .translationX(dx)
            .translationY(dy)
            .setDuration(BOUNDARY_OUT_MS)
            .setInterpolator(Motion.FLUID_OUT)
            .withEndAction {
                view.animate()
                    .translationX(0f)
                    .translationY(0f)
                    .setDuration(BOUNDARY_BACK_MS)
                    .setInterpolator(Motion.FLUID_SPRING)
                    .start()
            }
            .start()
    }

    /**
     * 确定键/点击：光标还在标签上时先进选项格（和按往下一样）；
     * 在选项上时第一下让选项生效并保存，已经是生效中的再按一下才收起侧边栏
     */
    fun selectFocused() {
        if (cursorOnTab) {
            step(1)
            return
        }
        entries.getOrNull(focusedIndex)?.let { activate(it) }
    }

    private fun activate(entry: SettingsEntry) {
        focusedEntry = entry
        // 「检查更新」是命令，不是选项：按一下执行，页面留着；再按一下还是执行，不收起侧边栏
        if (entry is SettingsEntry.Update) {
            root.hapticConfirm()
            tvFocusPill?.pulseConfirm()
            updateCellStates(animateCursor = true)
            onSelected(entry)
            return
        }
        if (isActive(entry)) {
            onClose()
            return
        }
        markActive(entry)
        root.hapticConfirm()
        tvFocusPill?.pulseConfirm()
        updateCellStates(animateCursor = true)
        onSelected(entry)
    }

    private fun setFocus(index: Int) {
        if (index == focusedIndex && !cursorOnTab) return
        focusedIndex = index
        focusedEntry = entries[index]
        setCursorOnTab(false)
        updateCellStates(animateCursor = true)
        postScrollToFocused()
    }

    private fun setCursorOnTab(onTab: Boolean) {
        if (cursorOnTab == onTab) return
        cursorOnTab = onTab
        onTabCursor(onTab)
    }

    private fun rowIndexOf(index: Int): Int = rows.indexOfFirst { index in it }

    /** 「版本更新」只有一格，整行铺满：状态文字放得下，也比挤在三列里好认 */
    private fun columnsOf(section: Section): Int =
        if (section.entries.all { it is SettingsEntry.Update }) 1 else COLUMNS_PER_ROW

    /** 「检查更新」行比其他选项收一档字号：它是命令和状态，不该像选项标题那么抢眼 */
    private fun actionLabelSp(): Float =
        if (mainTextSp <= COMPACT_OPTION_TEXT_SP) UPDATE_COMPACT_TEXT_SP else UPDATE_OPTION_TEXT_SP

    private fun actionDetailSp(): Float =
        if (mainTextSp <= COMPACT_OPTION_TEXT_SP) UPDATE_COMPACT_DETAIL_TEXT_SP else UPDATE_DETAIL_TEXT_SP

    private fun rebuild() {
        val qualityEntries = qualities.map { def ->
            val (title, detail) = qualityParts(def.name)
            SettingsEntry.Quality(def, title, detail)
        }
        sections = buildList {
            add(
                Section(
                    "画质",
                    qualityEntries,
                    emptyText = if (qualityEntries.isEmpty()) "暂时没有可选的画质" else null,
                ),
            )
            add(Section("解码方式", DECODER_OPTIONS.map { (m, l) -> SettingsEntry.Decoder(m, l) }))
            add(Section("画面比例", ASPECT_OPTIONS.map { (m, l) -> SettingsEntry.Aspect(m, l) }))
            add(Section("时间显示", CLOCK_OPTIONS.map { (m, l) -> SettingsEntry.Clock(m, l) }))
            if (showAutoStart) {
                add(Section("开机自启", AUTO_START_OPTIONS.map { (m, l) -> SettingsEntry.AutoStart(m, l) }))
            }
            add(Section("版本更新", listOf(SettingsEntry.Update)))
        }
        entries = sections.flatMap { it.entries }
        rows = buildList {
            var base = 0
            for (section in sections) {
                val count = section.entries.size
                val columns = columnsOf(section)
                var start = 0
                while (start < count) {
                    val end = minOf(start + columns, count)
                    add((base + start) until (base + end))
                    start = end
                }
                base += count
            }
        }

        // 解码方式/画面比例/时间显示三组固定有选项，entries 至少 8 项，不会为空
        val prev = focusedEntry
        var index = if (prev != null) entries.indexOfFirst { sameEntry(it, prev) } else -1
        if (index < 0) index = entries.indexOfFirst { it !is SettingsEntry.Update && isActive(it) }
        if (index < 0) index = 0
        focusedIndex = index
        focusedEntry = entries[index]
    }

    private fun isActive(entry: SettingsEntry): Boolean = when (entry) {
        is SettingsEntry.Quality -> entry.definition.fn == currentFn
        is SettingsEntry.Decoder -> entry.mode == decoderMode
        is SettingsEntry.Aspect -> entry.mode == aspectMode
        is SettingsEntry.Clock -> entry.mode == clockMode
        is SettingsEntry.AutoStart -> entry.mode == autoStartMode
        SettingsEntry.Update -> updateHighlight
    }

    private fun sameEntry(a: SettingsEntry, b: SettingsEntry): Boolean = when {
        a is SettingsEntry.Quality && b is SettingsEntry.Quality -> a.definition.fn == b.definition.fn
        a is SettingsEntry.Decoder && b is SettingsEntry.Decoder -> a.mode == b.mode
        a is SettingsEntry.Aspect && b is SettingsEntry.Aspect -> a.mode == b.mode
        a is SettingsEntry.Clock && b is SettingsEntry.Clock -> a.mode == b.mode
        a is SettingsEntry.AutoStart && b is SettingsEntry.AutoStart -> a.mode == b.mode
        else -> a === b
    }

    private fun markActive(entry: SettingsEntry) {
        when (entry) {
            is SettingsEntry.Quality -> currentFn = entry.definition.fn
            is SettingsEntry.Decoder -> decoderMode = entry.mode
            is SettingsEntry.Aspect -> aspectMode = entry.mode
            is SettingsEntry.Clock -> clockMode = entry.mode
            is SettingsEntry.AutoStart -> autoStartMode = entry.mode
            SettingsEntry.Update -> Unit
        }
    }

    private fun render() {
        dirty = false
        recycleCells()
        content.removeAllViews()
        var index = 0
        for ((sectionIndex, section) in sections.withIndex()) {
            content.addView(
                context.panelSectionHeader(
                    CELL_H_PADDING_DP,
                    if (sectionIndex == 0) FIRST_SECTION_TOP_PADDING_DP else SECTION_TOP_PADDING_DP,
                    SECTION_BOTTOM_PADDING_DP,
                    includePad = true,
                ).apply { text = section.title },
            )
            if (section.entries.isEmpty()) {
                section.emptyText?.let { tip ->
                    content.addView(context.panelTipText(CELL_H_PADDING_DP, 8, 14, includePad = true).apply { text = tip })
                }
                continue
            }
            var start = 0
            val columns = columnsOf(section)
            while (start < section.entries.size) {
                val end = minOf(start + columns, section.entries.size)
                val rowHasDetail = (start until end).any {
                    val e = section.entries[it]
                    (e is SettingsEntry.Quality && e.detail.isNotEmpty()) ||
                        (e is SettingsEntry.Update && updateDetail.isNotEmpty())
                }
                val rowVerticalPad = context.dp(
                    if (rowHasDetail) CELL_DETAIL_VERTICAL_PADDING_DP else CELL_VERTICAL_PADDING_DP,
                )
                val row = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    weightSum = columns.toFloat()
                    clipChildren = false
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    )
                }
                for (i in start until end) {
                    val entry = section.entries[i]
                    val cell: OptionCell
                    if (entry is SettingsEntry.Update) {
                        // 命令项：名字占第一列、状态占后两列，横向排列，复用单例不走选项格池
                        cell = obtainUpdateCell()
                        cell.label.text = "检查更新"
                        cell.label.setTextSize(TypedValue.COMPLEX_UNIT_SP, actionLabelSp())
                        cell.detail.text = updateDetail
                        cell.detail.setTextSize(TypedValue.COMPLEX_UNIT_SP, actionDetailSp())
                        cell.detail.visibility = if (updateDetail.isEmpty()) View.GONE else View.VISIBLE
                    } else {
                        cell = obtainCell()
                        cell.label.text = mainLabelOf(entry)
                        val detail = (entry as? SettingsEntry.Quality)?.detail.orEmpty()
                        cell.detail.text = detail
                        // 只有同行存在副标题（如画质分辨率）时才用 INVISIBLE 占位对齐；
                        // 整行无副标题的分组直接 GONE，避免下方多出一大截隐形空白
                        cell.detail.visibility = when {
                            detail.isNotEmpty() -> View.VISIBLE
                            rowHasDetail -> View.INVISIBLE
                            else -> View.GONE
                        }
                        cell.root.setPadding(
                            context.dp(CELL_H_PADDING_DP),
                            rowVerticalPad,
                            context.dp(CELL_H_PADDING_DP),
                            rowVerticalPad,
                        )
                        cell.label.setTextSize(TypedValue.COMPLEX_UNIT_SP, mainTextSp)
                    }
                    val rowIndex = index
                    cell.root.setOnClickListener { selectRow(rowIndex) }
                    cells.add(cell)
                    row.addView(cell.root)
                    index++
                }
                content.addView(row)
                start = end
            }
        }
        updateCellStates()
        postScrollToFocused()
    }

    private fun selectRow(index: Int) {
        val entry = entries.getOrNull(index) ?: return
        if (isTvDevice) setFocus(index)
        activate(entry)
    }

    private fun updateCellStates(animateCursor: Boolean = false) {
        val prevIndex = lastRenderedFocusedIndex
        // 手机端纯触摸无遥控光标：不展示选项下的红色短底杠，保持「设置」标签指示一致
        val nextIndex = if (cursorOnTab || !isTvDevice) -1 else focusedIndex
        lastRenderedFocusedIndex = nextIndex
        val sameRow = animateCursor &&
            prevIndex >= 0 &&
            nextIndex >= 0 &&
            prevIndex != nextIndex &&
            rowIndexOf(prevIndex) == rowIndexOf(nextIndex)
        val prevCell = cells.getOrNull(prevIndex)

        for ((index, cell) in cells.withIndex()) {
            val entry = entries.getOrNull(index) ?: continue
            // 清晰分离「遥控器焦点」与「当前生效」：
            // 聚焦未生效 = 灰白浮游胶囊框 + 纯白粗体 + 红底杠；聚焦已生效 = 暗红浮游胶囊框 + 红粗体 + 红底杠；
            // 未聚焦已生效 = 透明底 + 红常规字
            val focused = index == nextIndex
            val active = isActive(entry)
            val color = if (active) BRAND_RED else Color.WHITE
            val detailColor = when {
                active -> BRAND_RED
                focused -> DETAIL_FOCUSED_COLOR
                else -> GRAY_MUTED
            }
            Motion.animateTextColor(cell.label, color, animate = animateCursor)
            Motion.animateTextColor(cell.detail, detailColor, animate = animateCursor)
            cell.label.setTypeface(null, if (focused) Typeface.BOLD else Typeface.NORMAL)
            val bar = cell.cursorBar
            if (focused || index == prevIndex || bar.visibility == View.VISIBLE) {
                bar.animate().cancel()
            }
            if (focused) {
                bar.visibility = View.VISIBLE
                if (sameRow && prevCell != null && cell.root.width > 0 && prevCell.root.width > 0) {
                    val startDx = (prevCell.root.left + prevCell.root.width / 2f) -
                        (cell.root.left + cell.root.width / 2f)
                    bar.translationX = startDx
                    bar.scaleX = 1f
                    bar.alpha = 1f
                    bar.animate()
                        .translationX(0f)
                        .setDuration(Motion.INDICATOR_SLIDE_MS)
                        .setInterpolator(Motion.FLUID_SPRING)
                        .start()
                } else if (animateCursor && prevIndex != nextIndex) {
                    bar.translationX = 0f
                    bar.scaleX = 0.45f
                    bar.alpha = 0f
                    bar.animate()
                        .scaleX(1f)
                        .alpha(1f)
                        .setDuration(Motion.INDICATOR_FADE_MS)
                        .setInterpolator(Motion.FLUID_OUT)
                        .start()
                } else {
                    bar.translationX = 0f
                    bar.scaleX = 1f
                    bar.alpha = 1f
                }
            } else if (bar.visibility != View.INVISIBLE) {
                bar.translationX = 0f
                bar.scaleX = 1f
                bar.alpha = 1f
                bar.visibility = View.INVISIBLE
            }
        }
        if (isTvDevice) {
            syncFocusPill(animate = animateCursor)
        }
    }

    private fun syncFocusPill(animate: Boolean) {
        val pill = tvFocusPill ?: return
        if (cursorOnTab || !isVisible) {
            pill.setPillVisible(false, animate = animate && isVisible)
            return
        }
        val cell = cells.getOrNull(focusedIndex) ?: run {
            pill.setPillVisible(false, animate = false)
            return
        }
        val entry = entries.getOrNull(focusedIndex) ?: return
        val active = isActive(entry)
        val fillColor = if (active) FOCUS_ACTIVE_BG else FOCUS_BG
        val strokeColor = if (active) FOCUS_ACTIVE_STROKE else FOCUS_STROKE
        if (!rectInContent(cell.root, focusRectScratch)) {
            cell.root.post { if (isVisible && !cursorOnTab) syncFocusPill(animate = false) }
            return
        }
        val wasHidden = !pill.isPillVisible
        pill.moveTo(
            target = focusRectScratch,
            fillColor = fillColor,
            strokeColor = strokeColor,
            animate = animate && !wasHidden,
        )
        pill.setPillVisible(true, animate = animate && wasHidden)
    }

    private fun rectInContent(view: View, out: RectF): Boolean {
        if (view.width <= 0 || view.height <= 0) return false
        var left = 0f
        var top = 0f
        var current: View? = view
        while (current != null && current !== content) {
            left += current.left
            top += current.top
            current = current.parent as? View
        }
        if (current !== content) return false
        out.set(left, top, left + view.width, top + view.height)
        return true
    }

    private fun mainLabelOf(entry: SettingsEntry): CharSequence = when (entry) {
        is SettingsEntry.Quality -> entry.title
        is SettingsEntry.Decoder -> entry.label
        is SettingsEntry.Aspect -> entry.label
        is SettingsEntry.Clock -> entry.label
        is SettingsEntry.AutoStart -> entry.label
        SettingsEntry.Update -> "检查更新"
    }

    private fun qualityParts(name: String): Pair<String, String> {
        val trimmed = name.trim()
        if (trimmed.isEmpty()) return "" to ""
        val ws = trimmed.indexOfFirst { it.isWhitespace() }
        if (ws > 0) {
            val rest = trimmed.substring(ws + 1).trimStart()
            if (rest.isNotEmpty()) return trimmed.substring(0, ws) to rest
        }
        // 服务端偶尔不给空格：「高清540P」
        val digit = trimmed.indexOfFirst { it.isDigit() }
        if (digit > 0) return trimmed.substring(0, digit).trim() to trimmed.substring(digit).trim()
        return trimmed to ""
    }

    fun destroy() {
        root.animate().cancel()
        tvFocusPill?.cancelAnimations()
        for (cell in cells) cancelCellAnimations(cell)
        for (cell in cellPool) cancelCellAnimations(cell)
        updateCell?.let { cancelCellAnimations(it) }
    }

    private fun cancelCellAnimations(cell: OptionCell) {
        cell.root.animate().cancel()
        cell.root.scaleX = 1f
        cell.root.scaleY = 1f
        cell.root.translationX = 0f
        cell.root.translationY = 0f
        cell.cursorBar.animate().cancel()
    }

    private fun recycleCells() {
        tvFocusPill?.reset()
        for (cell in cells) {
            cancelCellAnimations(cell)
            cell.root.setOnClickListener(null)
            // 格子还挂在上一轮的横向行里，不摘下来下次 addView 会报「已经有父容器」
            (cell.root.parent as? ViewGroup)?.removeView(cell.root)
            if (!cell.action) cellPool.add(cell)
        }
        cells.clear()
    }

    private fun obtainCell(): OptionCell =
        if (cellPool.isNotEmpty()) cellPool.removeAt(cellPool.lastIndex) else createCell()

    private fun obtainUpdateCell(): OptionCell =
        updateCell ?: createUpdateCell().also { updateCell = it }

    private fun createCell(): OptionCell {
        // 分辨率小字用固定行高跟其他格子对齐；系统字号放大时行高也跟着长，不然文字会被裁掉
        val detailHeight = (context.dp(DETAIL_ROW_HEIGHT_DP) * context.resources.configuration.fontScale)
            .toInt()
            .coerceAtLeast(context.dp(DETAIL_ROW_HEIGHT_DP))
        val label = context.singleLineText(mainTextSp, Color.WHITE, ellipsizeEnd = true, includePad = true).apply {
            gravity = Gravity.CENTER
        }
        val detail = context.singleLineText(DETAIL_TEXT_SP, GRAY_MUTED, includePad = true).apply {
            gravity = Gravity.CENTER
        }
        // 短底杠紧跟在主名字下面，和分组标签下那条一样；没有光标的格子也留着位置，光标挪动时行不跳
        val cursorBar = ChannelDrawer.cursorBar(context, context.dp(BAR_TOP_MARGIN_DP))
        val cellRoot = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            clipChildren = false
            isClickable = true
            isFocusable = false
            setPadding(
                context.dp(CELL_H_PADDING_DP),
                context.dp(CELL_VERTICAL_PADDING_DP),
                context.dp(CELL_H_PADDING_DP),
                context.dp(CELL_VERTICAL_PADDING_DP),
            )
            if (!isTvDevice) background = context.getDrawable(R.drawable.channel_bg)
            attachTouchPressScale(0.95f)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            addView(label, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(
                detail,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, detailHeight).apply {
                    topMargin = context.dp(DETAIL_TOP_MARGIN_DP)
                },
            )
            addView(cursorBar)
        }
        return OptionCell(cellRoot, label, detail, cursorBar)
    }

    /**
     * 「检查更新」命令项：两段文字在同一行内垂直居中对齐，左右两端在 onMeasure 同步对齐上方三列外缘，
     * 短底杠在 onLayout 水平居中到「检查更新」正下方——消除首帧跳动与双 LayoutChangeListener/post。
     */
    private fun createUpdateCell(): OptionCell {
        val label = context.singleLineText(actionLabelSp(), Color.WHITE, ellipsizeEnd = true, includePad = true).apply {
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
        }
        val detail = context.singleLineText(actionDetailSp(), GRAY_MUTED, ellipsizeEnd = true, includePad = true).apply {
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
        }
        val contentRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(label, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(
                detail,
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginStart = context.dp(UPDATE_GAP_DP)
                },
            )
        }
        val cursorBar = ChannelDrawer.cursorBar(context, context.dp(BAR_TOP_MARGIN_DP))
        val vPad = context.dp(UPDATE_VERTICAL_PADDING_DP)
        val minHPad = context.dp(CELL_H_PADDING_DP)
        val cellRoot = object : LinearLayout(context) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val width = MeasureSpec.getSize(widthMeasureSpec)
                if (MeasureSpec.getMode(widthMeasureSpec) != MeasureSpec.UNSPECIFIED && width > 0) {
                    val colWidth = width / COLUMNS_PER_ROW.toFloat()
                    measurePaint.textSize = TypedValue.applyDimension(
                        TypedValue.COMPLEX_UNIT_SP,
                        mainTextSp,
                        context.resources.displayMetrics,
                    )
                    val inset = ((colWidth - measurePaint.measureText("关闭")) / 2f)
                        .toInt()
                        .coerceAtLeast(minHPad)
                    if (paddingLeft != inset || paddingRight != inset) {
                        setPadding(inset, vPad, inset, vPad)
                    }
                }
                super.onMeasure(widthMeasureSpec, heightMeasureSpec)
            }

            override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
                super.onLayout(changed, l, t, r, b)
                val barW = cursorBar.measuredWidth
                val labelW = label.measuredWidth
                if (barW > 0 && labelW > 0) {
                    val barLeft = contentRow.left + label.left + ((labelW - barW) / 2).coerceAtLeast(0)
                    if (cursorBar.left != barLeft) {
                        cursorBar.layout(barLeft, cursorBar.top, barLeft + barW, cursorBar.bottom)
                    }
                }
            }
        }.apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.START
            clipChildren = false
            isClickable = true
            isFocusable = false
            if (!isTvDevice) background = context.getDrawable(R.drawable.channel_bg)
            attachTouchPressScale(0.95f)
            setPadding(minHPad, vPad, minHPad, vPad)
            addView(
                contentRow,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
            )
            addView(cursorBar)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        return OptionCell(cellRoot, label, detail, cursorBar, action = true)
    }

    /** 设置页最底部的版本号：直接使用编译期 [BuildConfig.VERSION_NAME]，避免主线程 PackageManager IPC */
    private fun createVersionFooter(): TextView =
        context.singleLineText(VERSION_TEXT_SP, VERSION_TEXT_COLOR, includePad = true).apply {
            text = "${context.getString(R.string.app_name)} ${BuildConfig.VERSION_NAME}"
            gravity = Gravity.CENTER
            setPadding(context.dp(12), context.dp(8), context.dp(12), context.dp(6))
        }

    private fun postScrollToFocused() {
        scrollView.post { scrollToFocused() }
    }

    /** 选中格完整可见就不动；被挡住时把它滚到视口正中 */
    private fun scrollToFocused() {
        if (!isVisible || cursorOnTab) return
        val cell = cells.getOrNull(focusedIndex) ?: return
        val viewportH = scrollView.height
        val cellH = cell.root.height
        if (viewportH <= 0 || cellH <= 0) return
        val top = topInContent(cell.root)
        val bottom = top + cellH
        val scrollY = scrollView.scrollY
        if (top >= scrollY && bottom <= scrollY + viewportH) return
        val target = top - (viewportH - cellH) / 2
        val maxScroll = (content.height - viewportH).coerceAtLeast(0)
        scrollView.smoothScrollTo(0, target.coerceIn(0, maxScroll))
    }

    /** 选项格藏在横向行里，top 是相对父容器的，要一路加到 content 才能和滚动位置比 */
    private fun topInContent(view: View): Int {
        var top = 0
        var current: View = view
        while (current !== content) {
            top += current.top
            current = current.parent as? View ?: break
        }
        return top
    }

    /**
     * 设置页电视端浮游焦点胶囊：单视图 Canvas 绘制，跨行/跨列平滑插值位置、尺寸与 ARGB 色彩，
     * 既保证 1/3 列宽与整行「检查更新」切换时圆角零变形，又全程零 requestLayout。
     */
    private class FocusPillView(
        context: Context,
        private val cornerRadiusPx: Float,
        private val strokeWidthPx: Float,
    ) : View(context) {
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = strokeWidthPx
        }
        private val drawRect = RectF()
        private var curLeft = 0f
        private var curTop = 0f
        private var curRight = 0f
        private var curBottom = 0f
        private var curFill = Color.TRANSPARENT
        private var curStroke = Color.TRANSPARENT
        private var positioned = false
        private var pillVisible = false
        private var visibilityAlpha = 0f
        private var visibilityScale = FOCUS_HIDDEN_SCALE
        private var pulseScale = 1f
        private var moveAnimator: ValueAnimator? = null
        private var visibilityAnimator: ValueAnimator? = null
        private var pulseAnimator: ValueAnimator? = null

        val isPillVisible: Boolean get() = pillVisible
        val isMoving: Boolean get() = moveAnimator?.isRunning == true

        fun moveTo(target: RectF, fillColor: Int, strokeColor: Int, animate: Boolean) {
            moveAnimator?.cancel()
            if (!positioned || !animate || width <= 0) {
                curLeft = target.left
                curTop = target.top
                curRight = target.right
                curBottom = target.bottom
                curFill = fillColor
                curStroke = strokeColor
                positioned = true
                invalidate()
                return
            }
            val l0 = curLeft
            val t0 = curTop
            val r0 = curRight
            val b0 = curBottom
            val f0 = curFill
            val s0 = curStroke
            val dl = target.left - l0
            val dt = target.top - t0
            val dr = target.right - r0
            val db = target.bottom - b0
            if (dl == 0f && dt == 0f && dr == 0f && db == 0f && f0 == fillColor && s0 == strokeColor) return
            moveAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = FOCUS_GLIDE_MS
                interpolator = Motion.FLUID_SPRING
                addUpdateListener { anim ->
                    val f = anim.animatedFraction
                    curLeft = l0 + dl * f
                    curTop = t0 + dt * f
                    curRight = r0 + dr * f
                    curBottom = b0 + db * f
                    val cf = f.coerceIn(0f, 1f)
                    curFill = blendArgb(f0, fillColor, cf)
                    curStroke = blendArgb(s0, strokeColor, cf)
                    invalidate()
                }
                start()
            }
        }

        fun setPillVisible(visible: Boolean, animate: Boolean) {
            if (pillVisible == visible && visibilityAnimator?.isRunning != true) return
            pillVisible = visible
            visibilityAnimator?.cancel()
            val targetAlpha = if (visible) 1f else 0f
            val targetScale = if (visible) 1f else FOCUS_HIDDEN_SCALE
            if (!animate) {
                visibilityAlpha = targetAlpha
                visibilityScale = targetScale
                invalidate()
                return
            }
            val a0 = visibilityAlpha
            val s0 = visibilityScale
            visibilityAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = Motion.INDICATOR_FADE_MS
                interpolator = Motion.FLUID_OUT
                addUpdateListener { anim ->
                    val f = anim.animatedFraction
                    visibilityAlpha = a0 + (targetAlpha - a0) * f
                    visibilityScale = s0 + (targetScale - s0) * f
                    invalidate()
                }
                start()
            }
        }

        fun pulseConfirm() {
            if (!positioned || !pillVisible) return
            pulseAnimator?.cancel()
            pulseAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = FOCUS_CONFIRM_PULSE_MS
                interpolator = Motion.FLUID_IN_OUT
                addUpdateListener { anim ->
                    val f = anim.animatedFraction
                    pulseScale = when {
                        f < 0.35f -> 1f - 0.028f * (f / 0.35f)
                        f < 0.72f -> 0.972f + 0.044f * ((f - 0.35f) / 0.37f)
                        else -> 1.016f - 0.016f * ((f - 0.72f) / 0.28f)
                    }
                    invalidate()
                }
                start()
            }
        }

        fun reset() {
            cancelAnimations()
            positioned = false
            pillVisible = false
            visibilityAlpha = 0f
            visibilityScale = FOCUS_HIDDEN_SCALE
            pulseScale = 1f
            translationX = 0f
            translationY = 0f
            invalidate()
        }

        fun cancelAnimations() {
            animate().cancel()
            moveAnimator?.cancel()
            moveAnimator = null
            visibilityAnimator?.cancel()
            visibilityAnimator = null
            pulseAnimator?.cancel()
            pulseAnimator = null
        }

        override fun onDetachedFromWindow() {
            cancelAnimations()
            super.onDetachedFromWindow()
        }

        override fun onDraw(canvas: Canvas) {
            if (!positioned || visibilityAlpha <= 0.01f) return
            val w = curRight - curLeft
            val h = curBottom - curTop
            if (w <= 0f || h <= 0f) return
            val scale = visibilityScale * pulseScale
            val cx = (curLeft + curRight) / 2f
            val cy = (curTop + curBottom) / 2f
            val halfW = (w * scale) / 2f
            val halfH = (h * scale) / 2f
            val halfStroke = strokeWidthPx / 2f
            drawRect.set(
                cx - halfW + halfStroke,
                cy - halfH + halfStroke,
                cx + halfW - halfStroke,
                cy + halfH - halfStroke,
            )
            fillPaint.color = scaleAlpha(curFill, visibilityAlpha)
            canvas.drawRoundRect(drawRect, cornerRadiusPx, cornerRadiusPx, fillPaint)
            strokePaint.color = scaleAlpha(curStroke, visibilityAlpha)
            canvas.drawRoundRect(drawRect, cornerRadiusPx, cornerRadiusPx, strokePaint)
        }
    }

    companion object {
        private const val FOCUS_GLIDE_MS = 200L
        private const val FOCUS_CONFIRM_PULSE_MS = 180L
        private const val FOCUS_HIDDEN_SCALE = 0.96f

        private fun blendArgb(from: Int, to: Int, fraction: Float): Int {
            val a = (Color.alpha(from) + (Color.alpha(to) - Color.alpha(from)) * fraction).roundToInt()
            val r = (Color.red(from) + (Color.red(to) - Color.red(from)) * fraction).roundToInt()
            val g = (Color.green(from) + (Color.green(to) - Color.green(from)) * fraction).roundToInt()
            val b = (Color.blue(from) + (Color.blue(to) - Color.blue(from)) * fraction).roundToInt()
            return Color.argb(a, r, g, b)
        }

        private fun scaleAlpha(color: Int, factor: Float): Int =
            Color.argb(
                (Color.alpha(color) * factor).roundToInt().coerceIn(0, 255),
                Color.red(color),
                Color.green(color),
                Color.blue(color),
            )
        private const val EDGE_FADE_DP = 18
        private const val COLUMNS_PER_ROW = 3
        private const val OPTION_TEXT_SP = 18f
        private const val COMPACT_OPTION_TEXT_SP = 14f
        private const val UPDATE_OPTION_TEXT_SP = 16f
        private const val UPDATE_COMPACT_TEXT_SP = 14f
        private const val UPDATE_DETAIL_TEXT_SP = 12f
        private const val UPDATE_COMPACT_DETAIL_TEXT_SP = 11f
        private const val UPDATE_VERTICAL_PADDING_DP = 11
        private const val UPDATE_GAP_DP = 12
        private const val COMPACT_COLUMN_WIDTH_DP = 84
        private const val DETAIL_TEXT_SP = 11f
        private const val CELL_H_PADDING_DP = 4
        private const val CELL_VERTICAL_PADDING_DP = 9
        private const val CELL_DETAIL_VERTICAL_PADDING_DP = 7
        private const val BAR_TOP_MARGIN_DP = 4
        private const val DETAIL_ROW_HEIGHT_DP = 15
        private const val DETAIL_TOP_MARGIN_DP = 2
        private const val FOCUS_BG_RADIUS_DP = 10
        private const val FOCUS_BG = 0x24FFFFFF
        private const val FOCUS_STROKE = 0x59FFFFFF
        private const val FOCUS_ACTIVE_BG = 0x26FF4D4F
        private const val FOCUS_ACTIVE_STROKE = 0x73FF4D4F
        private const val DETAIL_FOCUSED_COLOR = 0xFFD9D9D9.toInt()
        private const val BOUNDARY_BUMP_DP = 5
        private const val BOUNDARY_OUT_MS = 65L
        private const val BOUNDARY_BACK_MS = 150L
        private const val FIRST_SECTION_TOP_PADDING_DP = 6
        private const val SECTION_TOP_PADDING_DP = 12
        private const val SECTION_BOTTOM_PADDING_DP = 4
        private const val CONTENT_H_PADDING_DP = 4
        private const val CONTENT_TOP_PADDING_DP = 4
        private const val CONTENT_BOTTOM_PADDING_DP = 8
        private const val ROOT_BOTTOM_PADDING_DP = 8
        private const val VERSION_TEXT_SP = 13f
        private const val VERSION_TEXT_COLOR = 0xFF8A8A8A.toInt()

        private val DECODER_OPTIONS = listOf(
            DecoderMode.AUTO to "自动",
            DecoderMode.HARDWARE to "硬解",
            DecoderMode.SOFTWARE to "软解",
        )

        private val ASPECT_OPTIONS = listOf(
            AspectMode.FIT to "适应",
            AspectMode.STRETCH to "拉伸",
            AspectMode.CROP to "铺满",
        )

        private val CLOCK_OPTIONS = listOf(
            ClockMode.HIDDEN to "关闭",
            ClockMode.ALWAYS to "显示",
        )

        private val AUTO_START_OPTIONS = listOf(
            AutoStartMode.OFF to "关闭",
            AutoStartMode.ON to "开启",
        )

        /** 按清晰度从高到低排序：8K / 4K → 蓝光 1080P → 超清 720P → 高清 540P → 标清 */
        fun sortQualitiesDescending(list: List<YspClient.Definition>): List<YspClient.Definition> =
            list.sortedByDescending { qualityRank(it) }

        private fun qualityRank(def: YspClient.Definition): Int {
            val name = def.name
            if (name.contains("8K", ignoreCase = true)) return 4320
            if (name.contains("4K", ignoreCase = true)) return 2160
            val pixels = parseVerticalPixels(name)
            if (pixels > 0) return pixels
            return when {
                name.contains("蓝光") -> 1080
                name.contains("超清") -> 720
                name.contains("高清") -> 540
                name.contains("标清") -> 360
                else -> 0
            }
        }

        /** 零正则解析清晰度名中的 3~4 位纵向像素数（如 `1080P` / `540 p`） */
        private fun parseVerticalPixels(name: String): Int {
            for (i in 1 until name.length) {
                if (name[i] != 'p' && name[i] != 'P') continue
                var end = i
                while (end > 0 && name[end - 1].isWhitespace()) end--
                var start = end
                while (start > 0 && name[start - 1].isDigit()) start--
                if (end - start in 3..4) {
                    var value = 0
                    for (j in start until end) value = value * 10 + (name[j] - '0')
                    return value
                }
            }
            return 0
        }
    }
}
