package com.zentv.app

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.StateListDrawable
import android.os.Build
import android.os.Handler
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import android.text.style.CharacterStyle
import android.text.style.UpdateAppearance
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.SoundEffectConstants
import android.view.VelocityTracker
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView

/** 电视端单行焦点卡片圆角（设置页 / 节目单共用） */
internal const val TV_FOCUS_RADIUS_DP = 14

/** 电视端频道滚轮焦点卡片圆角：外圆角 20dp − 四边等距内边距 12dp = 8dp 缩略图圆角，严格同心 */
internal const val CHANNEL_FOCUS_RADIUS_DP = 20

/** 手机端列表行卡片上下内缩：与相邻行间保留 4dp 轻呼吸缝 */
internal const val PHONE_ROW_CARD_V_INSET_DP = 2

private const val EMPTY_STATE_ICON_DP = 36

/** 可就地改色的局部文字 Span：切换主题或停靠插值时只改 [color] 并重绘，零 Spannable 重建开销。 */
internal class DynamicColorSpan(var color: Int) : CharacterStyle(), UpdateAppearance {
    override fun updateDrawState(tp: TextPaint) {
        tp.color = color
    }
}

fun Context.dp(value: Int): Int =
    (value * resources.displayMetrics.density).toInt()

internal fun Context.dpF(value: Float): Float =
    value * resources.displayMetrics.density

internal fun Context.spPx(value: Float): Float =
    TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, value, resources.displayMetrics)

/** 全应用共享的 `sans-serif-medium` 字重单例，避免多处重复创建。 */
internal val MEDIUM_TYPEFACE: Typeface by lazy {
    Typeface.create("sans-serif-medium", Typeface.NORMAL)
}

internal fun Handler.reschedule(runnable: Runnable, delayMs: Long) {
    removeCallbacks(runnable)
    postDelayed(runnable, delayMs)
}

internal fun KeyEvent.isConfirmKey(): Boolean =
    keyCode == KeyEvent.KEYCODE_DPAD_CENTER ||
        keyCode == KeyEvent.KEYCODE_ENTER ||
        keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER

internal fun KeyEvent.isUpNavKey(): Boolean =
    keyCode == KeyEvent.KEYCODE_DPAD_UP || keyCode == KeyEvent.KEYCODE_CHANNEL_UP

internal fun KeyEvent.isDownNavKey(): Boolean =
    keyCode == KeyEvent.KEYCODE_DPAD_DOWN || keyCode == KeyEvent.KEYCODE_CHANNEL_DOWN

/**
 * 按屏幕绝对坐标（rawX/rawY）采样的轻量 [VelocityTracker] 包装：
 * 复用原 [MotionEvent] 就地 `offsetLocation` 零对象分配，避免移动中的面板用相对坐标算错甩动速度。
 */
internal class RawVelocityTracker {
    private var tracker: VelocityTracker? = null

    fun begin(ev: MotionEvent) {
        recycle()
        tracker = VelocityTracker.obtain()
        add(ev)
    }

    fun add(ev: MotionEvent) {
        val t = tracker ?: return
        val dx = ev.rawX - ev.x
        val dy = ev.rawY - ev.y
        if (dx != 0f || dy != 0f) ev.offsetLocation(dx, dy)
        t.addMovement(ev)
        if (dx != 0f || dy != 0f) ev.offsetLocation(-dx, -dy)
    }

    fun xVelocity(units: Int = 1000, maxVelocity: Float = Float.MAX_VALUE): Float {
        val t = tracker ?: return 0f
        t.computeCurrentVelocity(units, maxVelocity)
        return t.xVelocity
    }

    fun yVelocity(units: Int = 1000, maxVelocity: Float = Float.MAX_VALUE): Float {
        val t = tracker ?: return 0f
        t.computeCurrentVelocity(units, maxVelocity)
        return t.yVelocity
    }

    fun recycle() {
        tracker?.recycle()
        tracker = null
    }
}

/** 硬件特性在进程生命周期内不变，缓存一次避免按键音效/浮层刷新热路径反复走 PackageManager Binder IPC */
@Volatile
private var cachedHardwareTv: Boolean? = null

