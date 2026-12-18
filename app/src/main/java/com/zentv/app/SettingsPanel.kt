package com.zentv.app

import android.content.Context
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.zentv.app.data.AspectMode
import com.zentv.app.data.AutoStartMode
import com.zentv.app.data.ClockMode
import com.zentv.app.data.DecoderMode
import com.zentv.app.data.YspClient

/** 设置页里的一项 */
internal sealed interface SettingsEntry {
    val key: String

    data class Quality(val definition: YspClient.Definition) : SettingsEntry {
        override val key: String get() = "quality:${definition.fn}"
    }

    data class Decoder(val mode: DecoderMode, val label: String) : SettingsEntry {
        override val key: String get() = "decoder:${mode.name}"
    }

    data class Aspect(val mode: AspectMode, val label: String) : SettingsEntry {
        override val key: String get() = "aspect:${mode.name}"
    }

    data class Clock(val mode: ClockMode, val label: String) : SettingsEntry {
        override val key: String get() = "clock:${mode.name}"
    }

    data class AutoStart(val mode: AutoStartMode, val label: String) : SettingsEntry {
        override val key: String get() = "autostart:${mode.name}"
    }

    /** 命令项：按确定执行，不参与「生效中」的红字和两次确定关闭的规则 */
    data object Update : SettingsEntry {
        override val key: String get() = "update"
    }
}

