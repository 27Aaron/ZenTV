package com.zentv.app

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.SpannedString
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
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
import kotlin.math.abs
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
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private val measurePaint = Paint()
    private val screenLocScratch = IntArray(2)
    private val liveDotSpan = DynamicColorSpan(OklchTheme.palette.brand)
    private val liveRowTitle: CharSequence = SpannableStringBuilder("● 回到直播").apply {
        setSpan(liveDotSpan, 0, 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
    }.let(::SpannedString)

    private class ProgramRow(
        val program: CatchupProgram?,
        /** 顶部的「回到直播」快捷行 */
        val isLiveRow: Boolean,
        /** 格式化好的开播时刻（如 19:00 或「现在」） */
        val clockText: String,
        /** 预排版标题（含混排光学对齐），滚动复用 getView 零锁零排版分配 */
        val titleText: CharSequence,
        /** 光标能不能停在这一行、点下去有没有反应 */
        var selectable: Boolean = true,
        /** 当前正在看的那档（回看中那档，或直播时的正在播档） */
        var active: Boolean = false,
        var status: String = "",
    ) {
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

    /** 双端统一的按天分页节目桶：顶部固定日期栏展示当前天，电视用左右键、手机用左右滑或点箭头翻天 */
    private class DayBucket(
        val dayKey: Long,
        val label: CharSequence,
        val rows: ArrayList<ProgramRow> = ArrayList(),
    )

    private class RowHolder(
        val root: LinearLayout,
        val focusBg: ContinuousRoundedDrawable?,
        var phonePressBg: Drawable?,
        var phoneActiveBg: ContinuousRoundedDrawable?,
        val timeView: TextView,
        val titleView: TextView,
        val playingBars: PlayingBarsView,
        val statusView: TextView,
        var boundRow: ProgramRow? = null,
        var appliedCompact: Boolean = false,
        var appliedIsLight: Boolean = OklchTheme.palette.isLight,
    )

    private val headerTitleView = context.singleLineText(
        if (selectOnTap) SECTION_TEXT_SP else TV_SECTION_TEXT_SP,
        OklchTheme.palette.textSection,
        ellipsizeEnd = true,
    ).apply {
        letterSpacing = 0.04f
    }

    /** 顶栏右侧能力标签（「7 天回看」/「节目单」），与下方日期箭头及列表状态字右缘垂线齐平 */
    private val headerTagView = context.singleLineText(
        if (selectOnTap) SECTION_TEXT_SP else TV_SECTION_TEXT_SP,
        OklchTheme.palette.textSection,
    ).apply {
        letterSpacing = 0.04f
    }

    /** 手机端回看态展示可点「回到直播」（替代右侧标签位，带独立触控内边距）；电视端不占位 */
    private val headerLiveAction: TextView? = if (selectOnTap) {
        context.singleLineText(
            SECTION_TEXT_SP,
            OklchTheme.palette.brand,
            bold = true,
        ).apply {
            text = "回到直播"
            visibility = View.GONE
            isFocusable = false
            isClickable = true
            attachTouchPressScale(0.92f)
            setOnClickListener { onLiveSelected() }
        }
    } else {
        null
    }

    private val mediumTypeface: Typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)

    private val dayLabelView = context.singleLineText(
        dayBarTextSp(),
        OklchTheme.palette.textOption,
        ellipsizeEnd = true,
    ).apply {
        typeface = mediumTypeface
        letterSpacing = 0.02f
        lockCjkSingleLineMinHeight()
    }

    private val dayPrevArrow = createDayArrow(KubaiIcons.CHEVRON_LEFT, delta = -1)

    private val dayNextArrow = createDayArrow(KubaiIcons.CHEVRON_RIGHT, delta = 1)

    /** 双端常驻在列表顶部的当前日期栏：清晰标出具体哪天，并在右侧以亮暗圆润箭头提示/触控切换方向 */
    private val dayBar = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        isBaselineAligned = false
        clipChildren = false
        visibility = View.GONE
        if (selectOnTap) {
            // 手机端箭头自带水平触控内边距（8dp），叠入 CHEVRON_RIGHT 网格内 ~4.7dp 空白后视觉右缘精准对齐下方列表 12dp 右缘
            setPadding(
                context.dp(Spacing.GUIDE_ROW_H_PAD),
                0,
                0,
                context.dp(Spacing.GUIDE_DAY_BAR_BOTTOM_PHONE),
            )
        } else {
            // TV 端扣减 CHEVRON_RIGHT 约 4dp 网格光学右留白，使箭头视觉右缘与「7 天回看」及列表状态字严丝合缝
            setPadding(
                context.dp(Spacing.GUIDE_ROW_H_PAD),
                context.dp(Spacing.GUIDE_DAY_BAR_TOP_TV),
                context.dp(Spacing.GUIDE_ROW_H_PAD - Spacing.GUIDE_DAY_ARROW_OPTICAL_INSET),
                context.dp(Spacing.GUIDE_DAY_BAR_BOTTOM_TV),
            )
        }
        val arrowSize = dayArrowBoxWidthPx()
        val arrowHeight = dayArrowBoxHeightPx()
        addView(dayLabelView, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        addView(
            dayPrevArrow,
            LinearLayout.LayoutParams(arrowSize, arrowHeight).apply {
                if (!selectOnTap) marginStart = context.dp(Spacing.GUIDE_DAY_LABEL_TO_ARROWS_TV)
            },
        )
        addView(
            dayNextArrow,
            LinearLayout.LayoutParams(arrowSize, arrowHeight).apply {
                if (!selectOnTap) marginStart = context.dp(Spacing.GUIDE_DAY_ARROW_GAP_TV)
            },
        )
    }

    private fun dayArrowBoxWidthPx(): Int =
        context.dp(DAY_ARROW_ICON_DP) + if (selectOnTap) context.dp(Spacing.GUIDE_DAY_ARROW_H_PAD_PHONE) * 2 else 0

    private fun dayArrowBoxHeightPx(): Int =
        context.dp(DAY_ARROW_ICON_DP) + if (selectOnTap) context.dp(Spacing.GUIDE_DAY_ARROW_V_PAD_PHONE) * 2 else 0

    private fun createDayArrow(spec: KubaiIconSpec, delta: Int): KubaiIconView =
        KubaiIconView(context, spec, strokeUnits = 2.2f).apply {
            setColor(OklchTheme.palette.dayArrowDisabled)
            isFocusable = false
            if (selectOnTap) {
                setPadding(
                    context.dp(Spacing.GUIDE_DAY_ARROW_H_PAD_PHONE),
                    context.dp(Spacing.GUIDE_DAY_ARROW_V_PAD_PHONE),
                    context.dp(Spacing.GUIDE_DAY_ARROW_H_PAD_PHONE),
                    context.dp(Spacing.GUIDE_DAY_ARROW_V_PAD_PHONE),
                )
                attachTouchPressScale(0.86f)
                isClickable = false
                setOnClickListener {
                    if (stepDay(delta)) hapticTick()
                }
            }
        }

    private val headerView = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        isBaselineAligned = false
        if (selectOnTap) {
            // 右侧标签与「回到直播」按钮自带与行内边距一致的右内边距，容器右缘补 0 即可精准对齐下方列表右缘
            setPadding(
                context.dp(Spacing.GUIDE_ROW_H_PAD),
                0,
                0,
                0,
            )
            headerTitleView.setPadding(
                0,
                context.dp(Spacing.GUIDE_HEADER_ACTION_V_PAD),
                0,
                context.dp(Spacing.GUIDE_HEADER_BOTTOM),
            )
            headerTagView.setPadding(
                context.dp(Spacing.GUIDE_TITLE_TO_STATUS_GAP),
                context.dp(Spacing.GUIDE_HEADER_ACTION_V_PAD),
                context.dp(Spacing.GUIDE_HEADER_ACTION_H_PAD),
                context.dp(Spacing.GUIDE_HEADER_BOTTOM),
            )
            headerLiveAction?.setPadding(
                context.dp(Spacing.GUIDE_HEADER_ACTION_H_PAD),
                context.dp(Spacing.GUIDE_HEADER_ACTION_V_PAD),
                context.dp(Spacing.GUIDE_HEADER_ACTION_H_PAD),
                context.dp(Spacing.GUIDE_HEADER_BOTTOM),
            )
        } else {
            setPadding(
                context.dp(Spacing.GUIDE_ROW_H_PAD),
                context.dp(Spacing.GUIDE_HEADER_TOP_TV),
                context.dp(Spacing.GUIDE_ROW_H_PAD),
                context.dp(Spacing.GUIDE_HEADER_BOTTOM),
            )
        }
        val titleMin = headerTitleView.lockCjkSingleLineMinHeight()
        val tagMin = headerTagView.lockCjkSingleLineMinHeight()
        val actionMin = headerLiveAction?.lockCjkSingleLineMinHeight() ?: 0
        if (selectOnTap) {
            minimumHeight = maxOf(titleMin, tagMin, actionMin)
        }
        addView(headerTitleView, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        addView(
            headerTagView,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                if (!selectOnTap) marginStart = context.dp(Spacing.GUIDE_TITLE_TO_STATUS_GAP)
            },
        )
        headerLiveAction?.let { action ->
            addView(
                action,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT),
            )
        }
    }

    private val tipIcon = KubaiIconView(context, KubaiIcons.CALENDAR_DAYS, strokeUnits = 1.6f).apply {
        setColor(OklchTheme.palette.textMuted)
    }

    private val tipView = context.panelTipText(
        Spacing.S0,
        Spacing.S0,
        Spacing.S0,
    ).apply {
        gravity = Gravity.CENTER
    }

    private val tipContainer = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER_HORIZONTAL
        clipChildren = false
        setPadding(
            context.dp(Spacing.EMPTY_STATE_H_PAD),
            context.dp(Spacing.GUIDE_TIP_TOP_PAD),
            context.dp(Spacing.EMPTY_STATE_H_PAD),
            context.dp(Spacing.GUIDE_TIP_BOTTOM_PAD),
        )
        val iconSize = context.dp(GUIDE_TIP_ICON_DP)
        addView(
            tipIcon,
            LinearLayout.LayoutParams(iconSize, iconSize).apply {
                bottomMargin = context.dp(Spacing.EMPTY_STATE_ICON_GAP)
            },
        )
        addView(
            tipView,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
        )
        visibility = View.GONE
    }

    private val entries = ArrayList<ProgramRow>()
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

        override fun getItem(position: Int): ProgramRow = entries[position]

        override fun getItemId(position: Int): Long = position.toLong()

        override fun areAllItemsEnabled(): Boolean = false

        override fun isEnabled(position: Int): Boolean =
            entries.getOrNull(position)?.selectable == true

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View =
            bindProgramRowView(convertView, entries[position], position)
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
            context.dp(Spacing.GUIDE_LIST_TOP_PAD),
            0,
            context.dp(Spacing.GUIDE_LIST_BOTTOM_PAD),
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

    private val edgeFade = EdgeFadeHelper(context.dp(Spacing.GUIDE_EDGE_FADE))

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
            tipContainer,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER,
            ),
        )
    }

    /** 手机端包住「日期栏 + 节目列表」的横向切天容器：有相邻天时跟手阻尼横拉切换，到最早天再右滑自动交还外层抽屉收起 */
    private val daySwipeContainer = object : LinearLayout(context) {
        private var downX = 0f
        private var downY = 0f
        private var decided = false
        private var swiping = false
        private var swipeDelta = 0
        private var canStepSwipe = false
        private var tracker: VelocityTracker? = null

        override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
            if (!selectOnTap || !isVisible || dayBuckets.isEmpty() || listView.visibility != View.VISIBLE) {
                return false
            }
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = ev.rawX
                    downY = ev.rawY
                    decided = false
                    swiping = false
                    swipeDelta = 0
                    canStepSwipe = false
                    recycleTracker()
                    tracker = VelocityTracker.obtain()
                    track(ev)
                }

                MotionEvent.ACTION_MOVE -> {
                    track(ev)
                    if (maybeStartSwipe(ev)) return true
                }

                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    recycleTracker()
                }
            }
            return false
        }

        private fun maybeStartSwipe(ev: MotionEvent): Boolean {
            if (swiping) return true
            if (decided) return false
            val dx = ev.rawX - downX
            val dy = ev.rawY - downY
            if (abs(dx) <= touchSlop && abs(dy) <= touchSlop) return false
            decided = true
            if (abs(dx) > abs(dy) * DAY_SWIPE_DOMINANCE) {
                val delta = if (dx > 0f) -1 else 1
                val canStep = findAdjacentPlayableDayIndex(delta) >= 0
                // 右滑且已到最早一天：不拦截，交还外层 EdgeDrawerPanel 跟手右滑收起面板
                if (dx > 0f && !canStep) {
                    recycleTracker()
                    return false
                }
                swiping = true
                swipeDelta = delta
                canStepSwipe = canStep
                parent?.requestDisallowInterceptTouchEvent(true)
                listView.animate().cancel()
                dayLabelView.animate().cancel()
                applyDragOffset(dx)
                return true
            }
            return false
        }

        @SuppressLint("ClickableViewAccessibility")
        override fun onTouchEvent(ev: MotionEvent): Boolean {
            if (!selectOnTap || !isVisible || dayBuckets.isEmpty() || listView.visibility != View.VISIBLE) {
                return super.onTouchEvent(ev)
            }
            if (!swiping) {
                when (ev.actionMasked) {
                    MotionEvent.ACTION_DOWN -> return true
                    MotionEvent.ACTION_MOVE -> {
                        track(ev)
                        if (maybeStartSwipe(ev)) return true
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> endDrag()
                }
                return super.onTouchEvent(ev)
            }
            track(ev)
            when (ev.actionMasked) {
                MotionEvent.ACTION_MOVE -> {
                    val dx = ev.rawX - downX
                    val delta = if (dx > 0f) -1 else 1
                    if (dx != 0f && delta != swipeDelta) {
                        swipeDelta = delta
                        canStepSwipe = findAdjacentPlayableDayIndex(delta) >= 0
                    }
                    applyDragOffset(dx)
                }

                MotionEvent.ACTION_UP -> {
                    val dx = ev.rawX - downX
                    tracker?.computeCurrentVelocity(1000)
                    val velocityX = tracker?.xVelocity ?: 0f
                    val flingPx = DAY_SWIPE_FLING_VELOCITY_DP * resources.displayMetrics.density
                    val commit = canStepSwipe &&
                        shouldCommitDaySwipe(dxPx = dx, velocityXPx = velocityX, widthPx = width, flingThresholdPx = flingPx)
                    endDrag()
                    if (commit) {
                        val targetDay = findAdjacentPlayableDayIndex(swipeDelta)
                        if (targetDay >= 0) {
                            hapticTick()
                            switchDay(targetDayIndex = targetDay, focusLastSelectable = false, animateDelta = swipeDelta)
                        } else {
                            snapBackDayDrag()
                        }
                    } else {
                        snapBackDayDrag()
                    }
                }

                MotionEvent.ACTION_CANCEL -> {
                    endDrag()
                    snapBackDayDrag()
                }
            }
            return true
        }

        override fun onDetachedFromWindow() {
            endDrag()
            super.onDetachedFromWindow()
        }

        private fun applyDragOffset(dx: Float) {
            if (canStepSwipe) {
                val maxShift = width.toFloat().coerceAtLeast(1f) * 0.45f
                listView.translationX = (dx * DAY_SWIPE_DAMPING).coerceIn(-maxShift, maxShift)
                listView.alpha = (1f - abs(dx) / (width.toFloat().coerceAtLeast(1f) * 2.2f)).coerceIn(DAY_FLIP_START_ALPHA, 1f)
                dayLabelView.translationX = (dx * DAY_LABEL_DRAG_DAMPING).coerceIn(-maxShift * 0.4f, maxShift * 0.4f)
            } else {
                val maxBounce = context.dp(Spacing.MOTION_PANEL_PARALLAX).toFloat()
                listView.translationX = (dx * DAY_SWIPE_EDGE_DAMPING).coerceIn(-maxBounce, maxBounce)
                listView.alpha = 1f
                dayLabelView.translationX = listView.translationX * 0.5f
            }
        }

        private fun track(ev: MotionEvent) {
            val copy = MotionEvent.obtain(ev)
            copy.setLocation(ev.rawX, ev.rawY)
            tracker?.addMovement(copy)
            copy.recycle()
        }

        private fun endDrag() {
            swiping = false
            decided = false
            recycleTracker()
        }

        private fun recycleTracker() {
            tracker?.recycle()
            tracker = null
        }
    }.apply {
        orientation = LinearLayout.VERTICAL
        addView(
            dayBar,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
        )
        addView(bodyHost, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
    }

    private val root = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        visibility = View.GONE
        addView(
            headerView,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
        )
        addView(daySwipeContainer, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
    }

    val view: View get() = root

    /** 手机端判断外层右侧抽屉是否应让出本次横向滑动给节目单切天；标题栏区域始终留给抽屉右滑收起 */
    fun shouldConsumeHorizontalSwipe(rawX: Float, rawY: Float, dx: Float): Boolean {
        if (!selectOnTap || !isVisible || dayBuckets.isEmpty() || listView.visibility != View.VISIBLE) return false
        daySwipeContainer.getLocationOnScreen(screenLocScratch)
        val left = screenLocScratch[0].toFloat()
        val top = screenLocScratch[1].toFloat()
        if (rawX < left || rawX > left + daySwipeContainer.width || rawY < top || rawY > top + daySwipeContainer.height) {
            return false
        }
        val delta = if (dx > 0f) -1 else 1
        return findAdjacentPlayableDayIndex(delta) >= 0
    }

    fun setVisible(visible: Boolean) {
        isVisible = visible
        root.visibility = if (visible) View.VISIBLE else View.GONE
        if (!visible) {
            pendingScrollMode = null
            cancelDayFlipAnimations()
            tipIcon.stopAnimation()
        }
        syncVisiblePlayingBars()
    }

    fun setCompact(isCompact: Boolean) {
        if (compact == isCompact) return
        compact = isCompact
        dayLabelView.setTextSize(TypedValue.COMPLEX_UNIT_SP, dayBarTextSp())
        dayLabelView.lockCjkSingleLineMinHeight()
        for (i in 0 until listView.childCount) {
            val holder = listView.getChildAt(i).tag as? RowHolder ?: continue
            applyHolderDensity(holder)
        }
    }

    fun applyTheme(palette: ThemePalette) {
        liveDotSpan.color = palette.brand
        headerTitleView.setTextColor(palette.textSection)
        headerTagView.setTextColor(palette.textSection)
        headerLiveAction?.setTextColor(palette.brand)
        dayLabelView.setTextColor(palette.textOption)
        tipIcon.setColor(palette.textMuted)
        tipView.setTextColor(palette.textMuted)
        syncDayBar(animateDelta = 0)
        for (i in 0 until listView.childCount) {
            val holder = listView.getChildAt(i).tag as? RowHolder ?: continue
            applyHolderTheme(holder, palette)
        }
        refreshVisibleRows()
        bodyHost.invalidate()
    }

    fun destroy() {
        isVisible = false
        root.visibility = View.GONE
        cancelDayFlipAnimations()
        tipIcon.stopAnimation()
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
        dayBar.visibility = View.GONE
        boundPid = null
        boundGuide = null
        focusedIndex = -1
        listAdapter.notifyDataSetChanged()
    }

    private fun cancelDayFlipAnimations() {
        listView.animate().cancel()
        listView.translationX = 0f
        listView.alpha = 1f
        dayLabelView.animate().cancel()
        dayLabelView.translationX = 0f
        dayLabelView.alpha = 1f
        dayPrevArrow.animate().cancel()
        dayPrevArrow.stopAnimation()
        dayPrevArrow.scaleX = 1f
        dayPrevArrow.scaleY = 1f
        dayNextArrow.animate().cancel()
        dayNextArrow.stopAnimation()
        dayNextArrow.scaleX = 1f
        dayNextArrow.scaleY = 1f
    }

    private fun snapBackDayDrag() {
        listView.animate().cancel()
        listView.animate()
            .translationX(0f)
            .alpha(1f)
            .setDuration(DAY_SWIPE_SNAP_BACK_MS)
            .setInterpolator(Motion.FLUID_SPRING)
            .start()
        dayLabelView.animate().cancel()
        dayLabelView.animate()
            .translationX(0f)
            .alpha(1f)
            .setDuration(DAY_SWIPE_SNAP_BACK_MS)
            .setInterpolator(Motion.FLUID_SPRING)
            .start()
    }

    /** 打开页面还没数据时 */
    fun showLoading(channelName: String) {
        bindHeader(channelName, inCatchup = false)
        showTip("正在获取节目单…", KubaiIcons.CALENDAR_DAYS)
    }

    /** 节目单取不到，或者这个频道根本不支持回看；[message] 可以换成更具体的一句话 */
    fun showUnavailable(channelName: String, unsupported: Boolean, message: String? = null) {
        bindHeader(channelName, inCatchup = false, catchupSupported = !unsupported)
        showTip(
            text = message ?: if (unsupported) "该频道暂不支持回看" else "节目单加载失败，请稍后再试",
            icon = if (unsupported) KubaiIcons.CALENDAR_X else KubaiIcons.CIRCLE_ALERT,
        )
    }

    private fun showTip(text: String, icon: KubaiIconSpec) {
        boundPid = null
        boundGuide = null
        hasLiveRow = false
        focusedIndex = -1
        activeDayIndex = -1
        dayBuckets.clear()
        dayBar.visibility = View.GONE
        if (entries.isNotEmpty()) {
            entries.clear()
            listAdapter.notifyDataSetChanged()
        }
        listView.visibility = View.GONE
        tipView.text = text
        tipIcon.setIcon(icon)
        tipContainer.visibility = View.VISIBLE
        if (isVisible) tipIcon.play()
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
        if (sameChannel && boundGuide === guide && hasLiveRow == wantLiveRow && dayBuckets.isNotEmpty()) {
            updateExistingRows(guide, now, watching, onAir, resetFocus = resetFocus, scrollToFocus = scrollToFocus)
            return
        }

        val wasEmpty = entries.isEmpty()
        val prevFocusedStartAt = if (sameChannel && !resetFocus) {
            entries.getOrNull(focusedIndex)?.program?.startAt
        } else {
            null
        }
        boundPid = pid
        boundGuide = guide
        hasLiveRow = wantLiveRow

        val cal = Calendar.getInstance(timeZone).apply { timeInMillis = now * 1000L }
        val todayKey = calendarDayKey(cal)
        cal.add(Calendar.DAY_OF_YEAR, -1)
        val yesterdayKey = calendarDayKey(cal)

        entries.clear()
        dayBuckets.clear()
        activeDayIndex = -1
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
            val row = ProgramRow(
                program = program,
                isLiveRow = false,
                clockText = formatProgramClock(program.startAt, timeZone),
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
        val (dayIdx, rowIdx) = resolveInitialFocus(watching, prevFocusedStartAt, onAir)
        activeDayIndex = dayIdx
        if (dayIdx in dayBuckets.indices) {
            entries.addAll(dayBuckets[dayIdx].rows)
        }
        focusedIndex = rowIdx
        syncDayBar(animateDelta = 0)

        tipIcon.stopAnimation()
        tipContainer.visibility = View.GONE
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

    private fun buildLiveRow(): ProgramRow = ProgramRow(
        program = null,
        isLiveRow = true,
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
        for (bucket in dayBuckets) {
            for (row in bucket.rows) {
                row.syncState(guide.channelPlayable, now, watching, onAir)
            }
        }
        val currentRowValid = entries.getOrNull(focusedIndex)?.selectable == true
        if (resetFocus || !currentRowValid) {
            val (dayIdx, rowIdx) = resolveInitialFocus(watching, prevFocusedStartAt = null, onAir = onAir)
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
            syncDayBar(animateDelta = 0)
            if (scrollToFocus || dayChanged || !selectOnTap) {
                requestScrollToFocused(smooth = false, scrollMode = SCROLL_CENTER)
            }
        } else {
            refreshVisibleRows()
            syncDayBar(animateDelta = 0)
            if (scrollToFocus) {
                requestScrollToFocused(smooth = false, scrollMode = SCROLL_CENTER)
            }
        }
    }

    private fun resolveInitialFocus(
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

    /** 上下键：跳到上一个/下一个可选行；触到当天头尾时自动平滑跨天，到 7 天尽头停住不循环 */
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
                val nextDay = findAdjacentPlayableDayIndex(delta)
                if (nextDay >= 0) {
                    switchDay(
                        targetDayIndex = nextDay,
                        focusLastSelectable = delta < 0,
                        animateDelta = delta,
                    )
                }
                return
            }
            if (entries[index].selectable) break
        }
        setFocus(index, smooth = true, scrollMode = SCROLL_CENTER)
    }

    /**
     * 按天跳转：切到上一天（[delta] < 0）或下一天（[delta] > 0）的第一档可选节目。
     * 跳过整天没有可选节目的日期，到头就停在原地。
     * @return 是否成功跳到了另一天；已经在尽头或无可跳日期时返回 false
     */
    fun stepDay(delta: Int): Boolean {
        if (delta == 0) return false
        val targetDay = findAdjacentPlayableDayIndex(delta)
        if (targetDay < 0) return false
        switchDay(targetDayIndex = targetDay, focusLastSelectable = false, animateDelta = delta)
        return true
    }

    private fun findAdjacentPlayableDayIndex(delta: Int): Int =
        findAdjacentPlayableDay(
            size = dayBuckets.size,
            currentDayIndex = activeDayIndex,
            delta = delta,
            hasSelectable = { idx -> dayBuckets[idx].rows.any { it.selectable } },
        )

    private fun switchDay(targetDayIndex: Int, focusLastSelectable: Boolean, animateDelta: Int) {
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
        syncDayBar(animateDelta = animateDelta)
        val scrollMode = if (focusLastSelectable) SCROLL_BOTTOM else SCROLL_TOP
        requestScrollToFocused(smooth = false, scrollMode = scrollMode)
        animateDayFlip(animateDelta)
    }

    private fun syncDayBar(animateDelta: Int) {
        val bucket = dayBuckets.getOrNull(activeDayIndex)
        if (bucket == null) {
            dayBar.visibility = View.GONE
            return
        }
        dayBar.visibility = View.VISIBLE
        dayLabelView.text = bucket.label
        val palette = OklchTheme.palette
        val hasPrev = findAdjacentPlayableDayIndex(-1) >= 0
        val hasNext = findAdjacentPlayableDayIndex(1) >= 0
        dayPrevArrow.setColor(if (hasPrev) palette.dayArrowEnabled else palette.dayArrowDisabled)
        dayNextArrow.setColor(if (hasNext) palette.dayArrowEnabled else palette.dayArrowDisabled)
        if (selectOnTap) {
            dayPrevArrow.isClickable = hasPrev
            dayNextArrow.isClickable = hasNext
            if (!hasPrev) {
                dayPrevArrow.scaleX = 1f
                dayPrevArrow.scaleY = 1f
            }
            if (!hasNext) {
                dayNextArrow.scaleX = 1f
                dayNextArrow.scaleY = 1f
            }
        }
        if (animateDelta != 0) {
            animateDayBar(animateDelta)
        }
    }

    private fun animateDayBar(delta: Int) {
        dayLabelView.animate().cancel()
        val shift = (if (delta > 0) 1 else -1) * context.dp(Spacing.MOTION_FLOAT_SHIFT).toFloat()
        dayLabelView.translationX = shift
        dayLabelView.alpha = DAY_FLIP_START_ALPHA
        dayLabelView.animate()
            .translationX(0f)
            .alpha(1f)
            .setDuration(DAY_FLIP_MS)
            .setInterpolator(Motion.FLUID_OUT)
            .start()
        val arrow = if (delta < 0) dayPrevArrow else dayNextArrow
        arrow.play()
    }

    private fun animateDayFlip(delta: Int) {
        listView.animate().cancel()
        val shift = (if (delta > 0) 1 else -1) * context.dp(Spacing.MOTION_PAGE_SHIFT).toFloat()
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
        val row = entries.getOrNull(focusedIndex) ?: return
        if (!row.selectable) return
        activateRow(row)
    }

    private fun activateRow(row: ProgramRow) {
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

    private fun bindHeader(channelName: String, inCatchup: Boolean, catchupSupported: Boolean = true) {
        headerTitleView.text = Typography.format(channelName.ifEmpty { "节目单" })
        val showLiveAction = selectOnTap && inCatchup
        headerLiveAction?.visibility = if (showLiveAction) View.VISIBLE else View.GONE
        val tagText = when {
            showLiveAction -> ""
            catchupSupported -> "7 天回看"
            channelName.isNotEmpty() -> "节目单"
            else -> ""
        }
        headerTagView.text = Typography.format(tagText)
        headerTagView.visibility = if (tagText.isEmpty()) View.GONE else View.VISIBLE
    }

    private fun bindProgramRowView(convertView: View?, row: ProgramRow, position: Int): View {
        val holder = (convertView?.tag as? RowHolder) ?: createRowView()
        val palette = OklchTheme.palette
        if (holder.appliedIsLight != palette.isLight) {
            applyHolderTheme(holder, palette)
        }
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

    private fun applyHolderTheme(holder: RowHolder, palette: ThemePalette) {
        holder.appliedIsLight = palette.isLight
        holder.playingBars.setColor(palette.brand)
        val focusBg = holder.focusBg
        if (focusBg != null) {
            val prevAlpha = focusBg.alpha
            focusBg.setGradientColors(palette.tvFocusTop, palette.tvFocusBottom)
            focusBg.setStrokeGradient(1, palette.tvFocusStrokeTop, palette.tvFocusStrokeBottom)
            focusBg.alpha = prevAlpha
        } else {
            val pressBg = pressFeedbackDrawable(
                context,
                palette,
                radiusDp = TV_FOCUS_RADIUS_DP,
                verticalInsetDp = PHONE_ROW_CARD_V_INSET_DP,
            )
            val activeBg = phonePlayingCardDrawable(
                context,
                palette,
                radiusDp = TV_FOCUS_RADIUS_DP,
                verticalInsetDp = PHONE_ROW_CARD_V_INSET_DP,
            )
            holder.phonePressBg = pressBg
            holder.phoneActiveBg = activeBg
            holder.root.background = if (holder.boundRow?.active == true) activeBg else pressBg
        }
    }

    /**
     * 清晰区分「遥控器当前焦点」与「正在播放/回看」两层状态：
     * - 电视：焦点行统一使用圆角焦点框 + 粗体；正在播/回看行用品牌红文字 + 音浪，
     *   与选台滚轮、设置页保持完全一致的语义秩序；
     * - 手机：没有遥控光标，正在看的行用轻盈顶光玻璃卡片 + 红字加粗 + 音浪，其余主字 / 弱化灰。
     */
    private fun applyRowStyle(holder: RowHolder, row: ProgramRow, focused: Boolean) {
        val palette = OklchTheme.palette
        holder.focusBg?.alpha = if (focused) 255 else 0
        if (selectOnTap) {
            val targetBg = if (row.active) holder.phoneActiveBg else holder.phonePressBg
            if (holder.root.background !== targetBg) holder.root.background = targetBg
        }

        val bold = if (selectOnTap) row.active || row.isLiveRow else focused || row.isLiveRow
        val titleColor = when {
            !row.selectable -> palette.textDisabled
            row.isLiveRow -> palette.textFocused
            row.active -> palette.brand
            focused -> palette.textFocused
            else -> palette.textOption
        }
        val timeColor = when {
            !row.selectable -> palette.textDisabled
            row.active -> palette.brandSub
            focused || row.isLiveRow -> palette.textSecondary
            else -> palette.textMuted
        }
        val statusColor = when {
            !row.selectable -> palette.textDisabled
            row.active -> palette.brand
            else -> palette.brandSub
        }
        holder.titleView.setTextColor(titleColor)
        holder.titleView.setTypeface(null, if (bold) Typeface.BOLD else Typeface.NORMAL)
        holder.timeView.setTextColor(timeColor)
        holder.statusView.setTextColor(statusColor)
        if (row.isLiveRow) holder.titleView.invalidate()

        if (row.active) {
            holder.playingBars.visibility = View.VISIBLE
            holder.playingBars.setRunning(isVisible)
        } else {
            holder.playingBars.setRunning(false)
            holder.playingBars.visibility = View.GONE
        }
        val statusGapPx = context.dp(
            if (row.active) Spacing.GUIDE_BARS_TO_STATUS_GAP else Spacing.GUIDE_TITLE_TO_STATUS_GAP,
        )
        (holder.statusView.layoutParams as? LinearLayout.LayoutParams)?.let { lp ->
            if (lp.marginStart != statusGapPx) {
                lp.marginStart = statusGapPx
                holder.statusView.layoutParams = lp
            }
        }
    }

    private fun refreshVisiblePosition(position: Int) {
        if (position !in entries.indices) return
        val childIndex = position - listView.firstVisiblePosition
        if (childIndex !in 0 until listView.childCount) return
        val holder = listView.getChildAt(childIndex).tag as? RowHolder ?: return
        val row = entries[position]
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
            val row = entries.getOrNull(first + i) ?: continue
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
            listView.setSelectionFromTop(focusedIndex, context.dp(Spacing.GUIDE_LIST_TOP_PAD))
            return
        }
        if (scrollMode == SCROLL_BOTTOM) {
            val offset = (viewportH - estimateRowHeightPx() - context.dp(Spacing.GUIDE_LIST_BOTTOM_PAD)).coerceAtLeast(0)
            listView.setSelectionFromTop(focusedIndex, offset)
            return
        }
        val childIndex = focusedIndex - listView.firstVisiblePosition
        if (childIndex in 0 until listView.childCount) {
            val child = listView.getChildAt(childIndex)
            val lookahead = child.height.coerceAtLeast(context.dp(Spacing.S36))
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
        return context.dp(Spacing.S40)
    }

    private fun dayBarTextSp(): Float = when {
        !selectOnTap -> TV_DAY_BAR_TEXT_SP
        compact -> COMPACT_DAY_BAR_TEXT_SP
        else -> PHONE_DAY_BAR_TEXT_SP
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
        return maxOf(context.dp(timeColWidthDp()), measured + context.dp(Spacing.GUIDE_TIME_SAFETY_PAD))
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
        val palette = OklchTheme.palette
        val timeView = context.singleLineText(timeTextSp(), palette.textMuted).apply {
            fontFeatureSettings = "tnum"
            lockCjkSingleLineMinHeight()
        }
        val titleView = context.singleLineText(titleTextSp(), palette.textOption, ellipsizeEnd = true).apply {
            lockCjkSingleLineMinHeight(reserveBold = true)
        }
        val playingBars = PlayingBarsView(context, palette.brand).apply {
            visibility = View.GONE
        }
        val statusView = context.singleLineText(statusTextSp(), palette.brandSub).apply {
            lockCjkSingleLineMinHeight()
        }
        val vPad = context.dp(if (compact) Spacing.GUIDE_ROW_V_PAD_COMPACT else Spacing.GUIDE_ROW_V_PAD)
        val timeWidth = timeColWidthPx()
        val focusBg = if (selectOnTap) null else tvFocusCardDrawable(context, palette).apply { alpha = 0 }
        val phonePressBg = if (selectOnTap) {
            pressFeedbackDrawable(
                context,
                palette,
                radiusDp = TV_FOCUS_RADIUS_DP,
                verticalInsetDp = PHONE_ROW_CARD_V_INSET_DP,
            )
        } else {
            null
        }
        val phoneActiveBg = if (selectOnTap) {
            phonePlayingCardDrawable(
                context,
                palette,
                radiusDp = TV_FOCUS_RADIUS_DP,
                verticalInsetDp = PHONE_ROW_CARD_V_INSET_DP,
            )
        } else {
            null
        }
        val rowRoot = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isBaselineAligned = false
            isClickable = true
            isFocusable = false
            layoutParams = AbsListView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
            setPadding(context.dp(Spacing.GUIDE_ROW_H_PAD), vPad, context.dp(Spacing.GUIDE_ROW_H_PAD), vPad)
            background = focusBg ?: phonePressBg
            attachTouchPressScale(0.97f)
            addView(timeView, LinearLayout.LayoutParams(timeWidth, ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(
                titleView,
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginStart = context.dp(Spacing.GUIDE_TIME_TO_TITLE_GAP)
                },
            )
            addView(
                playingBars,
                LinearLayout.LayoutParams(
                    context.dp(PLAYING_BARS_SIZE_DP),
                    context.dp(PLAYING_BARS_SIZE_DP),
                ).apply {
                    marginStart = context.dp(Spacing.GUIDE_TITLE_TO_STATUS_GAP)
                    bottomMargin = context.dp(1)
                },
            )
            addView(
                statusView,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { marginStart = context.dp(Spacing.GUIDE_BARS_TO_STATUS_GAP) },
            )
        }
        val holder = RowHolder(
            root = rowRoot,
            focusBg = focusBg,
            phonePressBg = phonePressBg,
            phoneActiveBg = phoneActiveBg,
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
        val vPad = context.dp(if (compact) Spacing.GUIDE_ROW_V_PAD_COMPACT else Spacing.GUIDE_ROW_V_PAD)
        holder.root.setPadding(context.dp(Spacing.GUIDE_ROW_H_PAD), vPad, context.dp(Spacing.GUIDE_ROW_H_PAD), vPad)
        holder.timeView.setTextSize(TypedValue.COMPLEX_UNIT_SP, timeTextSp())
        holder.timeView.lockCjkSingleLineMinHeight()
        val width = timeColWidthPx()
        (holder.timeView.layoutParams as? LinearLayout.LayoutParams)?.let { lp ->
            if (lp.width != width) {
                lp.width = width
                holder.timeView.layoutParams = lp
            }
        }
        holder.titleView.setTextSize(TypedValue.COMPLEX_UNIT_SP, titleTextSp())
        holder.titleView.lockCjkSingleLineMinHeight(reserveBold = true)
        holder.statusView.setTextSize(TypedValue.COMPLEX_UNIT_SP, statusTextSp())
        holder.statusView.lockCjkSingleLineMinHeight()
    }

    internal companion object {
        private const val SCROLL_CENTER = 0
        private const val SCROLL_TOP = 1
        private const val SCROLL_BOTTOM = -1
        private const val FOCUS_SCROLL_MS = 120
        private const val DAY_FLIP_START_ALPHA = 0.65f
        private const val DAY_FLIP_MS = 180L
        private const val DAY_SWIPE_SNAP_BACK_MS = 160L
        private const val DAY_ARROW_ICON_DP = 14
        private const val GUIDE_TIP_ICON_DP = 36
        private const val DAY_SWIPE_DOMINANCE = 1.15f
        private const val DAY_SWIPE_COMMIT_FRACTION = 0.2f
        private const val DAY_SWIPE_FLING_VELOCITY_DP = 320f
        private const val DAY_SWIPE_DAMPING = 0.45f
        private const val DAY_LABEL_DRAG_DAMPING = 0.2f
        private const val DAY_SWIPE_EDGE_DAMPING = 0.14f
        private const val WATCHING_TEXT = "回看中"
        private const val ON_AIR_TEXT = "直播中"
        private const val UNPLAYABLE_TEXT = "不可回看"
        private const val SECTION_TEXT_SP = 13f
        private const val TV_SECTION_TEXT_SP = 14f
        private const val TV_DAY_BAR_TEXT_SP = 15f
        private const val PHONE_DAY_BAR_TEXT_SP = 14f
        private const val COMPACT_DAY_BAR_TEXT_SP = 13f
        private const val TIME_TEXT_SP = 13f
        private const val TV_TIME_TEXT_SP = 14f
        private const val COMPACT_TIME_TEXT_SP = 12f
        private const val TITLE_TEXT_SP = 15.5f
        private const val TV_TITLE_TEXT_SP = 16.5f
        private const val COMPACT_TITLE_TEXT_SP = 14f
        private const val STATUS_TEXT_SP = 11.5f
        private const val TV_STATUS_TEXT_SP = 12.5f
        private const val COMPACT_STATUS_TEXT_SP = 11f
        private const val TIME_COL_WIDTH_DP = 44
        private const val TV_TIME_COL_WIDTH_DP = 48
        private const val COMPACT_TIME_COL_WIDTH_DP = 40
        private const val PLAYING_BARS_SIZE_DP = 12
        private val WEEK_DAY_NAMES = arrayOf("日", "一", "二", "三", "四", "五", "六")

        /** 按各节目自身时间戳读取时区偏移，避免跨夏令时（DST）7 天列表显示偏 1 小时 */
        internal fun formatProgramClock(startAtSec: Long, timeZone: TimeZone): String =
            ChannelDrawer.formatClock(startAtSec, timeZone.getOffset(startAtSec * 1000L))

        /** 手机端横滑切天提交判定：拖过宽度 20% 或同向甩动速度达标即切换 */
        internal fun shouldCommitDaySwipe(
            dxPx: Float,
            velocityXPx: Float,
            widthPx: Int,
            flingThresholdPx: Float,
        ): Boolean {
            if (dxPx == 0f || widthPx <= 0) return false
            if (abs(dxPx) >= widthPx * DAY_SWIPE_COMMIT_FRACTION) return true
            return dxPx * velocityXPx > 0f && abs(velocityXPx) >= flingThresholdPx
        }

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
