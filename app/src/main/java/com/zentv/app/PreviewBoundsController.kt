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
import kotlin.math.roundToInt

/**
 * 播放页画面预览位与全屏之间的形变编排：
 * 统一管理 `player.view` 与加载遮罩 `cover` 的矩形、圆角、遮罩文案缩放，
 * 以及跟手拖动与 200ms 过渡期间的零分配整型插值。
 */
internal class PreviewBoundsController(
    private val context: Context,
    private val rootView: View,
    private val videoView: View,
    private val cover: View,
    private val coverContent: View,
    private val setVideoCornerRadius: (Float) -> Unit,
    private val videoAspectRatio: () -> Float,
    private val aspectMode: () -> AspectMode,
    private val drawerPanelWidth: () -> Int,
    private val guidePanelWidth: () -> Int,
    private val isPreviewOnRightPanel: () -> Boolean,
) {
    private val shrunkCoverBackground = GradientDrawable().apply {
        setColor(SHRUNK_COVER_COLOR)
        cornerRadius = context.dp(SHRUNK_VIDEO_RADIUS_DP).toFloat()
    }

    private var previewAnimator: ValueAnimator? = null
    private var previewTargetRect: VideoRect? = null
    private var previewTargetShrunk: Boolean? = null
    private var hasLastVideoRect = false
    private var lastVideoLeft = 0
    private var lastVideoTop = 0
    private var lastVideoWidth = 0
    private var lastVideoHeight = 0
    private var previewCornerRadiusPx = 0f
    private var coverContentScale = 1f
    private var dragShrunkRect: VideoRect? = null
    private var dragFullRect: VideoRect? = null
    private var dragOnRightPanel: Boolean = false

    /**
     * 面板打开时把视频和不可播/加载遮罩一起等比缩到另一侧中央，关掉时按画面比例复原全屏。
     * Android 7 以前 SurfaceView 窗口位置异步更新，逐帧改尺寸会看到边缘跟不上，仍一步到位。
     */
    fun updateBounds(
        shrunk: Boolean,
        animate: Boolean = false,
        durationMs: Long = if (shrunk) Motion.DRAWER_OPEN_MS else Motion.DRAWER_CLOSE_MS,
    ) {
        clearDragRectCache()
        val rect = computePreviewRect(shrunk) ?: return
        val inFlight = previewAnimator?.isRunning == true
        // 过渡途中同一目标又被要求一次（首帧回调常落在这段时间里）：不打断，免得画面一顿
        if (inFlight && previewTargetShrunk == shrunk && previewTargetRect == rect) return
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
            startPreviewMorph(from, rect, shrunk, durationMs)
            return
        }
        applyPreviewRect(rect)
        applyPreviewStyle(shrunk)
    }

    /** 面板跟手开合：按拖动进度把画面从预览位连续插值到全屏；返回是否生效 */
    fun applyPanelDragProgress(progress: Float): Boolean {
        // Android 7 以前 SurfaceView 窗口位置异步更新，逐帧改尺寸会撕裂边缘；
        // 松手后再由 updateBounds 一步到位，这里返回 true 让面板和浮层继续正常跟手
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return true
        val onRight = isPreviewOnRightPanel()
        if (dragShrunkRect == null || dragFullRect == null || dragOnRightPanel != onRight) {
            dragShrunkRect = computePreviewRect(shrunk = true)
            dragFullRect = computePreviewRect(shrunk = false)
            dragOnRightPanel = onRight
        }
        val shrunkRect = dragShrunkRect ?: return false
        val fullRect = dragFullRect ?: return false
        cancelAnimation()
        val fraction = progress.coerceIn(0f, 1f)
        applyInterpolatedPreviewRect(shrunkRect, fullRect, fraction)
        setPreviewCornerRadius(context.dp(SHRUNK_VIDEO_RADIUS_DP).toFloat() * (1f - fraction))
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
        previewAnimator?.cancel()
        previewAnimator = null
        previewTargetRect = null
        previewTargetShrunk = null
    }

    private fun clearDragRectCache() {
        dragShrunkRect = null
        dragFullRect = null
    }

    private fun startPreviewMorph(
        from: VideoRect,
        rect: VideoRect,
        shrunk: Boolean,
        durationMs: Long,
    ) {
        val toRadius = if (shrunk) context.dp(SHRUNK_VIDEO_RADIUS_DP).toFloat() else 0f
        val fromRadius = previewCornerRadiusPx
        val fromScale = coverContentScale
        val toScale = if (shrunk) COVER_SHRUNK_SCALE else 1f
        // 遮罩可见且往全屏展开时保留圆角背景插值到 0，动画结束后再切纯黑，避免第 0 帧圆角硬切
        if (shrunk || cover.visibility == View.VISIBLE) {
            shrunkCoverBackground.cornerRadius = fromRadius
            cover.background = shrunkCoverBackground
        } else {
            applyCoverBackground(false)
        }
        previewTargetRect = rect
        previewTargetShrunk = shrunk
        previewAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = durationMs
            interpolator = Motion.FLUID_OUT
            addUpdateListener {
                val fraction = it.animatedFraction
                applyInterpolatedPreviewRect(from, rect, fraction)
                val radius = fromRadius + (toRadius - fromRadius) * fraction
                setPreviewCornerRadius(radius)
                if (cover.visibility == View.VISIBLE && cover.background === shrunkCoverBackground) {
                    shrunkCoverBackground.cornerRadius = radius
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
                    }
                }
            })
            start()
        }
    }

    private fun computePreviewRect(shrunk: Boolean): VideoRect? {
        val totalW = rootView.width.takeIf { it > 0 } ?: context.resources.displayMetrics.widthPixels
        val totalH = rootView.height.takeIf { it > 0 } ?: context.resources.displayMetrics.heightPixels
        return if (shrunk) {
            val innerPad = context.dp(SHRUNK_VIDEO_INNER_PAD_DP)
            val outerPad = context.dp(SHRUNK_VIDEO_OUTER_PAD_DP)
            if (isPreviewOnRightPanel()) {
                PlayerActivity.computeShrunkVideoRect(
                    totalWidth = totalW,
                    totalHeight = totalH,
                    leftInset = 0,
                    leftPadding = outerPad,
                    rightPadding = guidePanelWidth() + innerPad,
                    topReserved = context.dp(SHRUNK_VIDEO_TOP_RESERVE_DP),
                    bottomReserved = context.dp(SHRUNK_VIDEO_BOTTOM_RESERVE_DP),
                    aspectRatio = videoAspectRatio(),
                )
            } else {
                PlayerActivity.computeShrunkVideoRect(
                    totalWidth = totalW,
                    totalHeight = totalH,
                    leftInset = drawerPanelWidth(),
                    leftPadding = innerPad,
                    rightPadding = outerPad,
                    topReserved = context.dp(SHRUNK_VIDEO_TOP_RESERVE_DP),
                    bottomReserved = context.dp(SHRUNK_VIDEO_BOTTOM_RESERVE_DP),
                    aspectRatio = videoAspectRatio(),
                )
            }
        } else {
            PlayerActivity.computeVideoRect(
                screenWidth = totalW,
                screenHeight = totalH,
                aspectRatio = videoAspectRatio(),
                mode = aspectMode(),
            )
        }
    }

    private fun applyPreviewStyle(shrunk: Boolean) {
        setPreviewCornerRadius(if (shrunk) context.dp(SHRUNK_VIDEO_RADIUS_DP).toFloat() else 0f)
        applyCoverBackground(shrunk)
        setCoverContentScale(if (shrunk) COVER_SHRUNK_SCALE else 1f)
    }

    private fun applyCoverBackground(shrunk: Boolean) {
        if (shrunk) {
            shrunkCoverBackground.cornerRadius = context.dp(SHRUNK_VIDEO_RADIUS_DP).toFloat()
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

    private fun setPreviewCornerRadius(radiusPx: Float) {
        previewCornerRadiusPx = radiusPx
        setVideoCornerRadius(radiusPx)
    }

    private fun applyPreviewRect(rect: VideoRect) {
        hasLastVideoRect = true
        lastVideoLeft = rect.left
        lastVideoTop = rect.top
        lastVideoWidth = rect.width
        lastVideoHeight = rect.height
        applyRawBounds(videoView, rect.left, rect.top, rect.width, rect.height)
        if (cover.visibility == View.VISIBLE) {
            applyRawBounds(cover, rect.left, rect.top, rect.width, rect.height)
        }
    }

    /** 插值帧直接按整型写 LayoutParams（零对象分配），并在 cover 隐藏时跳过对它的布局修改 */
    private fun applyInterpolatedPreviewRect(from: VideoRect, to: VideoRect, fraction: Float) {
        val f = fraction.coerceIn(0f, 1f)
        val left = (from.left + (to.left - from.left) * f).roundToInt()
        val top = (from.top + (to.top - from.top) * f).roundToInt()
        val width = (from.width + (to.width - from.width) * f).roundToInt()
        val height = (from.height + (to.height - from.height) * f).roundToInt()
        hasLastVideoRect = true
        lastVideoLeft = left
        lastVideoTop = top
        lastVideoWidth = width
        lastVideoHeight = height
        applyRawBounds(videoView, left, top, width, height)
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

    private companion object {
        const val SHRUNK_COVER_COLOR = 0xFF121212.toInt()
        const val SHRUNK_VIDEO_RADIUS_DP = 10
        const val SHRUNK_VIDEO_INNER_PAD_DP = 18
        const val SHRUNK_VIDEO_OUTER_PAD_DP = 22
        const val SHRUNK_VIDEO_TOP_RESERVE_DP = 52
        const val SHRUNK_VIDEO_BOTTOM_RESERVE_DP = 94
        const val COVER_SHRUNK_SCALE = 0.80f
    }
}
