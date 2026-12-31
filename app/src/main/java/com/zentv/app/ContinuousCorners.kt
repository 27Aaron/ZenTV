package com.zentv.app

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.Shader
import android.graphics.drawable.Drawable
import android.widget.FrameLayout
import kotlin.math.min

/**
 * Apple 风格连续圆角（G2 曲率连续 / Squircle，对齐 iOS `CALayerCornerCurve.continuous`）路径算法：
 *
 * 每个转角按 20°-50°-20° 拆为三段三次贝塞尔曲线：
 * - 两端过渡段在距离顶点 `1.5287 × r` 处离开直边，起点三控制点共线（曲率严格为 0），
 *   单调平滑爬升至中心圆弧曲率，消除标准圆角直边接圆弧的视觉折角感；
 * - 控件短边不足以完整展开过渡段（接近胶囊或正圆）时，按 `20°-50°-20°` 同切线角向标准圆弧线性插值，
 *   全区间 G1 切线零误差且严格凸，最终平滑退化为标准半圆端帽；
 * - 全程仅做乘加与 `cubicTo`，无三角函数与运行时对象分配，老旧电视盒子逐帧动画同样零负担。
 */
internal object ContinuousCorners {

    /** 完整连续圆角离开直边的距离倍数（与 iOS `UIBezierPath` 一致） */
    const val LEAD_FACTOR = 1.528665f

    // 精确 G2 Apple 连续圆角控制点（归一化 r = 1，角顶原点，20°-50°-20° 分段）
    private const val A0_X = 1.528665f
    private const val A1_X = 1.099369f
    private const val A2_X = 0.845588f
    private const val A3_X = 0.628773f
    private const val A3_Y = 0.078914f
    private const val A4_X = 0.373228f
    private const val A4_Y = 0.171925f

    // 同角度切分（20°-50°-20°）标准圆弧控制点（切线角与上方完全一致）
    private const val C0_X = 1f
    private const val C1_X = 0.883348f
    private const val C2_X = 0.767596f
    private const val C2_Y = 0.02041f
    private const val C3_X = 0.65798f
    private const val C3_Y = 0.060307f
    private const val C4_X = 0.380213f
    private const val C4_Y = 0.161406f

    /**
     * 计算当前矩形与圆角半径下的有效连续平滑度（`0f` = 标准圆弧胶囊，`1f` = 完整 Apple G2 连续圆角）。
     */
    fun effectiveSmoothing(width: Float, height: Float, radius: Float): Float {
        val minHalf = min(width, height) * 0.5f
        if (radius <= 0f || minHalf <= 0f) return 0f
        val r = min(radius, minHalf)
        val leadRatio = minHalf / r
        if (leadRatio >= LEAD_FACTOR) return 1f
        if (leadRatio <= 1f) return 0f
        return ((leadRatio - 1f) / (LEAD_FACTOR - 1f)).coerceIn(0f, 1f)
    }

    /**
     * 将归一化控制点按 `(r, smoothing)` 缩放写入 [out]（长度至少 9）：
     * `[p0x, p1x, p2x, p2y, p3x, p3y, p4x, p4y, r]`。供绘制器与单元测试共用。
     */
    fun computeCornerControls(
        width: Float,
        height: Float,
        radius: Float,
        out: FloatArray,
    ): Boolean {
        val minHalf = min(width, height) * 0.5f
        if (radius <= 0f || minHalf <= 0f) return false
        val r = min(radius, minHalf)
        val t = effectiveSmoothing(width, height, r)
        val p0x = min(lerp(C0_X, A0_X, t) * r, minHalf)
        out[0] = p0x
        out[1] = lerp(C1_X, A1_X, t) * r
        out[2] = lerp(C2_X, A2_X, t) * r
        out[3] = lerp(C2_Y, 0f, t) * r
        out[4] = lerp(C3_X, A3_X, t) * r
        out[5] = lerp(C3_Y, A3_Y, t) * r
        out[6] = lerp(C4_X, A4_X, t) * r
        out[7] = lerp(C4_Y, A4_Y, t) * r
        out[8] = r
        return true
    }

