package com.zentv.app

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.view.View
import android.widget.FrameLayout
import com.zentv.app.PlayerActivity.VideoRect
import com.zentv.app.data.AspectMode
import com.zentv.app.player.NativePlayer
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * 播放页画面预览位与全屏之间的形变编排：
 * 统一管理 `player.view` 与加载遮罩 `cover` 的矩形、圆角、遮罩文案缩放，
 * 以及跟手拖动与按剩余比例缩放的过渡插值。
 */
internal class PreviewBoundsController(
    private val context: Context,
    private val rootView: View,
    private val player: NativePlayer,
    private val cover: View,
    private val coverContent: View,
    private val aspectMode: () -> AspectMode,
    /** 正数 = 左侧抽屉宽，负数 = 右侧节目单宽，0 = 无面板 */
    private val panelInset: () -> Int,
) {
    private val isTvDevice = context.isTv()
    private val shrunkRadiusPx = resolvedShrunkRadiusPx(
        sdkInt = Build.VERSION.SDK_INT,
        desiredRadiusPx = context.dp(SHRUNK_VIDEO_RADIUS_DP).toFloat(),
    )
    /** 与 SurfaceView 硬件圆角（API 33+ Outline.setRoundRect 标准圆弧 / API 32 及以下直角）保持同曲率 */
    private val shrunkCoverBackground = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        setColor(OklchTheme.palette.shrunkCoverBg)
        cornerRadius = shrunkRadiusPx
    }
    /** 缩小预览窗微高光细边（API 23+ 挂在 videoContainer.foreground，曲率与 SurfaceView 裁剪严格一致，全屏 alpha = 0 零感知） */
    private val previewBorderDrawable: GradientDrawable? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setColor(Color.TRANSPARENT)
            setStroke(1, OklchTheme.palette.previewBorder)
            cornerRadius = shrunkRadiusPx
            alpha = 0
        }
    } else {
        null
    }

    init {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            player.view.foreground = previewBorderDrawable
        }
    }

    private var previewAnimator: ValueAnimator? = null
    private var previewTargetRect: VideoRect? = null
    private var previewTargetShrunk: Boolean? = null
    private var previewOnEnd: (() -> Unit)? = null
    private var hasLastVideoRect = false
    private var lastVideoLeft = 0
    private var lastVideoTop = 0
    private var lastVideoWidth = 0
    private var lastVideoHeight = 0
    private var previewCornerRadiusPx = 0f
    private var stageFraction = 0f
    private var lastRootBgColor = Color.BLACK
    private var coverContentScale = 1f
    private var dragShrunkRect: VideoRect? = null
    private var dragFullRect: VideoRect? = null
    private var dragPanelInset: Int = 0
    private var dragProgress: Float = -1f
    private var cutoutLeft = 0
    private var cutoutTop = 0
    private var cutoutRight = 0
    private var cutoutBottom = 0

    /** 全面屏挖孔安全区：停靠缩小预览与停靠浮层同步避让外缘与上下挖孔，全屏铺满仍不避让 */
    fun setCutoutInsets(left: Int, top: Int, right: Int, bottom: Int): Boolean {
        if (left == cutoutLeft && top == cutoutTop && right == cutoutRight && bottom == cutoutBottom) {
            return false
        }
        cutoutLeft = left
        cutoutTop = top
        cutoutRight = right
        cutoutBottom = bottom
        clearDragRectCache()
        return true
    }

    /**
     * 面板打开时把视频和不可播/加载遮罩一起等比缩到另一侧中央，关掉时按画面比例复原全屏。
     * Android 7 以前 SurfaceView 窗口位置异步更新，逐帧改尺寸会看到边缘跟不上，仍一步到位。
     */
    fun updateBounds(
        shrunk: Boolean,
        animate: Boolean = false,
        durationMs: Long = if (shrunk) Motion.DRAWER_OPEN_MS else Motion.DRAWER_CLOSE_MS,
        onComplete: (() -> Unit)? = null,
    ) {
        val pendingDrag = dragProgress
        clearDragRectCache()
        val rect = computePreviewRect(shrunk)
        if (rect == null) {
            onComplete?.invoke()
            return
        }
        val inFlight = previewAnimator?.isRunning == true
        // 过渡途中同一目标又被要求一次（首帧回调常落在这段时间里）：不打断，免得画面一顿
        if (inFlight && previewTargetShrunk == shrunk && previewTargetRect == rect) {
            onComplete?.invoke()
            return
        }
        cancelAnimation()
        val from = if (hasLastVideoRect) {
            VideoRect(lastVideoLeft, lastVideoTop, lastVideoWidth, lastVideoHeight)
        } else {
            null
        }
        // 过渡途中目标变了（转向、首帧才发现比例、换分辨率）：从当前位置接着走
        if (from != null &&
            PlayerActivity.shouldMorphPreview(animate, inFlight, from, rect) &&
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.N
        ) {
            val effectiveMs = if (pendingDrag >= 0f) {
                Motion.scaledDuration(durationMs, if (shrunk) pendingDrag else 1f - pendingDrag)
            } else {
                durationMs
            }
            startPreviewMorph(from, rect, shrunk, effectiveMs, onComplete)
            return
        }
        applyPreviewRect(rect)
        applyPreviewStyle(shrunk)
        onComplete?.invoke()
    }

    /** 面板跟手开合：按拖动进度把画面从预览位连续插值到全屏；返回是否生效 */
    fun applyPanelDragProgress(progress: Float): Boolean {
        val fraction = progress.coerceIn(0f, 1f)
        // Android 7 以前 SurfaceView 窗口位置异步更新，逐帧改尺寸会撕裂边缘；
        // 松手后再由 updateBounds 一步到位，这里返回 true 让面板和浮层继续正常跟手
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) {
            applyStageFraction(1f - fraction)
            return true
        }
        val inset = panelInset()
        if (dragShrunkRect == null || dragFullRect == null || dragPanelInset != inset) {
            dragShrunkRect = computePreviewRect(shrunk = true)
            dragFullRect = computePreviewRect(shrunk = false)
            dragPanelInset = inset
        }
        val shrunkRect = dragShrunkRect ?: return false
        val fullRect = dragFullRect ?: return false
        cancelAnimation()
        dragProgress = fraction
        applyInterpolatedPreviewRect(shrunkRect, fullRect, fraction)
        val shrunkFrac = 1f - fraction
        setPreviewStage(shrunkFrac)
        if (cover.visibility == View.VISIBLE) {
            if (shrunkFrac > 0f) {
                shrunkCoverBackground.cornerRadius = previewCornerRadiusPx
                if (cover.background !== shrunkCoverBackground) cover.background = shrunkCoverBackground
            } else {
                applyCoverBackground(false)
            }
        }
        setCoverContentScale(COVER_SHRUNK_SCALE + (1f - COVER_SHRUNK_SCALE) * fraction)
        return true
    }

    /** 加载/出错遮罩显示前补齐隐藏期间跳过的尺寸与文案缩放 */
    fun syncCoverOnShow() {
        if (hasLastVideoRect) {
            applyRawBounds(cover, lastVideoLeft, lastVideoTop, lastVideoWidth, lastVideoHeight)
        }
        if (coverContent.scaleX != coverContentScale || coverContent.scaleY != coverContentScale) {
            coverContent.scaleX = coverContentScale
            coverContent.scaleY = coverContentScale
        }
    }

    fun cancelAnimation() {
        val pendingEnd = previewOnEnd
        previewOnEnd = null
        previewAnimator?.cancel()
        previewAnimator = null
        previewTargetRect = null
        previewTargetShrunk = null
        pendingEnd?.invoke()
    }

    fun applyTheme(palette: ThemePalette) {
        shrunkCoverBackground.setColor(palette.shrunkCoverBg)
        previewBorderDrawable?.let { border ->
            border.setStroke(1, palette.previewBorder)
            border.alpha = (stageFraction * 255f).roundToInt().coerceIn(0, 255)
        }
        lastRootBgColor = Int.MIN_VALUE
        applyStageFraction(stageFraction)
        if (cover.visibility == View.VISIBLE) cover.invalidate()
    }

    private fun clearDragRectCache() {
        dragShrunkRect = null
        dragFullRect = null
        dragProgress = -1f
    }

    private fun startPreviewMorph(
        from: VideoRect,
        rect: VideoRect,
        shrunk: Boolean,
        durationMs: Long,
        onComplete: (() -> Unit)?,
    ) {
        val fromStage = stageFraction
        val toStage = if (shrunk) 1f else 0f
        val fromScale = coverContentScale
        val toScale = if (shrunk) COVER_SHRUNK_SCALE else 1f
        // 遮罩可见且往全屏展开时保留圆角背景插值到 0，动画结束后再切纯黑，避免第 0 帧圆角硬切
        if (shrunk || cover.visibility == View.VISIBLE) {
            shrunkCoverBackground.cornerRadius = previewCornerRadiusPx
            cover.background = shrunkCoverBackground
        } else {
            applyCoverBackground(false)
        }
        previewTargetRect = rect
        previewTargetShrunk = shrunk
        previewOnEnd = onComplete
        previewAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = durationMs
            interpolator = Motion.FLUID_OUT
            addUpdateListener {
                val fraction = it.animatedFraction
                applyInterpolatedPreviewRect(from, rect, fraction)
                setPreviewStage(fromStage + (toStage - fromStage) * fraction)
                if (cover.visibility == View.VISIBLE && cover.background === shrunkCoverBackground) {
                    shrunkCoverBackground.cornerRadius = previewCornerRadiusPx
                }
                setCoverContentScale(fromScale + (toScale - fromScale) * fraction)
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    if (previewAnimator === animation) {
                        applyCoverBackground(shrunk)
                        previewTargetRect = null
                        previewTargetShrunk = null
                        previewAnimator = null
                        val endAction = previewOnEnd
                        previewOnEnd = null
                        endAction?.invoke()
                    }
                }
            })
            start()
        }
    }

    /** 按指定面板宽与停靠方向计算缩小预览矩形，供停靠信息浮层同步对齐视频左右边缘。 */
    fun computeDockedRect(panelWidthPx: Int, onRight: Boolean): VideoRect? {
        val totalW = rootView.width.takeIf { it > 0 } ?: context.resources.displayMetrics.widthPixels
        val totalH = rootView.height.takeIf { it > 0 } ?: context.resources.displayMetrics.heightPixels
        val panelW = abs(panelWidthPx)
        val innerPad = context.dp(
            if (isTvDevice) Spacing.STAGE_DOCKED_INNER_TV else Spacing.STAGE_DOCKED_INNER_PHONE,
        )
        val outerPad = context.dp(
            if (isTvDevice) Spacing.STAGE_DOCKED_OUTER_TV else Spacing.STAGE_DOCKED_OUTER_PHONE,
        )
        val topReserve = context.dp(
            if (isTvDevice) Spacing.STAGE_VIDEO_TOP_RESERVE_TV else Spacing.STAGE_VIDEO_TOP_RESERVE_PHONE,
        ) + cutoutTop
        val bottomReserve = context.dp(
            if (isTvDevice) Spacing.STAGE_VIDEO_BOTTOM_RESERVE_TV else Spacing.STAGE_VIDEO_BOTTOM_RESERVE_PHONE,
        ) + cutoutBottom
        return PlayerActivity.computeShrunkVideoRect(
            totalWidth = totalW,
            totalHeight = totalH,
            leftInset = if (onRight) 0 else panelW,
            leftPadding = if (onRight) outerPad + cutoutLeft else innerPad,
            rightPadding = if (onRight) panelW + innerPad else outerPad + cutoutRight,
            topReserved = topReserve,
            bottomReserved = bottomReserve,
            aspectRatio = player.videoAspectRatio,
        )
    }

    private fun computePreviewRect(shrunk: Boolean): VideoRect? {
        if (!shrunk) {
            val totalW = rootView.width.takeIf { it > 0 } ?: context.resources.displayMetrics.widthPixels
            val totalH = rootView.height.takeIf { it > 0 } ?: context.resources.displayMetrics.heightPixels
            return PlayerActivity.computeVideoRect(
                screenWidth = totalW,
                screenHeight = totalH,
                aspectRatio = player.videoAspectRatio,
                mode = aspectMode(),
            )
        }
        val inset = panelInset()
        return computeDockedRect(panelWidthPx = abs(inset), onRight = inset < 0)
    }

    private fun applyPreviewStyle(shrunk: Boolean) {
        setPreviewStage(if (shrunk) 1f else 0f)
        applyCoverBackground(shrunk)
        setCoverContentScale(if (shrunk) COVER_SHRUNK_SCALE else 1f)
    }

    /** 面板开合/跟手拖动时，停靠舞台底色在全屏纯黑与主题舞台色间同步插值，避免全屏看片泛白边 */
    private fun applyStageFraction(fraction: Float) {
        val clamped = fraction.coerceIn(0f, 1f)
        stageFraction = clamped
        val palette = OklchTheme.palette
        val bg = Oklch.lerp(palette.fullscreenBg, palette.stageBg, clamped)
        if (bg != lastRootBgColor) {
            lastRootBgColor = bg
            rootView.setBackgroundColor(bg)
        }
    }

    private fun applyCoverBackground(shrunk: Boolean) {
        if (shrunk) {
            shrunkCoverBackground.cornerRadius = shrunkRadiusPx
            cover.background = shrunkCoverBackground
        } else {
            cover.setBackgroundColor(Color.BLACK)
        }
    }

    private fun setCoverContentScale(scale: Float) {
        coverContentScale = scale
        if (cover.visibility == View.VISIBLE) {
            coverContent.scaleX = scale
            coverContent.scaleY = scale
        }
    }

    private fun setPreviewStage(shrunkFrac: Float) {
        val clamped = shrunkFrac.coerceIn(0f, 1f)
        val radiusPx = shrunkRadiusPx * clamped
        previewCornerRadiusPx = radiusPx
        player.setVideoCornerRadius(radiusPx)
        applyStageFraction(clamped)
        previewBorderDrawable?.let { border ->
            border.cornerRadius = radiusPx
            val a = (clamped * 255f).roundToInt()
            if (border.alpha != a) border.alpha = a
        }
    }

    private fun applyPreviewRect(rect: VideoRect) {
        setVideoAndCoverBounds(rect.left, rect.top, rect.width, rect.height)
    }

    /** 插值帧直接按整型写 LayoutParams（零对象分配），并在 cover 隐藏时跳过对它的布局修改 */
    private fun applyInterpolatedPreviewRect(from: VideoRect, to: VideoRect, fraction: Float) {
        val f = fraction.coerceIn(0f, 1f)
        setVideoAndCoverBounds(
            left = (from.left + (to.left - from.left) * f).roundToInt(),
            top = (from.top + (to.top - from.top) * f).roundToInt(),
            width = (from.width + (to.width - from.width) * f).roundToInt(),
            height = (from.height + (to.height - from.height) * f).roundToInt(),
        )
    }

    private fun setVideoAndCoverBounds(left: Int, top: Int, width: Int, height: Int) {
        hasLastVideoRect = true
        lastVideoLeft = left
        lastVideoTop = top
        lastVideoWidth = width
        lastVideoHeight = height
        applyRawBounds(player.view, left, top, width, height)
        if (cover.visibility == View.VISIBLE) {
            applyRawBounds(cover, left, top, width, height)
        }
    }

    private fun applyRawBounds(target: View, left: Int, top: Int, width: Int, height: Int) {
        val lp = target.layoutParams as? FrameLayout.LayoutParams ?: return
        if (lp.width != width ||
            lp.height != height ||
            lp.leftMargin != left ||
            lp.topMargin != top
        ) {
            lp.width = width
            lp.height = height
            lp.leftMargin = left
            lp.topMargin = top
            target.layoutParams = lp
        }
    }

    internal companion object {
        private const val SHRUNK_VIDEO_RADIUS_DP = 10
        private const val COVER_SHRUNK_SCALE = 0.80f

        /** Android 13（API 33）起 SurfaceView 才支持硬件圆角裁剪，低版本退回直角避免圆角描边割穿直角视频四角 */
        internal fun resolvedShrunkRadiusPx(sdkInt: Int, desiredRadiusPx: Float): Float =
            if (sdkInt >= Build.VERSION_CODES.TIRAMISU) desiredRadiusPx.coerceAtLeast(0f) else 0f
    }
}