/**
 * 是不是电视（盒子、电视一体机）：主要靠遥控器操作。
 *
 * 不能只看有没有触屏：电视和不少盒子也声明了触屏，遥控器才是主要操作方式；
 * 没有触屏的设备也只能靠遥控器或按键操作。
 */
fun Context.isTv(): Boolean {
    val hwTv = cachedHardwareTv ?: (
        !packageManager.hasSystemFeature(PackageManager.FEATURE_TOUCHSCREEN) ||
            packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK)
        ).also { cachedHardwareTv = it }
    return hwTv || runsTelevisionInterface()
}

/** 系统是不是按电视界面在跑（桌面、设置都是电视那一套） */
private fun Context.runsTelevisionInterface(): Boolean =
    resources.configuration.uiMode and Configuration.UI_MODE_TYPE_MASK == Configuration.UI_MODE_TYPE_TELEVISION

/** 电视端遥控器按键音效：遵循系统按键音设置，手机端不额外发声 */
fun View.playTvSound(soundConstant: Int = SoundEffectConstants.CLICK) {
    if (context.isTv()) {
        playSoundEffect(soundConstant)
    }
}

/** 手机端刻度微震动（滚轮过格、手势跨过阈值、亮度/音量触边）；电视无马达直接忽略 */
fun View.hapticTick() {
    if (!context.isTv()) {
        performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
    }
}

/** 手机端轻确认震动（设置项生效）；遵循系统触感反馈开关 */
fun View.hapticConfirm() {
    if (context.isTv()) return
    val constant = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        HapticFeedbackConstants.CONFIRM
    } else {
        HapticFeedbackConstants.KEYBOARD_TAP
    }
    performHapticFeedback(constant)
}

private val PRESS_ANIM_TAG_KEY = R.string.app_name
private val DEFAULT_PRESS_SCALE_LISTENER = createPressScaleListener(0.97f)

@SuppressLint("ClickableViewAccessibility")
private fun createPressScaleListener(
    pressedScale: Float,
    onPressDown: (() -> Unit)? = null,
): View.OnTouchListener =
    View.OnTouchListener { v, event ->
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (!v.isClickable) return@OnTouchListener false
                onPressDown?.invoke()
                v.setTag(PRESS_ANIM_TAG_KEY, true)
                v.animate().cancel()
                v.animate()
                    .scaleX(pressedScale)
                    .scaleY(pressedScale)
                    .setDuration(Motion.PRESS_DOWN_MS)
                    .setInterpolator(Motion.FLUID_OUT)
                    .start()
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                val wasPressed = v.getTag(PRESS_ANIM_TAG_KEY) == true
                if (wasPressed || v.scaleX != 1f || v.scaleY != 1f) {
                    if (wasPressed) v.setTag(PRESS_ANIM_TAG_KEY, null)
                    v.animate().cancel()
                    if (v.scaleX != 1f || v.scaleY != 1f) {
                        v.animate()
                            .scaleX(1f)
                            .scaleY(1f)
                            .setDuration(Motion.PRESS_UP_MS)
                            .setInterpolator(Motion.FLUID_SPRING)
                            .start()
                    }
                }
            }
        }
        false
    }

/** 手机端按压微缩放阻尼反馈；默认 0.97f 共享单例监听器，可选 [onPressDown] 在按下瞬间抢跑预热 */
@SuppressLint("ClickableViewAccessibility")
fun View.attachTouchPressScale(
    pressedScale: Float = 0.97f,
    onPressDown: (() -> Unit)? = null,
) {
    if (context.isTv()) return
    setOnTouchListener(
        if (pressedScale == 0.97f && onPressDown == null) {
            DEFAULT_PRESS_SCALE_LISTENER
        } else {
            createPressScaleListener(pressedScale, onPressDown)
        },
    )
}

internal fun Context.singleLineText(
    sizeSp: Float,
    color: Int,
    bold: Boolean = false,
    ellipsizeEnd: Boolean = false,
    includePad: Boolean = false,
): TextView = TextView(this).apply {
    setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp)
    setTextColor(color)
    if (bold) setTypeface(typeface, Typeface.BOLD)
    if (!includePad) includeFontPadding = false
    gravity = Gravity.START or Gravity.CENTER_VERTICAL
    maxLines = 1
    if (ellipsizeEnd) ellipsize = TextUtils.TruncateAt.END
}