    /**
     * 在 [path] 中写入指定矩形的连续圆角闭合路径（顺时针，调用前自动 `rewind`，零对象分配）。
     */
    fun buildPath(
        path: Path,
        left: Float,
        top: Float,
        right: Float,
        bottom: Float,
        radius: Float,
    ) {
        path.rewind()
        val width = right - left
        val height = bottom - top
        if (width <= 0f || height <= 0f) return
        val minHalf = min(width, height) * 0.5f
        if (radius <= 0f) {
            path.addRect(left, top, right, bottom, Path.Direction.CW)
            return
        }
        val r = min(radius, minHalf)
        val t = effectiveSmoothing(width, height, r)
        val p0x = min(lerp(C0_X, A0_X, t) * r, minHalf)
        val p1x = lerp(C1_X, A1_X, t) * r
        val p2x = lerp(C2_X, A2_X, t) * r
        val p2y = lerp(C2_Y, 0f, t) * r
        val p3x = lerp(C3_X, A3_X, t) * r
        val p3y = lerp(C3_Y, A3_Y, t) * r
        val p4x = lerp(C4_X, A4_X, t) * r
        val p4y = lerp(C4_Y, A4_Y, t) * r

        // 顶边 → 右上角
        path.moveTo(left + p0x, top)
        path.lineTo(right - p0x, top)
        path.cubicTo(
            right - p1x,
            top,
            right - p2x,
            top + p2y,
            right - p3x,
            top + p3y,
        )
        path.cubicTo(
            right - p4x,
            top + p4y,
            right - p4y,
            top + p4x,
            right - p3y,
            top + p3x,
        )
        path.cubicTo(
            right - p2y,
            top + p2x,
            right,
            top + p1x,
            right,
            top + p0x,
        )

        // 右边 → 右下角
        path.lineTo(right, bottom - p0x)
        path.cubicTo(
            right,
            bottom - p1x,
            right - p2y,
            bottom - p2x,
            right - p3y,
            bottom - p3x,
        )
        path.cubicTo(
            right - p4y,
            bottom - p4x,
            right - p4x,
            bottom - p4y,
            right - p3x,
            bottom - p3y,
        )
        path.cubicTo(
            right - p2x,
            bottom - p2y,
            right - p1x,
            bottom,
            right - p0x,
            bottom,
        )

        // 底边 → 左下角
        path.lineTo(left + p0x, bottom)
        path.cubicTo(
            left + p1x,
            bottom,
            left + p2x,
            bottom - p2y,
            left + p3x,
            bottom - p3y,
        )
        path.cubicTo(
            left + p4x,
            bottom - p4y,
            left + p4y,
            bottom - p4x,
            left + p3y,
            bottom - p3x,
        )
        path.cubicTo(
            left + p2y,
            bottom - p2x,
            left,
            bottom - p1x,
            left,
            bottom - p0x,
        )

        // 左边 → 左上角
        path.lineTo(left, top + p0x)
        path.cubicTo(
            left,
            top + p1x,
            left + p2y,
            top + p2x,
            left + p3y,
            top + p3x,
        )
        path.cubicTo(
            left + p4y,
            top + p4x,
            left + p4x,
            top + p4y,
            left + p3x,
            top + p3y,
        )
        path.cubicTo(
            left + p2x,
            top + p2y,
            left + p1x,
            top,
            left + p0x,
            top,
        )

        path.close()
    }

    private fun lerp(a: Float, b: Float, t: Float): Float = a + (b - a) * t
}

/**
 * 连续圆角矢量背景/前景绘制器：支持纯色填充、垂直双色渐变、同心内缩描边与动态半径/透明度，
 * 仅在尺寸、半径或配色变化时重建路径与 Shader，绘制热路径零对象分配。
 */