/**
 * 设置页：分组标题 + 一行三项的选项格，整页可滚动。
 *
 * 上下键在行之间移动，左右键在同一行里移动；到行头/行尾就停住，不循环也不切分组。
 * 确定键分两下：第一下让光标停着的选项生效并保存，页面留着；
 * 再按一次同一个选项才收起侧边栏、回到全屏播放。
 * 最后一组「版本更新」是一条命令项：名字占第一列、状态占后两列，两段文字同一行同高，字号比选项小一档。
 * 画质不在光标上即时生效：从画质往下走到「解码方式」会经过其他画质档位，
 * 半路改掉画质长辈很难察觉。画质的主名字和分辨率分两行，三列并排；
 * 字号按面板宽度统一选一档，不逐项变化。
 * 光标靠主名字下面那条红色短底杠认（和频道分组标签下是同一条）：
 * 生效中的选项和光标停着的都是红字，只差粗细分不清。
 *
 * 刚进设置页时光标停在顶上的「设置」标签上（红字加粗，杠在标签下面）：
 * 按往下才进选项格，回到上次停着的那一格（第一次是生效中的画质）；第一行再往上回到标签。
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
        // 版本号离底边留一点，别贴着面板边缘
        setPadding(0, 0, 0, context.dp(ROOT_BOTTOM_PADDING_DP))
        addView(
            scrollView,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f,
            ),
        )
    }

    private val cells = ArrayList<OptionCell>()
    private val cellPool = ArrayList<OptionCell>()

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
    private val showAutoStart: Boolean = context.isTv()
    private var activeKeys: Set<String> = emptySet()
    private var focusedKey: String? = null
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
        createVersionFooter()?.let { footer ->
            root.addView(
                footer,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ),
            )
        }
        scrollView.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            if (isVisible) scrollToFocused()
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
            if (currentFn == current) return
            currentFn = current
            activeKeys = computeActiveKeys()
            if (isVisible) updateCellStates()
            return
        }
        qualities = sorted
        currentFn = current
        rebuild()
        dirty = true
        if (isVisible) render()
    }

    /** 页面确认后的解码方式，只改选中颜色，不重建列表 */
    fun setDecoderMode(mode: DecoderMode) {
        if (decoderMode == mode) return
        decoderMode = mode
        activeKeys = computeActiveKeys()
        if (isVisible) updateCellStates()
    }

    /** 页面确认后的画面比例，同样只改选中颜色 */
    fun setAspectMode(mode: AspectMode) {
        if (aspectMode == mode) return
        aspectMode = mode
        activeKeys = computeActiveKeys()
        if (isVisible) updateCellStates()
    }

    /** 页面确认后的时间显示，同样只改选中颜色 */
    fun setClockMode(mode: ClockMode) {
        if (clockMode == mode) return
        clockMode = mode
        activeKeys = computeActiveKeys()
        if (isVisible) updateCellStates()
    }

    /** 电视端开机自启开关状态，只改选中颜色 */
    fun setAutoStartMode(mode: AutoStartMode) {
        if (autoStartMode == mode) return
        autoStartMode = mode
        activeKeys = computeActiveKeys()
        if (isVisible) updateCellStates()
    }

    /** 「版本更新」下面的状态行；有新版本或正在下载时整格标红 */
    fun setUpdateState(detail: String, highlight: Boolean) {
        if (updateDetail == detail && updateHighlight == highlight) return
        updateDetail = detail
        updateHighlight = highlight
        activeKeys = computeActiveKeys()
        if (!isVisible) return
        applyUpdateDetailToCell()
        updateCellStates()
    }

    /** 状态行在面板不可见时也会变（预建之后、打开之前查到新版本），打开时要补上 */
    private fun applyUpdateDetailToCell() {
        val index = entries.indexOfFirst { it.key == SettingsEntry.Update.key }
        val cell = cells.getOrNull(index) ?: return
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
        val cell = cells.getOrNull(focusedIndex) ?: return
        val target = cell.root
        target.animate().cancel()
        target.animate()
            .translationX(dx)
            .translationY(dy)
            .setDuration(BOUNDARY_OUT_MS)
            .setInterpolator(Motion.FLUID_OUT)
            .withEndAction {
                target.animate()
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
        focusedKey = entry.key
        // 「检查更新」是命令，不是选项：按一下执行，页面留着；再按一下还是执行，不收起侧边栏
        if (entry is SettingsEntry.Update) {
            root.hapticConfirm()
            updateCellStates()
            onSelected(entry)
            return
        }
        if (entry.key in activeKeys) {
            onClose()
            return
        }
        markActive(entry)
        root.hapticConfirm()
        updateCellStates()
        onSelected(entry)
    }

    private fun setFocus(index: Int) {
        if (index == focusedIndex && !cursorOnTab) return
        focusedIndex = index
        focusedKey = entries[index].key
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
        val qualityEntries = qualities.map { SettingsEntry.Quality(it) }
        val decoderEntries = DECODER_OPTIONS.map { (mode, label) -> SettingsEntry.Decoder(mode, label) }
        val aspectEntries = ASPECT_OPTIONS.map { (mode, label) -> SettingsEntry.Aspect(mode, label) }
        val clockEntries = CLOCK_OPTIONS.map { (mode, label) -> SettingsEntry.Clock(mode, label) }
        val autoStartEntries = AUTO_START_OPTIONS.map { (mode, label) -> SettingsEntry.AutoStart(mode, label) }
        sections = buildList {
            add(
                Section(
                    "画质",
                    qualityEntries,
                    emptyText = if (qualityEntries.isEmpty()) "暂时没有可选的画质" else null,
                ),
            )
            add(Section("解码方式", decoderEntries))
            add(Section("画面比例", aspectEntries))
            add(Section("时间显示", clockEntries))
            if (showAutoStart) {
                add(Section("开机自启", autoStartEntries))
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
        activeKeys = computeActiveKeys()

        // 解码方式/画面比例/时间显示三组固定有选项，entries 至少 8 项，不会为空
        var index = -1
        for (key in listOfNotNull(
            focusedKey,
            qualityActiveKey(),
            decoderActiveKey(),
            aspectActiveKey(),
            clockActiveKey(),
        )) {
            val found = entries.indexOfFirst { it.key == key }
            if (found >= 0) {
                index = found
                break
            }
        }
        if (index < 0) index = 0
        focusedIndex = index
        focusedKey = entries[index].key
    }

    private fun markActive(entry: SettingsEntry) {
        when (entry) {
            is SettingsEntry.Quality -> currentFn = entry.definition.fn
            is SettingsEntry.Decoder -> Unit
            is SettingsEntry.Aspect -> Unit
            is SettingsEntry.Clock -> Unit
            is SettingsEntry.AutoStart -> Unit
            is SettingsEntry.Update -> Unit
        }
        activeKeys = computeActiveKeys()
    }

    private fun qualityActiveKey(): String? =
        qualities.firstOrNull { it.fn == currentFn }?.let { SettingsEntry.Quality(it).key }

    private fun decoderActiveKey(): String = "decoder:${decoderMode.name}"

    private fun aspectActiveKey(): String = "aspect:${aspectMode.name}"

    private fun clockActiveKey(): String = "clock:${clockMode.name}"

    private fun autoStartActiveKey(): String = "autostart:${autoStartMode.name}"

    private fun computeActiveKeys(): Set<String> = buildSet {
        qualityActiveKey()?.let { add(it) }
        add(decoderActiveKey())
        add(aspectActiveKey())
        add(clockActiveKey())
        if (showAutoStart) add(autoStartActiveKey())
        if (updateHighlight) add(SettingsEntry.Update.key)
    }

    private fun render() {
        dirty = false
        recycleCells()
        content.removeAllViews()
        var index = 0
        for ((sectionIndex, section) in sections.withIndex()) {
            content.addView(createSectionHeader(section.title, isFirst = sectionIndex == 0))
            if (section.entries.isEmpty()) {
                section.emptyText?.let { content.addView(createSectionTip(it)) }
                continue
            }
            var start = 0
            val columns = columnsOf(section)
            while (start < section.entries.size) {
                val end = minOf(start + columns, section.entries.size)
                val rowHasDetail = (start until end).any { subLabelOf(section.entries[it]).isNotEmpty() }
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
                        // 命令项：名字占第一列、状态占后两列，横向排列，不走选项格那一套
                        cell = createUpdateCell()
                        cell.label.text = mainLabelOf(entry)
                        cell.detail.text = updateDetail
                        cell.detail.visibility = if (updateDetail.isEmpty()) View.GONE else View.VISIBLE
                    } else {
                        cell = obtainCell()
                        cell.label.text = mainLabelOf(entry)
                        val detail = subLabelOf(entry)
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
            // 光标停在标签上时选项格里没有光标，只剩生效中的红字
            val focused = index == nextIndex
            val active = entry.key in activeKeys
            // 生效中和光标停着都红，光标再加粗；画质的「1080P」跟着主名字一起变红。
            // 光标靠短底杠认：只在光标停着的那一格下面，生效中的没有。
            // 「检查更新」的状态行只在真有活可干时标红，光标停上去时保持灰色，免得两行红字挤在一起。
            val color = if (focused || active) BRAND_RED else Color.WHITE
            val detailColor = when {
                entry is SettingsEntry.Update -> if (active) BRAND_RED else GRAY_MUTED
                focused || active -> BRAND_RED
                else -> GRAY_MUTED
            }
            Motion.animateTextColor(cell.label, color, animate = animateCursor)
            Motion.animateTextColor(cell.detail, detailColor, animate = animateCursor)
            cell.label.setTypeface(null, if (focused) Typeface.BOLD else Typeface.NORMAL)
            val bar = cell.cursorBar
            bar.animate().cancel()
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
            } else {
                bar.translationX = 0f
                bar.scaleX = 1f
                bar.alpha = 1f
                bar.visibility = View.INVISIBLE
            }
        }
    }

    /** 画质名拆成主名字和分辨率：「高清 540P」→ 高清 / 540P，分辨率用小一号字放在下面 */
    private fun mainLabelOf(entry: SettingsEntry): CharSequence = when (entry) {
        is SettingsEntry.Quality -> qualityParts(entry.definition.name).first
        is SettingsEntry.Decoder -> entry.label
        is SettingsEntry.Aspect -> entry.label
        is SettingsEntry.Clock -> entry.label
        is SettingsEntry.AutoStart -> entry.label
        is SettingsEntry.Update -> "检查更新"
    }

    private fun subLabelOf(entry: SettingsEntry): String = when (entry) {
        is SettingsEntry.Quality -> qualityParts(entry.definition.name).second
        is SettingsEntry.Update -> updateDetail
        is SettingsEntry.Decoder,
        is SettingsEntry.Aspect,
        is SettingsEntry.Clock,
        is SettingsEntry.AutoStart,
        -> ""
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
        for (cell in cells) {
            cancelCellAnimations(cell)
        }
        for (cell in cellPool) {
            cancelCellAnimations(cell)
        }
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
        for (cell in cells) {
            cancelCellAnimations(cell)
            cell.root.setOnClickListener(null)
            // 格子还挂在上一轮的横向行里，不摘下来下次 addView 会报「已经有父容器」
            (cell.root.parent as? ViewGroup)?.removeView(cell.root)
            // 命令项是另一套横向布局，不能回收到普通选项格的池子里
            if (!cell.action) cellPool.add(cell)
        }
        cells.clear()
    }

    private fun obtainCell(): OptionCell {
        val cell = if (cellPool.isNotEmpty()) {
            cellPool.removeAt(cellPool.lastIndex)
        } else {
            createCell()
        }
        return cell
    }

    private fun createCell(): OptionCell {
        // 分辨率小字用固定行高跟其他格子对齐；系统字号放大时行高也跟着长，不然文字会被裁掉
        val detailHeight = (context.dp(DETAIL_ROW_HEIGHT_DP) * context.resources.configuration.fontScale)
            .toInt()
            .coerceAtLeast(context.dp(DETAIL_ROW_HEIGHT_DP))
        val label = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, mainTextSp)
            setTextColor(Color.WHITE)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            gravity = Gravity.CENTER
        }
        val detail = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, DETAIL_TEXT_SP)
            setTextColor(GRAY_MUTED)
            maxLines = 1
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
            background = context.resources.getDrawable(R.drawable.channel_bg, context.theme)
            attachTouchPressScale(0.95f)
            layoutParams = LinearLayout.LayoutParams(
                0,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                1f,
            )
            addView(
                label,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ),
            )
            addView(
                detail,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    detailHeight,
                ).apply { topMargin = context.dp(DETAIL_TOP_MARGIN_DP) },
            )
            addView(cursorBar)
        }
        return OptionCell(cellRoot, label, detail, cursorBar)
    }

    /**
     * 「检查更新」命令项：左右两端与上方三列选项的文字外缘对齐——
     * 「检查更新」左对齐到第一列文字左缘，状态文字右对齐到第三列文字右缘。
     * 两段文字在同一行里垂直居中对齐；光标短杠放在「检查更新」正下方。
     */
    private fun createUpdateCell(): OptionCell {
        val label = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, actionLabelSp())
            setTextColor(Color.WHITE)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
        }
        val detail = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, actionDetailSp())
            setTextColor(GRAY_MUTED)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
        }
        val contentRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(
                label,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ),
            )
            addView(
                detail,
                LinearLayout.LayoutParams(
                    0,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    1f,
                ).apply { marginStart = context.dp(UPDATE_GAP_DP) },
            )
        }
        // 短杠和其他选项用的是同一条（尺寸和颜色只在 ChannelDrawer 里定），放在名字那一行的下面
        val cursorBar = ChannelDrawer.cursorBar(context, context.dp(BAR_TOP_MARGIN_DP))
        val vPad = context.dp(UPDATE_VERTICAL_PADDING_DP)
        val minHPad = context.dp(CELL_H_PADDING_DP)
        val cellRoot = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.START
            clipChildren = false
            isClickable = true
            isFocusable = false
            background = context.resources.getDrawable(R.drawable.channel_bg, context.theme)
            attachTouchPressScale(0.95f)
            setPadding(minHPad, vPad, minHPad, vPad)
            addView(
                contentRow,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ),
            )
            addView(cursorBar)
            layoutParams = LinearLayout.LayoutParams(
                0,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                1f,
            )
        }
        // 算出上方三列里 2 字选项（「关闭」「铺满」）离行边缘的距离，让左右两端跟上面对齐成一列
        cellRoot.addOnLayoutChangeListener { _, left, _, right, _, _, _, _, _ ->
            val width = right - left
            if (width <= 0) return@addOnLayoutChangeListener
            val colWidth = width / COLUMNS_PER_ROW.toFloat()
            measurePaint.textSize = TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_SP,
                mainTextSp,
                context.resources.displayMetrics,
            )
            val inset = ((colWidth - measurePaint.measureText("关闭")) / 2f)
                .toInt()
                .coerceAtLeast(minHPad)
            if (cellRoot.paddingLeft != inset || cellRoot.paddingRight != inset) {
                // 不能在 layout 回调里同步 setPadding：子视图已按旧 padding 摆完，
                // 同步改 padding 只会裁切绘制区域、requestLayout 会被当前 layout 周期吃掉
                cellRoot.post { cellRoot.setPadding(inset, vPad, inset, vPad) }
            }
        }
        // 短杠本来会落在最左边；等名字量出宽度后把它挪到名字正下方（用 barParams.width 避免首轮 layout 读到 0，post 避免同步改 LayoutParams 被吞）
        label.addOnLayoutChangeListener { _, left, _, right, _, _, _, _, _ ->
            val labelWidth = right - left
            val barParams = cursorBar.layoutParams as? LinearLayout.LayoutParams
                ?: return@addOnLayoutChangeListener
            val barWidth = barParams.width.takeIf { it > 0 } ?: cursorBar.width
            val margin = ((labelWidth - barWidth) / 2).coerceAtLeast(0)
            if (barParams.leftMargin != margin) {
                cursorBar.post {
                    val lp = cursorBar.layoutParams as? LinearLayout.LayoutParams ?: return@post
                    if (lp.leftMargin != margin) {
                        lp.leftMargin = margin
                        cursorBar.layoutParams = lp
                    }
                }
            }
        }
        return OptionCell(cellRoot, label, detail, cursorBar, action = true)
    }

    private fun createSectionHeader(title: String, isFirst: Boolean): TextView =
        TextView(context).apply {
            text = title
            setTextSize(TypedValue.COMPLEX_UNIT_SP, SECTION_TEXT_SP)
            setTextColor(SECTION_TITLE_COLOR)
            letterSpacing = 0.04f
            maxLines = 1
            setPadding(
                context.dp(CELL_H_PADDING_DP),
                context.dp(if (isFirst) FIRST_SECTION_TOP_PADDING_DP else SECTION_TOP_PADDING_DP),
                context.dp(CELL_H_PADDING_DP),
                context.dp(SECTION_BOTTOM_PADDING_DP),
            )
        }

    private fun createSectionTip(text: String): TextView =
        TextView(context).apply {
            this.text = text
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setTextColor(GRAY_MUTED)
            maxLines = 1
            setPadding(
                context.dp(CELL_H_PADDING_DP),
                context.dp(8),
                context.dp(CELL_H_PADDING_DP),
                context.dp(14),
            )
        }

    /**
     * 设置页最底部的版本号：老人报问题第一句就得问版本，电视上不好查，
     * 固定放在这里，不跟着列表滚动。
     *
     * 必须用页面自己的 Context 读：cKey 的 IdentityContext 会把包名报成服务方的，
     * 拿它查会读到别人的版本。
     */
    private fun createVersionFooter(): TextView? {
        val version = appVersionName() ?: return null
        return TextView(context).apply {
            text = "${context.getString(R.string.app_name)} $version"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, VERSION_TEXT_SP)
            setTextColor(VERSION_TEXT_COLOR)
            gravity = Gravity.CENTER
            maxLines = 1
            setPadding(context.dp(12), context.dp(8), context.dp(12), context.dp(6))
        }
    }

    @Suppress("DEPRECATION")
    private fun appVersionName(): String? =
        runCatching {
            context.packageManager.getPackageInfo(context.packageName, 0).versionName
        }.getOrNull()?.takeIf { it.isNotBlank() }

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

    private companion object {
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
        private const val SECTION_TEXT_SP = 13f
        private const val CELL_H_PADDING_DP = 4
        private const val CELL_VERTICAL_PADDING_DP = 11
        private const val CELL_DETAIL_VERTICAL_PADDING_DP = 9
        private const val BAR_TOP_MARGIN_DP = 4
        private const val DETAIL_ROW_HEIGHT_DP = 15
        private const val DETAIL_TOP_MARGIN_DP = 2
        private const val BOUNDARY_BUMP_DP = 5
        private const val BOUNDARY_OUT_MS = 65L
        private const val BOUNDARY_BACK_MS = 150L
        private const val FIRST_SECTION_TOP_PADDING_DP = 6
        private const val SECTION_TOP_PADDING_DP = 16
        private const val SECTION_BOTTOM_PADDING_DP = 4
        private const val CONTENT_H_PADDING_DP = 4
        private const val CONTENT_TOP_PADDING_DP = 4
        private const val CONTENT_BOTTOM_PADDING_DP = 14
        private const val ROOT_BOTTOM_PADDING_DP = 8
        private const val VERSION_TEXT_SP = 12f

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

        // 严格四色体系：纯黑 #000000、品牌红 #FF4D4F、纯白 #FFFFFF、中性灰
        private const val BRAND_RED = 0xFFFF4D4F.toInt()
        private const val GRAY_MUTED = 0xFF9A9A9A.toInt()
        private const val SECTION_TITLE_COLOR = 0xFF8C8C8C.toInt()
        private const val VERSION_TEXT_COLOR = 0xFF666666.toInt()

        private val PIXEL_REGEX = Regex("(\\d{3,4})\\s*[pP]")

        /** 按清晰度从高到低排序：8K / 4K → 蓝光 1080P → 超清 720P → 高清 540P → 标清 */
        fun sortQualitiesDescending(list: List<YspClient.Definition>): List<YspClient.Definition> =
            list.sortedByDescending { qualityRank(it) }

        private fun qualityRank(def: YspClient.Definition): Int {
            val upper = def.name.uppercase()
            if (upper.contains("8K")) return 4320
            if (upper.contains("4K")) return 2160
            PIXEL_REGEX.find(upper)?.groupValues?.getOrNull(1)?.toIntOrNull()?.let { return it }
            return when {
                def.name.contains("蓝光") -> 1080
                def.name.contains("超清") -> 720
                def.name.contains("高清") -> 540
                def.name.contains("标清") -> 360
                else -> 0
            }
        }
    }
}
