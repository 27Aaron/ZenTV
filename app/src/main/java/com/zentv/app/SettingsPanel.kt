package com.zentv.app

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.text.Layout
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import kotlin.math.ceil
import kotlin.math.roundToInt
import com.zentv.app.data.AspectMode
import com.zentv.app.data.AutoStartMode
import com.zentv.app.data.ClockMode
import com.zentv.app.data.DecoderMode
import com.zentv.app.data.NetSpeedMode
import com.zentv.app.data.ThemeMode
import com.zentv.app.data.YspClient

/** 设置页里的一项（去掉 data 修饰符，避免 -keep 规则强留 ~35 个合成方法） */
internal sealed interface SettingsEntry {
    class Quality(
        val definition: YspClient.Definition,
        val title: String,
    ) : SettingsEntry

    class Decoder(val mode: DecoderMode, val label: String) : SettingsEntry

    class Aspect(val mode: AspectMode, val label: String) : SettingsEntry

    class Theme(val mode: ThemeMode, val label: String) : SettingsEntry

    class Clock(val mode: ClockMode, val label: String) : SettingsEntry

    class NetSpeed(val mode: NetSpeedMode, val label: String) : SettingsEntry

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
 * 最后一组「版本更新」是一条命令项：左侧「检查更新」、右侧状态文案，两段文字同一行垂直居中，字号比选项小一档。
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
        val icon: KubaiIconSpec,
        val entries: List<SettingsEntry>,
        val emptyText: String? = null,
    )

    private class SectionHeader(
        val root: LinearLayout,
        val icon: KubaiIconView,
        val label: TextView,
    )

    private class OptionCell(
        val root: LinearLayout,
        val label: TextView,
        /** 仅「检查更新」整行命令项带右侧状态文案，常规选项格单行展示不建多余 TextView */
        val detail: TextView? = null,
        val action: Boolean = false,
    )

    private val isTvDevice = context.isTv()
    private val measurePaint = Paint()
    private val edgeFade = EdgeFadeHelper(context.dp(Spacing.SETTINGS_EDGE_FADE))
    /** TV 端浮游圆角胶囊焦点框：统一中性透白样式，跨格平滑滑行，按确定轻弹确认脉冲，零 requestLayout */
    private val tvFocusPill: FocusPillView? = if (isTvDevice) {
        FocusPillView(
            context,
            cornerRadiusPx = context.dp(TV_FOCUS_RADIUS_DP).toFloat(),
            strokeWidthPx = 1f,
        )
    } else {
        null
    }
    private val focusRectScratch = RectF()

    private val content = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.TOP
        clipChildren = false
        val hPad = context.dp(if (isTvDevice) Spacing.SETTINGS_CONTENT_H_PAD_TV else Spacing.S0)
        setPadding(
            hPad,
            context.dp(if (isTvDevice) Spacing.SETTINGS_CONTENT_TOP_TV else Spacing.SETTINGS_CONTENT_TOP_PHONE),
            hPad,
            context.dp(if (isTvDevice) Spacing.SETTINGS_CONTENT_BOTTOM_TV else Spacing.SETTINGS_CONTENT_BOTTOM_PHONE),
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
        addView(scrollView, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
    }

    private val cells = ArrayList<OptionCell>()
    private val cellPool = ArrayList<OptionCell>()
    private val rowHeaders = ArrayList<View?>()
    private val sectionHeaders = ArrayList<SectionHeader>()
    private val entrySectionIndices = ArrayList<Int>()
    private val tipViews = ArrayList<TextView>()
    private val rowContainers = ArrayList<View>()
    private var updateCell: OptionCell? = null
    private val versionFooter: TextView = createVersionFooter()

    private var sections: List<Section> = emptyList()
    private var entries: List<SettingsEntry> = emptyList()
    /** 每行的选项在 [entries] 里的下标区间，和屏幕上一行三项对齐 */
    private var rows: List<IntRange> = emptyList()
    private var qualities: List<YspClient.Definition> = emptyList()
    private var currentFn: String = ""
    private var decoderMode: DecoderMode = DecoderMode.AUTO
    private var aspectMode: AspectMode = AspectMode.FIT
    private var themeMode: ThemeMode = ThemeMode.AUTO
    private var clockMode: ClockMode = ClockMode.OVERLAY
    private var netSpeedMode: NetSpeedMode = NetSpeedMode.OFF
    private var autoStartMode: AutoStartMode = AutoStartMode.OFF
    private val showAutoStart: Boolean = isTvDevice
    private var focusedEntry: SettingsEntry? = null
    private var focusedIndex = 0

    /** 「版本更新」那格下面的一行状态：当前版本 / 正在检查 / 有新版本 / 下载进度 */
    private var updateDetail = ""
    private var updateHighlight = false

    /** 光标这会儿停在顶上的「设置」标签上，还没进选项格 */
    private var cursorOnTab = false
    private val mediumTypeface: Typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    private var isVisible = false
    private var dirty = true
    /** 电视端重绘后等下一次布局完成再对齐焦点分组，避免布局尚未测量完时按旧坐标算错滚动位置 */
    private var pendingTvScrollOnLayout = false
    private var mainTextSp = if (isTvDevice) TV_OPTION_TEXT_SP else PHONE_OPTION_TEXT_SP
    private var lastRootWidth = -1

    val view: View get() = root

    /** 光标是否停在顶上的「设置」标签上 */
    val isCursorOnTab: Boolean get() = cursorOnTab

    init {
        root.addView(
            versionFooter,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )
        // 仅电视端在视口尺寸变化或重绘待对齐时重算焦点滚动；
        // 手机端为自由触控滚动、无遥控焦点框，避免选项切换字重或更新文案触发 relayout 时把列表拽回顶部
        scrollView.addOnLayoutChangeListener { _, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom ->
            if (!isVisible || !isTvDevice) return@addOnLayoutChangeListener
            val sizeChanged = right - left != oldRight - oldLeft || bottom - top != oldBottom - oldTop
            if (sizeChanged || pendingTvScrollOnLayout) {
                pendingTvScrollOnLayout = false
                scrollToFocused(direction = 0, smooth = false)
            }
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
            val baseSp = if (isTvDevice) TV_OPTION_TEXT_SP else PHONE_OPTION_TEXT_SP
            val nextSp = if (width / COLUMNS_PER_ROW < context.dp(COMPACT_COLUMN_WIDTH_DP)) {
                COMPACT_OPTION_TEXT_SP
            } else {
                baseSp
            }
            if (nextSp != mainTextSp) {
                mainTextSp = nextSp
                for (cell in cells) {
                    cell.label.setTextSize(
                        TypedValue.COMPLEX_UNIT_SP,
                        if (cell.action) actionLabelSp() else mainTextSp,
                    )
                    if (cell.action) {
                        cell.detail?.setTextSize(TypedValue.COMPLEX_UNIT_SP, actionDetailSp())
                        syncUpdateCellMinHeight(cell)
                    } else {
                        cell.label.lockCjkSingleLineMinHeight(reserveBold = true)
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
        if (isVisible) render(scrollToFocus = isTvDevice)
    }

    fun setDecoderMode(mode: DecoderMode) = applySetting(decoderMode != mode) { decoderMode = mode }

    fun setAspectMode(mode: AspectMode) = applySetting(aspectMode != mode) { aspectMode = mode }

    fun setThemeMode(mode: ThemeMode) = applySetting(themeMode != mode) { themeMode = mode }

    fun setClockMode(mode: ClockMode) = applySetting(clockMode != mode) { clockMode = mode }

    fun setNetSpeedMode(mode: NetSpeedMode) = applySetting(netSpeedMode != mode) { netSpeedMode = mode }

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
        val detailView = updateCell?.detail ?: return
        detailView.text = Typography.format(updateDetail)
        detailView.visibility = if (updateDetail.isEmpty()) View.GONE else View.VISIBLE
    }

    fun setVisible(visible: Boolean) {
        if (!visible) {
            pendingTvScrollOnLayout = false
            if (!isVisible) return
            isVisible = false
            stopHeaderIconAnimations()
            root.visibility = View.GONE
            return
        }
        val newlyVisible = !isVisible
        isVisible = true
        root.visibility = View.VISIBLE
        if (newlyVisible) {
            // 刚进设置页：光标先停在顶上的「设置」标签上，按往下才进选项格
            cursorOnTab = true
        }
        if (dirty) {
            render(scrollToFocus = isTvDevice)
        } else {
            applyUpdateDetailToCell()
            updateCellStates()
            if (isTvDevice) postScrollToFocused(direction = 0, smooth = false)
        }
        if (newlyVisible) {
            if (!isTvDevice) scrollView.scrollTo(0, 0)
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
                playSectionIconForEntry(focusedIndex)
                scrollOrPostToFocused(direction = 0, smooth = true)
            }
            return
        }
        val rowIndex = rowIndexOf(focusedIndex)
        val targetRow = rowIndex + delta
        if (rowIndex < 0) return
        if (targetRow < 0) {
            setCursorOnTab(true)
            updateCellStates(animateCursor = true)
            scrollOrPostToFocused(direction = -1, smooth = true)
            return
        }
        if (targetRow !in rows.indices) {
            nudgeFocusedCell(dx = 0f, dy = delta * context.dp(Spacing.MOTION_BOUNDARY_BUMP).toFloat())
            return
        }
        val row = rows[targetRow]
        val column = focusedIndex - rows[rowIndex].first
        setFocus(row.first + column.coerceAtMost(row.last - row.first), direction = delta)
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
            nudgeFocusedCell(dx = delta * context.dp(Spacing.MOTION_BOUNDARY_BUMP).toFloat(), dy = 0f)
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
            playSectionIconForEntry(entries.indexOf(entry))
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
        playSectionIconForEntry(entries.indexOf(entry))
        updateCellStates(animateCursor = true)
        onSelected(entry)
    }

    private fun setFocus(index: Int, direction: Int = 0) {
        if (index == focusedIndex && !cursorOnTab) return
        val prevSection = if (cursorOnTab) -1 else entrySectionIndices.getOrNull(focusedIndex) ?: -1
        focusedIndex = index
        focusedEntry = entries[index]
        setCursorOnTab(false)
        updateCellStates(animateCursor = true)
        val nextSection = entrySectionIndices.getOrNull(index) ?: -1
        if (nextSection != prevSection && nextSection >= 0) {
            sectionHeaders.getOrNull(nextSection)?.icon?.play()
        }
        scrollOrPostToFocused(direction = direction, smooth = true)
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

    /** 「检查更新」行比其他选项略收一档字号：它是命令和状态，不该像选项标题那么抢眼 */
    private fun actionLabelSp(): Float = when {
        mainTextSp <= COMPACT_OPTION_TEXT_SP -> UPDATE_COMPACT_TEXT_SP
        isTvDevice -> TV_UPDATE_OPTION_TEXT_SP
        else -> PHONE_UPDATE_OPTION_TEXT_SP
    }

    private fun actionDetailSp(): Float = when {
        mainTextSp <= COMPACT_OPTION_TEXT_SP -> UPDATE_COMPACT_DETAIL_TEXT_SP
        isTvDevice -> TV_UPDATE_DETAIL_TEXT_SP
        else -> PHONE_UPDATE_DETAIL_TEXT_SP
    }

    private fun rebuild() {
        val qualityEntries = qualities.map { def ->
            SettingsEntry.Quality(def, qualityTitle(def.name))
        }
        sections = buildList {
            add(
                Section(
                    title = "画质",
                    icon = KubaiIcons.HD,
                    entries = qualityEntries,
                    emptyText = if (qualityEntries.isEmpty()) "暂无可选画质" else null,
                ),
            )
            add(Section("解码方式", KubaiIcons.CPU, DECODER_OPTIONS.map { (m, l) -> SettingsEntry.Decoder(m, l) }))
            add(Section("画面比例", KubaiIcons.ASPECT_RATIO, ASPECT_OPTIONS.map { (m, l) -> SettingsEntry.Aspect(m, l) }))
            add(Section("主题配色", KubaiIcons.CONTRAST, THEME_OPTIONS.map { (m, l) -> SettingsEntry.Theme(m, l) }))
            add(Section("时间显示", KubaiIcons.CLOCK, CLOCK_OPTIONS.map { (m, l) -> SettingsEntry.Clock(m, l) }))
            add(Section("网速显示", KubaiIcons.ACTIVITY, NET_SPEED_OPTIONS.map { (m, l) -> SettingsEntry.NetSpeed(m, l) }))
            if (showAutoStart) {
                add(Section("开机自启", KubaiIcons.POWER, AUTO_START_OPTIONS.map { (m, l) -> SettingsEntry.AutoStart(m, l) }))
            }
            add(Section("版本更新", KubaiIcons.DOWNLOAD, listOf(SettingsEntry.Update)))
        }
        entries = sections.flatMap { it.entries }
        entrySectionIndices.clear()
        for ((sectionIndex, section) in sections.withIndex()) {
            repeat(section.entries.size) { entrySectionIndices.add(sectionIndex) }
        }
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
        is SettingsEntry.Theme -> entry.mode == themeMode
        is SettingsEntry.Clock -> entry.mode == clockMode
        is SettingsEntry.NetSpeed -> entry.mode == netSpeedMode
        is SettingsEntry.AutoStart -> entry.mode == autoStartMode
        SettingsEntry.Update -> updateHighlight
    }

    private fun sameEntry(a: SettingsEntry, b: SettingsEntry): Boolean = when {
        a is SettingsEntry.Quality && b is SettingsEntry.Quality -> a.definition.fn == b.definition.fn
        a is SettingsEntry.Decoder && b is SettingsEntry.Decoder -> a.mode == b.mode
        a is SettingsEntry.Aspect && b is SettingsEntry.Aspect -> a.mode == b.mode
        a is SettingsEntry.Theme && b is SettingsEntry.Theme -> a.mode == b.mode
        a is SettingsEntry.Clock && b is SettingsEntry.Clock -> a.mode == b.mode
        a is SettingsEntry.NetSpeed && b is SettingsEntry.NetSpeed -> a.mode == b.mode
        a is SettingsEntry.AutoStart && b is SettingsEntry.AutoStart -> a.mode == b.mode
        else -> a === b
    }

    private fun markActive(entry: SettingsEntry) {
        when (entry) {
            is SettingsEntry.Quality -> currentFn = entry.definition.fn
            is SettingsEntry.Decoder -> decoderMode = entry.mode
            is SettingsEntry.Aspect -> aspectMode = entry.mode
            is SettingsEntry.Theme -> themeMode = entry.mode
            is SettingsEntry.Clock -> clockMode = entry.mode
            is SettingsEntry.NetSpeed -> netSpeedMode = entry.mode
            is SettingsEntry.AutoStart -> autoStartMode = entry.mode
            SettingsEntry.Update -> Unit
        }
    }

    private fun render(scrollToFocus: Boolean = isTvDevice) {
        dirty = false
        recycleCells()
        content.removeAllViews()
        var index = 0
        val sectionTopDp = if (isTvDevice) Spacing.SETTINGS_SECTION_GAP_TV else Spacing.SETTINGS_SECTION_GAP_PHONE
        val sectionBottomDp = if (isTvDevice) {
            Spacing.SETTINGS_HEADER_TO_ROW_TV
        } else {
            Spacing.SETTINGS_HEADER_TO_ROW_PHONE
        }
        val headerHPadDp = headerHorizontalPaddingDp()
        val headerIconPx = context.dp(if (isTvDevice) TV_SECTION_ICON_DP else PHONE_SECTION_ICON_DP)
        val headerIconGapPx = context.dp(Spacing.SETTINGS_HEADER_ICON_GAP)
        val palette = OklchTheme.palette
        for ((sectionIndex, section) in sections.withIndex()) {
            val topPadDp = if (sectionIndex == 0) Spacing.SETTINGS_FIRST_SECTION_TOP else sectionTopDp
            val headerIcon = KubaiIconView(context, section.icon, strokeUnits = 1.9f).apply {
                setColor(palette.textSection)
            }
            val headerLabel = context.singleLineText(
                if (isTvDevice) TV_SECTION_TEXT_SP else PHONE_SECTION_TEXT_SP,
                palette.textSection,
                includePad = false,
            ).apply {
                text = section.title
                letterSpacing = SECTION_HEADER_LETTER_SPACING
                lockCjkSingleLineMinHeight()
                // 抵消中文字体 ascent 顶留白，让标题墨迹中轴与左侧 Kubai 图标几何中心严格齐平
                translationY = -cjkInkCenterOffsetPx()
            }
            val headerRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                isBaselineAligned = false
                clipChildren = false
                setPadding(
                    context.dp(headerHPadDp),
                    context.dp(topPadDp),
                    context.dp(headerHPadDp),
                    context.dp(sectionBottomDp),
                )
                addView(
                    headerIcon,
                    LinearLayout.LayoutParams(headerIconPx, headerIconPx).apply {
                        marginEnd = headerIconGapPx
                    },
                )
                addView(
                    headerLabel,
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT),
                )
            }
            sectionHeaders.add(SectionHeader(headerRow, headerIcon, headerLabel))
            content.addView(
                headerRow,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
            )
            if (section.entries.isEmpty()) {
                section.emptyText?.let { tip ->
                    val tipView = context.panelTipText(
                        headerHPadDp,
                        Spacing.SETTINGS_TIP_TOP_PAD,
                        Spacing.SETTINGS_TIP_BOTTOM_PAD,
                        includePad = false,
                    ).apply { text = tip }
                    tipViews.add(tipView)
                    content.addView(tipView)
                }
                continue
            }
            var start = 0
            val columns = columnsOf(section)
            val rowVerticalPad = context.dp(Spacing.SETTINGS_CELL_V_PAD)
            while (start < section.entries.size) {
                val isFirstRowInSection = start == 0
                val end = minOf(start + columns, section.entries.size)
                val row = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    isBaselineAligned = false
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
                        cell.detail?.let { detailView ->
                            detailView.text = Typography.format(updateDetail)
                            detailView.setTextSize(TypedValue.COMPLEX_UNIT_SP, actionDetailSp())
                            detailView.visibility = if (updateDetail.isEmpty()) View.GONE else View.VISIBLE
                        }
                        syncUpdateCellMinHeight(cell)
                    } else {
                        cell = obtainCell()
                        cell.label.text = mainLabelOf(entry)
                        cell.root.setPadding(
                            context.dp(Spacing.SETTINGS_CELL_H_PAD),
                            rowVerticalPad,
                            context.dp(Spacing.SETTINGS_CELL_H_PAD),
                            rowVerticalPad,
                        )
                        cell.label.setTextSize(TypedValue.COMPLEX_UNIT_SP, mainTextSp)
                        cell.label.lockCjkSingleLineMinHeight(reserveBold = true)
                    }
                    val rowIndex = index
                    cell.root.setOnClickListener { selectRow(rowIndex) }
                    cells.add(cell)
                    row.addView(cell.root)
                    index++
                }
                content.addView(row)
                rowHeaders.add(if (isFirstRowInSection) headerRow else null)
                rowContainers.add(row)
                start = end
            }
        }
        updateCellStates()
        if (scrollToFocus) {
            pendingTvScrollOnLayout = true
            postScrollToFocused(direction = 0, smooth = false)
        }
    }

    private fun selectRow(index: Int) {
        val entry = entries.getOrNull(index) ?: return
        if (isTvDevice) setFocus(index)
        activate(entry)
    }

    private fun updateCellStates(animateCursor: Boolean = false) {
        val palette = OklchTheme.palette
        val nextIndex = if (cursorOnTab || !isTvDevice) -1 else focusedIndex
        for ((index, cell) in cells.withIndex()) {
            val entry = entries.getOrNull(index) ?: continue
            // 语义两色秩序：品牌红中粗体专用于当前生效项，电视焦点由浮游胶囊 + 粗体清晰标出
            val focused = index == nextIndex
            val active = isActive(entry)
            val color = when {
                active -> palette.brand
                focused -> palette.textFocused
                else -> palette.textOption
            }
            val detailColor = when {
                active -> palette.brandSub
                focused -> palette.textSecondary
                else -> palette.textMuted
            }
            Motion.animateTextColor(cell.label, color, animate = animateCursor)
            cell.detail?.let { Motion.animateTextColor(it, detailColor, animate = animateCursor) }
            when {
                focused -> cell.label.setTypeface(null, Typeface.BOLD)
                active -> cell.label.typeface = mediumTypeface
                else -> cell.label.setTypeface(null, Typeface.NORMAL)
            }
        }
        updateSectionHeaderStates(palette, animateColor = animateCursor)
        if (isTvDevice) {
            syncFocusPill(animate = animateCursor)
        }
    }

    /** 电视端柔和提亮当前焦点所在分组的标题与图标；有新版本可更新时把版本更新图标染为品牌红。 */
    private fun updateSectionHeaderStates(palette: ThemePalette, animateColor: Boolean) {
        val focusedSection = if (isTvDevice && !cursorOnTab) {
            entrySectionIndices.getOrNull(focusedIndex) ?: -1
        } else {
            -1
        }
        for ((sectionIndex, header) in sectionHeaders.withIndex()) {
            val section = sections.getOrNull(sectionIndex)
            val isUpdateHighlighted = updateHighlight && section?.entries?.all { it is SettingsEntry.Update } == true
            val isFocusedSection = sectionIndex == focusedSection
            val textColor = if (isFocusedSection) palette.textSecondary else palette.textSection
            val iconColor = when {
                isUpdateHighlighted -> palette.brand
                isFocusedSection -> palette.textSecondary
                else -> palette.textSection
            }
            header.icon.setColor(iconColor)
            Motion.animateTextColor(header.label, textColor, animate = animateColor)
        }
    }

    fun applyTheme(palette: ThemePalette) {
        tvFocusPill?.applyTheme(palette)
        for (tip in tipViews) {
            tip.setTextColor(palette.textMuted)
        }
        if (!isTvDevice) {
            for (cell in cells) cell.root.background = pressFeedbackDrawable(context, palette)
            for (cell in cellPool) cell.root.background = pressFeedbackDrawable(context, palette)
            updateCell?.let { it.root.background = pressFeedbackDrawable(context, palette) }
        }
        versionFooter.setTextColor(palette.textDisabled)
        updateCellStates(animateCursor = false)
        scrollView.invalidate()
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
        if (!rectInContent(cell.root, focusRectScratch)) {
            cell.root.post { if (isVisible && !cursorOnTab) syncFocusPill(animate = false) }
            return
        }
        val wasHidden = !pill.isPillVisible
        pill.moveTo(
            target = focusRectScratch,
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
        is SettingsEntry.Quality -> Typography.format(entry.title)
        is SettingsEntry.Decoder -> entry.label
        is SettingsEntry.Aspect -> entry.label
        is SettingsEntry.Theme -> entry.label
        is SettingsEntry.Clock -> entry.label
        is SettingsEntry.NetSpeed -> entry.label
        is SettingsEntry.AutoStart -> entry.label
        SettingsEntry.Update -> "检查更新"
    }

    /** 去掉画质名后的分辨率数字（如「蓝光 1080P」→「蓝光」、「高清540P」→「高清」），纯数字开头（如「4K」）原样保留 */
    private fun qualityTitle(name: String): String {
        val trimmed = name.trim()
        if (trimmed.isEmpty()) return ""
        val ws = trimmed.indexOfFirst { it.isWhitespace() }
        if (ws > 0) return trimmed.substring(0, ws)
        val digit = trimmed.indexOfFirst { it.isDigit() }
        if (digit > 0) return trimmed.substring(0, digit).trim()
        return trimmed
    }

    fun destroy() {
        root.animate().cancel()
        stopHeaderIconAnimations()
        tvFocusPill?.cancelAnimations()
        for (cell in cells) cancelCellAnimations(cell)
        for (cell in cellPool) cancelCellAnimations(cell)
        updateCell?.let { cancelCellAnimations(it) }
    }

    private fun playSectionIconForEntry(entryIndex: Int) {
        val sectionIndex = entrySectionIndices.getOrNull(entryIndex) ?: return
        sectionHeaders.getOrNull(sectionIndex)?.icon?.play()
    }

    private fun stopHeaderIconAnimations() {
        for (header in sectionHeaders) {
            header.icon.stopAnimation()
        }
    }

    private fun cancelCellAnimations(cell: OptionCell) {
        cell.root.animate().cancel()
        cell.root.scaleX = 1f
        cell.root.scaleY = 1f
        cell.root.translationX = 0f
        cell.root.translationY = 0f
    }

    private fun recycleCells() {
        stopHeaderIconAnimations()
        tvFocusPill?.reset()
        rowHeaders.clear()
        sectionHeaders.clear()
        tipViews.clear()
        rowContainers.clear()
        for (cell in cells) {
            cancelCellAnimations(cell)
            cell.root.setOnClickListener(null)
            // 格子还挂在上一轮的横向行里，不摘下来下次 addView 会报「已经有父容器」
            (cell.root.parent as? ViewGroup)?.removeView(cell.root)
            if (!cell.action) cellPool.add(cell)
        }
        cells.clear()
    }

    private fun headerHorizontalPaddingDp(): Int =
        if (isTvDevice) Spacing.SETTINGS_HEADER_H_PAD - Spacing.SETTINGS_CONTENT_H_PAD_TV else Spacing.SETTINGS_HEADER_H_PAD

    private fun obtainCell(): OptionCell =
        if (cellPool.isNotEmpty()) cellPool.removeAt(cellPool.lastIndex) else createCell()

    private fun obtainUpdateCell(): OptionCell =
        updateCell ?: createUpdateCell().also { updateCell = it }

    private fun createCell(): OptionCell {
        val palette = OklchTheme.palette
        val label = context.singleLineText(mainTextSp, palette.textOption, ellipsizeEnd = true, includePad = false).apply {
            gravity = Gravity.CENTER
            lockCjkSingleLineMinHeight(reserveBold = true)
        }
        val cellRoot = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            clipChildren = false
            isClickable = true
            isFocusable = false
            setPadding(
                context.dp(Spacing.SETTINGS_CELL_H_PAD),
                context.dp(Spacing.SETTINGS_CELL_V_PAD),
                context.dp(Spacing.SETTINGS_CELL_H_PAD),
                context.dp(Spacing.SETTINGS_CELL_V_PAD),
            )
            if (!isTvDevice) background = pressFeedbackDrawable(context, palette)
            attachTouchPressScale(0.95f)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            addView(label, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        return OptionCell(cellRoot, label)
    }

    /** 「检查更新」命令项：两段文字在同一行内垂直居中对齐，左右两端在 onMeasure 同步对齐上方三列外缘 */
    private fun createUpdateCell(): OptionCell {
        val palette = OklchTheme.palette
        val label = context.singleLineText(actionLabelSp(), palette.textOption, ellipsizeEnd = true, includePad = false).apply {
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
            lockCjkSingleLineMinHeight(reserveBold = true)
        }
        val detail = context.singleLineText(actionDetailSp(), palette.textMuted, ellipsizeEnd = true, includePad = false).apply {
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            lockCjkSingleLineMinHeight()
        }
        val contentRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isBaselineAligned = false
            minimumHeight = maxOf(label.minimumHeight, detail.minimumHeight)
            addView(label, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(
                detail,
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginStart = context.dp(Spacing.SETTINGS_UPDATE_GAP)
                },
            )
        }
        val vPad = context.dp(Spacing.SETTINGS_CELL_V_PAD)
        val minHPad = context.dp(headerHorizontalPaddingDp())
        val gapPx = context.dp(Spacing.SETTINGS_UPDATE_GAP)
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
                    val alignedInset = ((colWidth - measurePaint.measureText("关闭")) / 2f)
                        .toInt()
                        .coerceAtLeast(minHPad)
                    val labelW = Layout.getDesiredWidth(label.text, label.paint)
                    val detailW = if (detail.visibility == View.VISIBLE && detail.text.isNotEmpty()) {
                        Layout.getDesiredWidth(detail.text, detail.paint) + gapPx
                    } else {
                        0f
                    }
                    val inset = computeUpdateHorizontalInset(
                        rowWidthPx = width,
                        alignedInsetPx = alignedInset,
                        minInsetPx = minHPad,
                        neededContentWidthPx = ceil(labelW + detailW).toInt(),
                    )
                    if (paddingLeft != inset || paddingRight != inset) {
                        setPadding(inset, vPad, inset, vPad)
                    }
                }
                super.onMeasure(widthMeasureSpec, heightMeasureSpec)
            }
        }.apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            clipChildren = false
            isClickable = true
            isFocusable = false
            if (!isTvDevice) background = pressFeedbackDrawable(context, palette)
            attachTouchPressScale(0.95f)
            setPadding(minHPad, vPad, minHPad, vPad)
            addView(
                contentRow,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
            )
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        return OptionCell(cellRoot, label, detail, action = true)
    }

    private fun syncUpdateCellMinHeight(cell: OptionCell) {
        val labelMin = cell.label.lockCjkSingleLineMinHeight(reserveBold = true)
        val detailMin = cell.detail?.lockCjkSingleLineMinHeight() ?: 0
        val targetMin = maxOf(labelMin, detailMin)
        (cell.label.parent as? View)?.let { row ->
            if (row.minimumHeight != targetMin) row.minimumHeight = targetMin
        }
    }

    /** 设置页最底部的版本号：直接使用编译期 [BuildConfig.VERSION_NAME]，避免主线程 PackageManager IPC */
    private fun createVersionFooter(): TextView =
        context.singleLineText(
            if (isTvDevice) TV_VERSION_TEXT_SP else PHONE_VERSION_TEXT_SP,
            OklchTheme.palette.textDisabled,
            includePad = false,
        ).apply {
            text = "${context.getString(R.string.app_name)} v${BuildConfig.VERSION_NAME}"
            gravity = Gravity.CENTER
            // 手机端补足底部留白（PANEL_BOTTOM 8dp + FOOTER_BOTTOM 8dp = 16dp），与右侧停靠底栏落齐同一水平基线
            setPadding(
                context.dp(Spacing.SETTINGS_FOOTER_H_PAD),
                context.dp(if (isTvDevice) Spacing.SETTINGS_FOOTER_TOP_TV else Spacing.SETTINGS_FOOTER_TOP_PHONE),
                context.dp(Spacing.SETTINGS_FOOTER_H_PAD),
                context.dp(if (isTvDevice) Spacing.S0 else Spacing.SETTINGS_FOOTER_BOTTOM_PHONE),
            )
        }

    private fun postScrollToFocused(direction: Int = 0, smooth: Boolean = true) {
        scrollView.post { scrollToFocused(direction = direction, smooth = smooth) }
    }

    private fun scrollOrPostToFocused(direction: Int, smooth: Boolean) {
        if (scrollView.height > 0 && content.height > 0) {
            scrollToFocused(direction = direction, smooth = smooth)
        } else {
            postScrollToFocused(direction = direction, smooth = smooth)
        }
    }

    /**
     * 分组前瞻滚动：确保当前焦点所在分组（含上方分组标题）完整可见，
     * 向上接近顶部时提前把上一层整组滚出、向下接近底部时提前把下一层整组滚出，避免标题或选项被切半。
     */
    private fun scrollToFocused(direction: Int = 0, smooth: Boolean = true) {
        if (!isVisible) return
        val viewportH = scrollView.height
        val contentH = content.height
        if (viewportH <= 0 || contentH <= 0 || rowContainers.isEmpty()) return
        val rowIndex = rowIndexOf(focusedIndex).takeIf { it in rowContainers.indices } ?: return
        val count = rowContainers.size
        val tops = IntArray(count)
        val bottoms = IntArray(count)
        val bottomBreathPx = context.dp(Spacing.SETTINGS_SCROLL_BREATH)
        for (i in 0 until count) {
            val topView = rowHeaders[i] ?: rowContainers[i]
            val rowView = rowContainers[i]
            tops[i] = topInContent(topView)
            bottoms[i] = (topInContent(rowView) + rowView.height + bottomBreathPx).coerceAtMost(contentH)
        }
        val target = computeScrollTargetY(
            rowTops = tops,
            rowBottoms = bottoms,
            focusedRow = rowIndex,
            direction = direction,
            currentScrollY = scrollView.scrollY,
            viewportHeight = viewportH,
            contentHeight = contentH,
        )
        if (target == scrollView.scrollY) return
        if (smooth) {
            scrollView.smoothScrollTo(0, target)
        } else {
            scrollView.scrollTo(0, target)
        }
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
     * 设置页电视端浮游焦点胶囊：单视图 Canvas 绘制，统一中性透白样式，跨行/跨列平滑插值位置与尺寸，
     * 既保证 1/3 列宽与整行「检查更新」切换时圆角零变形，又全程零 requestLayout。
     */
    private class FocusPillView(
        context: Context,
        private val cornerRadiusPx: Float,
        private val strokeWidthPx: Float,
    ) : View(context) {
        private var fillShader = LinearGradient(
            0f,
            0f,
            0f,
            1f,
            OklchTheme.palette.tvFocusTop,
            OklchTheme.palette.tvFocusBottom,
            Shader.TileMode.CLAMP,
        )
        private var strokeShader = LinearGradient(
            0f,
            0f,
            0f,
            1f,
            OklchTheme.palette.tvFocusStrokeTop,
            OklchTheme.palette.tvFocusStrokeBottom,
            Shader.TileMode.CLAMP,
        )
        private val shaderMatrix = Matrix()
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            shader = fillShader
        }
        private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = strokeWidthPx
            shader = strokeShader
        }
        private val fillPath = Path()
        private val strokePath = Path()
        private var curLeft = 0f
        private var curTop = 0f
        private var curRight = 0f
        private var curBottom = 0f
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

        fun applyTheme(palette: ThemePalette) {
            fillShader = LinearGradient(
                0f,
                0f,
                0f,
                1f,
                palette.tvFocusTop,
                palette.tvFocusBottom,
                Shader.TileMode.CLAMP,
            )
            fillPaint.shader = fillShader
            strokeShader = LinearGradient(
                0f,
                0f,
                0f,
                1f,
                palette.tvFocusStrokeTop,
                palette.tvFocusStrokeBottom,
                Shader.TileMode.CLAMP,
            )
            strokePaint.shader = strokeShader
            invalidate()
        }

        fun moveTo(target: RectF, animate: Boolean) {
            moveAnimator?.cancel()
            if (!positioned || !animate || width <= 0) {
                curLeft = target.left
                curTop = target.top
                curRight = target.right
                curBottom = target.bottom
                positioned = true
                invalidate()
                return
            }
            val l0 = curLeft
            val t0 = curTop
            val r0 = curRight
            val b0 = curBottom
            val dl = target.left - l0
            val dt = target.top - t0
            val dr = target.right - r0
            val db = target.bottom - b0
            if (dl == 0f && dt == 0f && dr == 0f && db == 0f) return
            moveAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = FOCUS_GLIDE_MS
                interpolator = Motion.FLUID_SPRING
                addUpdateListener { anim ->
                    val f = anim.animatedFraction
                    curLeft = l0 + dl * f
                    curTop = t0 + dt * f
                    curRight = r0 + dr * f
                    curBottom = b0 + db * f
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
            val fillLeft = cx - halfW
            val fillTop = cy - halfH
            val fillRight = cx + halfW
            val fillBottom = cy + halfH
            ContinuousCorners.buildPath(fillPath, fillLeft, fillTop, fillRight, fillBottom, cornerRadiusPx)
            ContinuousCorners.buildPath(
                strokePath,
                fillLeft + halfStroke,
                fillTop + halfStroke,
                fillRight - halfStroke,
                fillBottom - halfStroke,
                (cornerRadiusPx - halfStroke).coerceAtLeast(0f),
            )
            shaderMatrix.setScale(1f, fillBottom - fillTop)
            shaderMatrix.postTranslate(0f, fillTop)
            fillShader.setLocalMatrix(shaderMatrix)
            strokeShader.setLocalMatrix(shaderMatrix)
            val alphaByte = (visibilityAlpha * 255f).roundToInt().coerceIn(0, 255)
            fillPaint.alpha = alphaByte
            canvas.drawPath(fillPath, fillPaint)
            strokePaint.alpha = alphaByte
            canvas.drawPath(strokePath, strokePaint)
        }
    }

    companion object {
        private const val FOCUS_GLIDE_MS = 200L
        private const val FOCUS_CONFIRM_PULSE_MS = 180L
        private const val FOCUS_HIDDEN_SCALE = 0.96f

        /**
         * 计算设置页分组前瞻目标滚动位置：
         * - 当前焦点行连同其分组标题永远完整可见；
         * - 向上挪动（[direction] < 0）接近顶部时，提前把上一层整组（含标题）完整滚出来；
         * - 向下挪动（[direction] > 0）接近底部时，提前把下一层整组完整滚出来；
         * - 落到首行回顶 0、末行到底 maxScroll。
         */
        internal fun computeScrollTargetY(
            rowTops: IntArray,
            rowBottoms: IntArray,
            focusedRow: Int,
            direction: Int,
            currentScrollY: Int,
            viewportHeight: Int,
            contentHeight: Int,
        ): Int {
            val maxScroll = (contentHeight - viewportHeight).coerceAtLeast(0)
            if (maxScroll == 0 || focusedRow !in rowTops.indices || viewportHeight <= 0) return 0
            if (focusedRow == 0) return 0
            if (focusedRow == rowTops.lastIndex) return maxScroll
            val groupTop = rowTops[focusedRow]
            val groupBottom = rowBottoms[focusedRow]
            val minSafe = (groupBottom - viewportHeight).coerceIn(0, maxScroll)
            val maxSafe = groupTop.coerceIn(0, maxScroll)
            if (minSafe > maxSafe) return maxSafe
            val prevTop = if (focusedRow - 1 == 0) 0 else rowTops[focusedRow - 1]
            val nextBottom = if (focusedRow + 1 == rowBottoms.lastIndex) contentHeight else rowBottoms[focusedRow + 1]
            val revealPrevY = prevTop.coerceIn(minSafe, maxSafe)
            val revealNextY = (nextBottom - viewportHeight).coerceIn(minSafe, maxSafe)
            return when {
                direction < 0 -> currentScrollY.coerceIn(minSafe, revealPrevY)
                direction > 0 -> currentScrollY.coerceIn(revealNextY, maxSafe)
                revealNextY <= revealPrevY -> currentScrollY.coerceIn(revealNextY, revealPrevY)
                else -> currentScrollY.coerceIn(minSafe, maxSafe)
            }
        }

        /**
         * 「检查更新」行双侧对称内边距：文案放得下时精确对齐上方三列首尾文字，
         * 在小屏或长状态提示下对称退让至 [minInsetPx]，避免把版本或更新状态截成省略号。
         */
        internal fun computeUpdateHorizontalInset(
            rowWidthPx: Int,
            alignedInsetPx: Int,
            minInsetPx: Int,
            neededContentWidthPx: Int,
        ): Int {
            val fitInset = ((rowWidthPx - neededContentWidthPx) / 2).coerceAtLeast(minInsetPx)
            return minOf(alignedInsetPx, fitInset).coerceAtLeast(minInsetPx)
        }

        private const val COLUMNS_PER_ROW = 3
        private const val SECTION_HEADER_LETTER_SPACING = 0.06f
        private const val TV_SECTION_TEXT_SP = 13f
        private const val PHONE_SECTION_TEXT_SP = 12f
        private const val TV_SECTION_ICON_DP = 15
        private const val PHONE_SECTION_ICON_DP = 14
        private const val TV_OPTION_TEXT_SP = 17.5f
        private const val PHONE_OPTION_TEXT_SP = 15.5f
        private const val COMPACT_OPTION_TEXT_SP = 14f
        private const val TV_UPDATE_OPTION_TEXT_SP = 16f
        private const val PHONE_UPDATE_OPTION_TEXT_SP = 15f
        private const val UPDATE_COMPACT_TEXT_SP = 14f
        private const val TV_UPDATE_DETAIL_TEXT_SP = 13f
        private const val PHONE_UPDATE_DETAIL_TEXT_SP = 12f
        private const val UPDATE_COMPACT_DETAIL_TEXT_SP = 11.5f
        private const val COMPACT_COLUMN_WIDTH_DP = 80
        private const val BOUNDARY_OUT_MS = 65L
        private const val BOUNDARY_BACK_MS = 150L
        private const val TV_VERSION_TEXT_SP = 12.5f
        private const val PHONE_VERSION_TEXT_SP = 11.5f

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

        private val THEME_OPTIONS = listOf(
            ThemeMode.AUTO to "自动",
            ThemeMode.LIGHT to "浅色",
            ThemeMode.DARK to "深色",
        )

        private val CLOCK_OPTIONS = listOf(
            ClockMode.OFF to "关闭",
            ClockMode.OVERLAY to "显示",
            ClockMode.ALWAYS to "常显",
        )

        private val NET_SPEED_OPTIONS = listOf(
            NetSpeedMode.OFF to "关闭",
            NetSpeedMode.OVERLAY to "显示",
            NetSpeedMode.ALWAYS to "常显",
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