internal class ContinuousRoundedDrawable : Drawable() {
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
    }
    private val fillPath = Path()
    private val strokePath = Path()
    private val shaderMatrix = Matrix()

    private var solidColor: Int = Color.TRANSPARENT
    private var useGradient: Boolean = false
    private var gradientTop: Int = Color.TRANSPARENT
    private var gradientBottom: Int = Color.TRANSPARENT
    private var fillShader: LinearGradient? = null
    private var strokeWidthPx: Int = 0
    private var strokeColor: Int = Color.TRANSPARENT
    private var useStrokeGradient: Boolean = false
    private var strokeTopColor: Int = Color.TRANSPARENT
    private var strokeBottomColor: Int = Color.TRANSPARENT
    private var strokeShader: LinearGradient? = null
    private var drawableAlpha: Int = 255
    private var pathDirty: Boolean = true
    private var shaderDirty: Boolean = false
    private var strokeShaderDirty: Boolean = false
    private var lastPathLeft: Float = Float.NaN
    private var lastPathTop: Float = Float.NaN
    private var lastPathRight: Float = Float.NaN
    private var lastPathBottom: Float = Float.NaN

    var cornerRadius: Float = 0f
        set(value) {
            val clamped = value.coerceAtLeast(0f)
            if (field == clamped) return
            field = clamped
            pathDirty = true
            invalidateSelf()
        }

    var verticalInsetPx: Int = 0
        set(value) {
            val clamped = value.coerceAtLeast(0)
            if (field == clamped) return
            field = clamped
            pathDirty = true
            invalidateSelf()
        }

    fun setColor(color: Int) {
        if (!useGradient && solidColor == color) return
        useGradient = false
        solidColor = color
        fillShader = null
        fillPaint.shader = null
        shaderDirty = false
        invalidateSelf()
    }

    fun setGradientColors(topColor: Int, bottomColor: Int) {
        if (useGradient && gradientTop == topColor && gradientBottom == bottomColor) return
        useGradient = true
        gradientTop = topColor
        gradientBottom = bottomColor
        shaderDirty = true
        invalidateSelf()
    }

    fun setStroke(widthPx: Int, color: Int) {
        val clampedWidth = widthPx.coerceAtLeast(0)
        if (!useStrokeGradient && strokeWidthPx == clampedWidth && strokeColor == color) return
        val widthChanged = strokeWidthPx != clampedWidth
        useStrokeGradient = false
        strokeWidthPx = clampedWidth
        strokeColor = color
        strokeShader = null
        strokePaint.shader = null
        strokeShaderDirty = false
        strokePaint.strokeWidth = clampedWidth.toFloat()
        if (widthChanged) pathDirty = true
        invalidateSelf()
    }

    fun setStrokeGradient(widthPx: Int, topColor: Int, bottomColor: Int) {
        val clampedWidth = widthPx.coerceAtLeast(0)
        if (useStrokeGradient &&
            strokeWidthPx == clampedWidth &&
            strokeTopColor == topColor &&
            strokeBottomColor == bottomColor
        ) {
            return
        }
        val widthChanged = strokeWidthPx != clampedWidth
        useStrokeGradient = true
        strokeWidthPx = clampedWidth
        strokeTopColor = topColor
        strokeBottomColor = bottomColor
        strokeShaderDirty = true
        strokePaint.strokeWidth = clampedWidth.toFloat()
        if (widthChanged) pathDirty = true
        invalidateSelf()
    }

    override fun onBoundsChange(bounds: Rect) {
        super.onBoundsChange(bounds)
        pathDirty = true
    }

    override fun draw(canvas: Canvas) {
        val b = bounds
        drawRect(
            canvas = canvas,
            left = b.left.toFloat(),
            top = (b.top + verticalInsetPx).toFloat(),
            right = b.right.toFloat(),
            bottom = (b.bottom - verticalInsetPx).toFloat(),
        )
    }

    /**
     * 按亚像素浮点矩形绘制连续圆角填充与描边：使用单位高度 [LinearGradient] 配合 [Matrix] 缩放，
     * 尺寸或位置逐帧插值时零对象分配且无整数截断抖动。
     */
    fun drawRect(canvas: Canvas, left: Float, top: Float, right: Float, bottom: Float) {
        if (drawableAlpha <= 0 || right <= left || bottom <= top) return

        if (pathDirty ||
            left != lastPathLeft ||
            top != lastPathTop ||
            right != lastPathRight ||
            bottom != lastPathBottom
        ) {
            ContinuousCorners.buildPath(fillPath, left, top, right, bottom, cornerRadius)
            if (strokeWidthPx > 0) {
                val inset = strokeWidthPx * 0.5f
                ContinuousCorners.buildPath(
                    strokePath,
                    left + inset,
                    top + inset,
                    right - inset,
                    bottom - inset,
                    (cornerRadius - inset).coerceAtLeast(0f),
                )
            }
            lastPathLeft = left
            lastPathTop = top
            lastPathRight = right
            lastPathBottom = bottom
            pathDirty = false
        }

        val alphaFrac = drawableAlpha / 255f
        val needMatrix = useGradient || (strokeWidthPx > 0 && useStrokeGradient)
        if (needMatrix) {
            shaderMatrix.setScale(1f, bottom - top)
            shaderMatrix.postTranslate(0f, top)
        }

        if (useGradient) {
            val shader = if (shaderDirty || fillShader == null) {
                LinearGradient(
                    0f,
                    0f,
                    0f,
                    1f,
                    gradientTop,
                    gradientBottom,
                    Shader.TileMode.CLAMP,
                ).also {
                    fillShader = it
                    fillPaint.shader = it
                    shaderDirty = false
                }
            } else {
                fillShader!!
            }
            shader.setLocalMatrix(shaderMatrix)
            fillPaint.alpha = drawableAlpha
            canvas.drawPath(fillPath, fillPaint)
        } else if (solidColor != Color.TRANSPARENT) {
            fillPaint.color = Oklch.scaleAlpha(solidColor, alphaFrac)
            canvas.drawPath(fillPath, fillPaint)
        }

        if (strokeWidthPx > 0) {
            if (useStrokeGradient) {
                val shader = if (strokeShaderDirty || strokeShader == null) {
                    LinearGradient(
                        0f,
                        0f,
                        0f,
                        1f,
                        strokeTopColor,
                        strokeBottomColor,
                        Shader.TileMode.CLAMP,
                    ).also {
                        strokeShader = it
                        strokePaint.shader = it
                        strokeShaderDirty = false
                    }
                } else {
                    strokeShader!!
                }
                shader.setLocalMatrix(shaderMatrix)
                strokePaint.alpha = drawableAlpha
                canvas.drawPath(strokePath, strokePaint)
            } else if (strokeColor != Color.TRANSPARENT) {
                strokePaint.color = Oklch.scaleAlpha(strokeColor, alphaFrac)
                canvas.drawPath(strokePath, strokePaint)
            }
        }
    }

    override fun setAlpha(alpha: Int) {
        val clamped = alpha.coerceIn(0, 255)
        if (drawableAlpha == clamped) return
        drawableAlpha = clamped
        invalidateSelf()
    }

    override fun getAlpha(): Int = drawableAlpha

    override fun setColorFilter(colorFilter: ColorFilter?) {
        if (fillPaint.colorFilter == colorFilter && strokePaint.colorFilter == colorFilter) return
        fillPaint.colorFilter = colorFilter
        strokePaint.colorFilter = colorFilter
        invalidateSelf()
    }

    // getOpacity 从 API 29 起废弃，但仍是抽象方法，不实现编不过；没有替代写法，replaceWith 留空
    @Deprecated("Deprecated in Java", replaceWith = ReplaceWith(""))
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}