/** 兼容 API 21–35 的单行样本 [StaticLayout] 构建器（`UiExt` 与 [Typography] 共用）。 */
internal fun buildSingleLineStaticLayout(
    text: CharSequence,
    paint: TextPaint,
    includePad: Boolean = false,
    lineSpacingExtra: Float = 0f,
    lineSpacingMultiplier: Float = 1f,
    useFallbackLineSpacing: Boolean = true,
    minimumFontMetrics: Paint.FontMetrics? = null,
    useBoundsForWidth: Boolean = false,
): StaticLayout =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
        StaticLayout.Builder.obtain(text, 0, text.length, paint, Int.MAX_VALUE / 2)
            .setIncludePad(includePad)
            .setLineSpacing(lineSpacingExtra, lineSpacingMultiplier)
            .apply {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    setUseLineSpacingFromFallbacks(useFallbackLineSpacing)
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
                    if (minimumFontMetrics != null) setMinimumFontMetrics(minimumFontMetrics)
                    if (useBoundsForWidth) setUseBoundsForWidth(true)
                }
            }
            .build()
    } else {
        @Suppress("DEPRECATION")
        StaticLayout(
            text,
            paint,
            Int.MAX_VALUE / 2,
            Layout.Alignment.ALIGN_NORMAL,
            lineSpacingMultiplier,
            lineSpacingExtra,
            includePad,
        )
    }

private fun TextView.buildSampleLayout(sample: CharSequence): StaticLayout =
    buildSingleLineStaticLayout(
        text = sample,
        paint = paint,
        includePad = includeFontPadding,
        lineSpacingExtra = lineSpacingExtra,
        lineSpacingMultiplier = lineSpacingMultiplier,
        useFallbackLineSpacing = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) isFallbackLineSpacing else true,
        minimumFontMetrics = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
            minimumFontMetrics
        } else {
            null
        },
        useBoundsForWidth = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
            useBoundsForWidth
        } else {
            false
        },
    )

/**
 * 测量当前画笔与内边距下单行中日韩混排真实行高（与系统 TextView StaticLayout 排版完全一致）；
 * [reserveBold] 为真时兼顾粗体字重度量，避免焦点切换字重触发重排跳动。
 */
internal fun TextView.cjkSingleLineHeight(reserveBold: Boolean = false): Int {
    val sample = Typography.format("国A")
    var lineHeight = buildSampleLayout(sample).height
    if (reserveBold && typeface?.isBold != true) {
        val savedTypeface = paint.typeface
        paint.typeface = Typeface.create(savedTypeface, Typeface.BOLD)
        lineHeight = maxOf(lineHeight, buildSampleLayout(sample).height)
        paint.typeface = savedTypeface
    }
    return lineHeight + compoundPaddingTop + compoundPaddingBottom
}

/**
 * 计算当前画笔下单行汉字字面墨迹中心相对 TextView 几何中线（height / 2）的向下偏移像素：
 * 中文字体 ascent 顶部留白大于 descent 底部留白，与几何居中的胶囊/图标并排时用负值补偿即可让字面中心与胶囊中轴严格齐平。
 */
internal fun TextView.cjkInkCenterOffsetPx(): Float {
    val layout = buildSampleLayout("国")
    val boxHeight = layout.height.toFloat()
    if (boxHeight <= 0f) return 0f
    val baseline = layout.getLineBaseline(0).toFloat()
    val bounds = Rect()
    paint.getTextBounds("国", 0, 1, bounds)
    val inkCenter = baseline + (bounds.top + bounds.bottom) * 0.5f
    return inkCenter - boxHeight * 0.5f
}

/** 锁定单行中日韩混排最小高度，消除纯英文/数字（Roboto 度量）与含中文文案（CJK 度量）切换时的行高跳动 */
internal fun TextView.lockCjkSingleLineMinHeight(reserveBold: Boolean = false): Int {
    val h = cjkSingleLineHeight(reserveBold = reserveBold)
    if (minimumHeight != h) minimumHeight = h
    return h
}

internal fun Context.panelTipText(
    hPadDp: Int,
    topPadDp: Int,
    bottomPadDp: Int,
    includePad: Boolean = false,
): TextView = TextView(this).apply {
    setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
    setTextColor(OklchTheme.palette.textMuted)
    if (!includePad) includeFontPadding = false
    setLineSpacing(0f, 1.35f)
    setPadding(dp(hPadDp), dp(topPadDp), dp(hPadDp), dp(bottomPadDp))
}

