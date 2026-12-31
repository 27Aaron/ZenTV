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
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.text.Layout
import android.text.StaticLayout
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.SoundEffectConstants
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.widget.TextView

// 全应用共享四色体系：纯黑 #000000、品牌红 #FF4D4F、纯白 #FFFFFF、中性灰
internal const val BRAND_RED = 0xFFFF4D4F.toInt()
internal const val BRAND_RED_SUB = 0xCCFF4D4F.toInt()
internal const val GRAY_SUB = 0xFFC9C9C9.toInt()
internal const val GRAY_MUTED = 0xFF9A9A9A.toInt()
internal const val SECTION_TITLE_COLOR = 0xFF8C8C8C.toInt()
internal const val DISABLED_COLOR = 0xFF757575.toInt()

/** 电视端统一暗场微玻璃焦点卡片（选台滚轮 / 设置页 / 节目单共用）：自上而下柔和微光渐变 + 1px 暗银细边 */
internal const val TV_FOCUS_RADIUS_DP = 12
internal const val TV_FOCUS_TOP = 0x24FFFFFF
internal const val TV_FOCUS_BOTTOM = 0x14FFFFFF
internal const val TV_FOCUS_STROKE = 0x26FFFFFF

/** 全应用悬浮提示胶囊统一轻透烟熏微玻璃材质（底部提示卡 / 首次引导 / 亮度音量 HUD 共用） */
internal const val HUD_PILL_TOP = 0x8A2A2A2E.toInt()
internal const val HUD_PILL_BOTTOM = 0x991E1E22.toInt()
internal const val HUD_PILL_STROKE = 0x30FFFFFF

fun Context.dp(value: Int): Int =
    (value * resources.displayMetrics.density).toInt()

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

private fun TextView.buildSampleLayout(sample: CharSequence): StaticLayout =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
        StaticLayout.Builder.obtain(sample, 0, sample.length, paint, Int.MAX_VALUE / 2)
            .setIncludePad(includeFontPadding)
            .setLineSpacing(lineSpacingExtra, lineSpacingMultiplier)
            .apply {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    setUseLineSpacingFromFallbacks(isFallbackLineSpacing)
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
                    setMinimumFontMetrics(minimumFontMetrics)
                    setUseBoundsForWidth(useBoundsForWidth)
                }
            }
            .build()
    } else {
        @Suppress("DEPRECATION")
        StaticLayout(
            sample,
            paint,
            Int.MAX_VALUE / 2,
            Layout.Alignment.ALIGN_NORMAL,
            lineSpacingMultiplier,
            lineSpacingExtra,
            includeFontPadding,
        )
    }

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

internal fun Context.panelSectionHeader(
    hPadDp: Int,
    topPadDp: Int,
    bottomPadDp: Int,
    includePad: Boolean = false,
): TextView = singleLineText(13f, SECTION_TITLE_COLOR, includePad = includePad).apply {
    letterSpacing = 0.04f
    setPadding(dp(hPadDp), dp(topPadDp), dp(hPadDp), dp(bottomPadDp))
}

internal fun Context.panelTipText(
    hPadDp: Int,
    topPadDp: Int,
    bottomPadDp: Int,
    includePad: Boolean = false,
): TextView = TextView(this).apply {
    setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
    setTextColor(GRAY_MUTED)
    if (!includePad) includeFontPadding = false
    setLineSpacing(0f, 1.35f)
    setPadding(dp(hPadDp), dp(topPadDp), dp(hPadDp), dp(bottomPadDp))
}

internal fun roundedFill(color: Int, radiusPx: Float): GradientDrawable = GradientDrawable().apply {
    setColor(color)
    cornerRadius = radiusPx
}

internal fun tvFocusCardDrawable(context: Context, radiusDp: Int = TV_FOCUS_RADIUS_DP): GradientDrawable =
    GradientDrawable(
        GradientDrawable.Orientation.TOP_BOTTOM,
        intArrayOf(TV_FOCUS_TOP, TV_FOCUS_BOTTOM),
    ).apply {
        cornerRadius = context.dp(radiusDp).toFloat()
        setStroke(1, TV_FOCUS_STROKE)
    }

internal fun hudPillDrawable(radiusPx: Float): GradientDrawable =
    GradientDrawable(
        GradientDrawable.Orientation.TOP_BOTTOM,
        intArrayOf(HUD_PILL_TOP, HUD_PILL_BOTTOM),
    ).apply {
        cornerRadius = radiusPx
        setStroke(1, HUD_PILL_STROKE)
    }

/**
 * 纯黑面板上的上下渐隐遮罩绘制器：用 SRC_OVER 直绘两条渐变矩形替代系统 `isVerticalFadingEdgeEnabled`
 * 的 DST_OUT 离屏 FBO，避免音浪 60fps 局部刷新时老盒子每秒 60 次整面板离屏合成。
 */
internal class BlackEdgeFadeHelper(private val fadePx: Int) {
    private val topPaint = Paint()
    private val bottomPaint = Paint()
    private var cachedHeight = -1

    fun draw(canvas: Canvas, width: Int, height: Int, showTop: Boolean, showBottom: Boolean) {
        if (width <= 0 || height <= 0 || fadePx <= 0 || (!showTop && !showBottom)) return
        val band = fadePx.coerceAtMost(height / 2)
        if (band <= 0) return
        if (height != cachedHeight) {
            cachedHeight = height
            topPaint.shader = LinearGradient(
                0f,
                0f,
                0f,
                band.toFloat(),
                Color.BLACK,
                Color.TRANSPARENT,
                Shader.TileMode.CLAMP,
            )
            bottomPaint.shader = LinearGradient(
                0f,
                (height - band).toFloat(),
                0f,
                height.toFloat(),
                Color.TRANSPARENT,
                Color.BLACK,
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