/**
 * 连续圆角裁剪容器：兼容 API 21–37 全版本硬件加速（不依赖 API 33 才支持自定义路径裁剪的 `Outline.setPath`），
 * 统一绘制占位底色、按 G2 连续圆角裁切子视图并在顶层叠加同心 1px 细边，零离屏 FBO 开销。
 */
internal class ContinuousRoundClipLayout(
    context: Context,
    radiusPx: Float,
) : FrameLayout(context) {
    private val clipPath = Path()
    private val strokePath = Path()
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
    }

    private var cornerRadiusPx: Float = radiusPx.coerceAtLeast(0f)
    private var fillColor: Int = Color.TRANSPARENT
    private var strokeWidthPx: Float = 0f
    private var strokeColor: Int = Color.TRANSPARENT
    private var pathDirty: Boolean = true

    fun setCornerRadius(radiusPx: Float) {
        val clamped = radiusPx.coerceAtLeast(0f)
        if (cornerRadiusPx == clamped) return
        cornerRadiusPx = clamped
        pathDirty = true
        invalidate()
    }

    fun setFillColor(color: Int) {
        if (fillColor == color) return
        fillColor = color
        fillPaint.color = color
        invalidate()
    }

    fun setStroke(widthPx: Float, color: Int) {
        val clampedWidth = widthPx.coerceAtLeast(0f)
        if (strokeWidthPx == clampedWidth && strokeColor == color) return
        if (strokeWidthPx != clampedWidth) pathDirty = true
        strokeWidthPx = clampedWidth
        strokeColor = color
        strokePaint.strokeWidth = clampedWidth
        strokePaint.color = color
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        pathDirty = true
    }

    override fun dispatchDraw(canvas: Canvas) {
        if (width <= 0 || height <= 0) return
        if (pathDirty) {
            val w = width.toFloat()
            val h = height.toFloat()
            ContinuousCorners.buildPath(clipPath, 0f, 0f, w, h, cornerRadiusPx)
            if (strokeWidthPx > 0f) {
                val inset = strokeWidthPx * 0.5f
                ContinuousCorners.buildPath(
                    strokePath,
                    inset,
                    inset,
                    w - inset,
                    h - inset,
                    (cornerRadiusPx - inset).coerceAtLeast(0f),
                )
            }
            pathDirty = false
        }
        if (fillColor != Color.TRANSPARENT) {
            canvas.drawPath(clipPath, fillPaint)
        }
        val save = canvas.save()
        if (cornerRadiusPx > 0f) {
            canvas.clipPath(clipPath)
        }
        super.dispatchDraw(canvas)
        canvas.restoreToCount(save)
        if (strokeWidthPx > 0f && strokeColor != Color.TRANSPARENT) {
            canvas.drawPath(strokePath, strokePaint)
        }
    }
}