/** 取消视图属性动画并归零缩放（可选归零位移），避免复用或销毁后停留在按压/撞墙中间态。 */
internal fun View.resetMotionTransform(resetTranslation: Boolean = false) {
    animate().cancel()
    scaleX = 1f
    scaleY = 1f
    if (resetTranslation) {
        translationX = 0f
        translationY = 0f
    }
}

internal class PanelEmptyState(
    val root: LinearLayout,
    val icon: KubaiIconView,
    val label: TextView,
)

/** 面板空状态/提示块（36dp Kubai 图标 + 居中提示文案），供空收藏页与节目单占位页共用。 */
internal fun Context.createPanelEmptyState(
    iconSpec: KubaiIconSpec,
    iconColor: Int = OklchTheme.palette.textMuted,
    topPadDp: Int = Spacing.S0,
    bottomPadDp: Int = Spacing.S0,
    text: CharSequence = "",
): PanelEmptyState {
    val icon = KubaiIconView(this, iconSpec, strokeUnits = 1.6f).apply {
        setColor(iconColor)
    }
    val label = panelTipText(Spacing.S0, Spacing.S0, Spacing.S0).apply {
        gravity = Gravity.CENTER
        if (text.isNotEmpty()) this.text = text
    }
    val iconSize = dp(EMPTY_STATE_ICON_DP)
    val root = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER_HORIZONTAL
        clipChildren = false
        setPadding(dp(Spacing.EMPTY_STATE_H_PAD), dp(topPadDp), dp(Spacing.EMPTY_STATE_H_PAD), dp(bottomPadDp))
        addView(
            icon,
            LinearLayout.LayoutParams(iconSize, iconSize).apply {
                bottomMargin = dp(Spacing.EMPTY_STATE_ICON_GAP)
            },
        )
        addView(
            label,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
        )
        visibility = View.GONE
    }
    return PanelEmptyState(root, icon, label)
}

internal fun roundedFill(color: Int, radiusPx: Float): ContinuousRoundedDrawable =
    ContinuousRoundedDrawable().apply {
        setColor(color)
        cornerRadius = radiusPx
    }

internal fun ContinuousRoundedDrawable.applyTvFocusTheme(palette: ThemePalette) {
    setGradientColors(palette.tvFocusTop, palette.tvFocusBottom)
    setStrokeGradient(1, palette.tvFocusStrokeTop, palette.tvFocusStrokeBottom)
}

internal fun ContinuousRoundedDrawable.applyPhonePlayingTheme(palette: ThemePalette) {
    setGradientColors(
        Oklch.scaleAlpha(palette.tvFocusTop, 0.78f),
        Oklch.scaleAlpha(palette.tvFocusBottom, 0.78f),
    )
    setStrokeGradient(
        1,
        Oklch.scaleAlpha(palette.tvFocusStrokeTop, 0.80f),
        Oklch.scaleAlpha(palette.tvFocusStrokeBottom, 0.80f),
    )
}

internal fun ContinuousRoundedDrawable.applyHudPillTheme(palette: ThemePalette) {
    setGradientColors(palette.hudPillTop, palette.hudPillBottom)
    setStroke(1, palette.hudPillStroke)
}

internal fun tvFocusCardDrawable(
    context: Context,
    palette: ThemePalette = OklchTheme.palette,
    radiusDp: Int = TV_FOCUS_RADIUS_DP,
): ContinuousRoundedDrawable = ContinuousRoundedDrawable().apply {
    cornerRadius = context.dp(radiusDp).toFloat()
    applyTvFocusTheme(palette)
}

/**
 * 手机端列表行/选项格背景组合（按压态反馈 + 可选当前播放态玻璃高亮卡）：
 * 切换主题或紧凑密度改圆角时全部就地修改，零 Drawable 重建分配。
 */
internal class PhoneRowBackgrounds(
    context: Context,
    palette: ThemePalette = OklchTheme.palette,
    radiusDp: Int = TV_FOCUS_RADIUS_DP,
    verticalInsetDp: Int = PHONE_ROW_CARD_V_INSET_DP,
    includeActive: Boolean = true,
) {
    private val radiusPx = context.dp(radiusDp).toFloat()
    private val insetPx = context.dp(verticalInsetDp)
    private val pressFill: ContinuousRoundedDrawable = roundedFill(palette.pressFill, radiusPx).apply {
        verticalInsetPx = insetPx
    }
    val press: StateListDrawable = StateListDrawable().apply {
        addState(intArrayOf(android.R.attr.state_pressed), pressFill)
        addState(intArrayOf(), ColorDrawable(Color.TRANSPARENT))
    }
    val active: ContinuousRoundedDrawable? = if (includeActive) {
        ContinuousRoundedDrawable().apply {
            cornerRadius = radiusPx
            verticalInsetPx = insetPx
            applyPhonePlayingTheme(palette)
        }
    } else {
        null
    }

    fun backgroundFor(isActive: Boolean): Drawable =
        if (isActive && active != null) active else press

    fun setCornerRadius(radiusPx: Float) {
        pressFill.cornerRadius = radiusPx
        active?.cornerRadius = radiusPx
    }

    fun applyTheme(palette: ThemePalette) {
        pressFill.setColor(palette.pressFill)
        active?.applyPhonePlayingTheme(palette)
    }
}

internal fun hudPillDrawable(
    radiusPx: Float,
    palette: ThemePalette = OklchTheme.palette,
): ContinuousRoundedDrawable = ContinuousRoundedDrawable().apply {
    cornerRadius = radiusPx
    applyHudPillTheme(palette)
}

/**
 * 抽屉面板上的上下渐隐遮罩绘制器：用 SRC_OVER 直绘两条渐变矩形替代系统 `isVerticalFadingEdgeEnabled`
 * 的 DST_OUT 离屏 FBO，避免音浪 60fps 局部刷新时老盒子每秒 60 次整面板离屏合成。
 * 透明端使用同 RGB 零透明度（`fadeColor and 0x00FFFFFF`），防止浅色面板渐隐带中段发灰脏污。
 */
internal class EdgeFadeHelper(private val fadePx: Int) {
    private val topPaint = Paint()
    private val bottomPaint = Paint()
    private var cachedHeight = -1
    private var cachedColor = 0

    fun draw(
        canvas: Canvas,
        width: Int,
        height: Int,
        showTop: Boolean,
        showBottom: Boolean,
        fadeColor: Int = OklchTheme.palette.drawerBg,
    ) {
        if (width <= 0 || height <= 0 || fadePx <= 0 || (!showTop && !showBottom)) return
        val band = fadePx.coerceAtMost(height / 2)
        if (band <= 0) return
        if (height != cachedHeight || fadeColor != cachedColor) {
            cachedHeight = height
            cachedColor = fadeColor
            val transparentSameRgb = fadeColor and 0x00FFFFFF
            topPaint.shader = LinearGradient(
                0f,
                0f,
                0f,
                band.toFloat(),
                fadeColor,
                transparentSameRgb,
                Shader.TileMode.CLAMP,
            )
            bottomPaint.shader = LinearGradient(
                0f,
                (height - band).toFloat(),
                0f,
                height.toFloat(),
                transparentSameRgb,
                fadeColor,
                Shader.TileMode.CLAMP,
            )
        }
        if (showTop) canvas.drawRect(0f, 0f, width.toFloat(), band.toFloat(), topPaint)
        if (showBottom) canvas.drawRect(0f, (height - band).toFloat(), width.toFloat(), height.toFloat(), bottomPaint)
    }
}

/** 全屏沉浸式，手机和电视盒子通用；API 28~34 放行短边挖孔区避免画面留黑边。 */
fun Activity.hideSystemBars() {
    if (Build.VERSION.SDK_INT in Build.VERSION_CODES.P..Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
        val attrs = window.attributes
        if (attrs.layoutInDisplayCutoutMode != WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES) {
            attrs.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            window.attributes = attrs
        }
    }
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            @Suppress("DEPRECATION")
            window.setDecorFitsSystemWindows(false)
        }
        window.insetsController?.apply {
            hide(WindowInsets.Type.systemBars())
            systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    } else {
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = (
            View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                or View.SYSTEM_UI_FLAG_FULLSCREEN
                or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
            )
    }
}
