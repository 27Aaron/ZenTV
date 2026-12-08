package com.zentv.app.player

import android.content.Context
import android.graphics.Outline
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.widget.FrameLayout
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.mediacodec.MediaCodecDecoderException
import com.zentv.app.data.Channel
import com.zentv.app.data.DecoderMode
import com.zentv.app.data.Http
import com.zentv.app.data.YspClient
import java.util.concurrent.CancellationException
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * 播放器：ExoPlayer 直接拉 DLNA 通道的 m3u8（普通 TS，直接解）。
 *
 * 换台 = 一次 liveinfo + 一次 m3u8；模拟器上按键到出画面 0.2 ~ 1.0 秒，
 * 大头在等 CDN 第一个分片。
 *
 * [Listener] 的回调都在主线程，且只上报「当前这一路」：
 * 取流结果和播放器事件都按换台代数比对，被顶掉的那一路迟到的回调一律丢掉。
 *
 * 解码器在起播阶段出了问题不上报给页面，自己换一个解码器用同一个地址重来，
 * 见 [retryWithAnotherDecoder]。
 *
 * 公开方法只能在主线程调，ExoPlayer 只能在创建它的线程上访问。
 */
@androidx.annotation.OptIn(UnstableApi::class)
class NativePlayer(
    context: Context,
    private val listener: Listener,
) {

    interface Listener {
        /** 首帧出来了 */
        fun onPlaying()

        /** 已经出过画面，看着看着缓冲跟不上了，画面会停住 */
        fun onStalled()

        /** 上报过 [onStalled] 之后，缓冲跟上了，画面接着放 */
        fun onBufferingRecovered()

        /** 别的应用把声音抢走了，画面停在最后一帧上，直到页面让播放器接着放 */
        fun onPausedByOtherApp()

        /** 取流失败，或者播放器报错。这路流怎么处置（重载、停掉）由页面决定 */
        fun onError(reason: String)

        /** 缓冲太久，或者流结束了：这一路流断了。这路流怎么处置由页面决定 */
        fun onStreamLost()

        /** 回看追上了直播头（改写的 VOD 播完了），页面应重新取流转普通直播 */
        fun onCatchupWindowEnded()

        /**
         * 回看流挂到了播放器上，[startAtSec] 是它实际的起点。
         * 静默续期会把起点往后折，页面据此同步自己那份回看起点，
         * 免得重连、退后台时按旧起点重新起播，画面跳回更早的位置。
         */
        fun onCatchupStreamApplied(startAtSec: Long) {}

        /** 服务端下发了该频道的画质清单 */
        fun onDefinitions(definitions: List<YspClient.Definition>, currentFn: String)

        /** 视频原始宽高比变了（首帧、换台换分辨率）。页面据此重排「适应屏幕」的画面区域 */
        fun onVideoAspectChanged(aspectRatio: Float) {}
    }

    /** 当前请求的画质档位，取流参数 defn 的取值 */
    @Volatile
    var defn: String = DEFAULT_DEFN
        private set

    /** 当前正在放的这路是不是回看：非空是回看起点（服务器时间，秒）。普通直播为空 */
    @Volatile
    var catchupStartAtSec: Long? = null
        private set

    /** 这一路里已经播到的位置（秒）。回看时页面拿它推算此刻放到的节目时刻 */
    val currentPositionSec: Long
        get() = player.currentPosition / 1000

    private val codecSelector = VendorCodecSelector()

    private val videoContainer = FrameLayout(context)

    private var cornerRadiusPx = 0f
    private val surfaceOutlineProvider = object : ViewOutlineProvider() {
        override fun getOutline(view: View, outline: Outline) {
            outline.setRoundRect(0, 0, view.width, view.height, cornerRadiusPx)
        }
    }

    private var surfaceView = createSurfaceView(context)

    val view: View get() = videoContainer

    /** 当前视频宽高比（未出帧前按 16:9 兜底），供选台侧边栏展开时等比缩小画面使用 */
    val videoAspectRatio: Float
        get() = if (lastVideoWidth > 0 && lastVideoHeight > 0) {
            lastVideoWidth * lastPixelRatio / lastVideoHeight
        } else {
            16f / 9f
        }

    private var lastVideoWidth = 0
    private var lastVideoHeight = 0

    /** 像素宽高比（非方形像素的 SD 流，如 720×576 + 16:15，实际显示是 4:3） */
    private var lastPixelRatio = 1f
    private var surfaceResetForGen = -1

    /** 当前给渲染器的缩放方式。默认拉满 Surface；「适应屏幕」时 Surface 本身已经是视频比例 */
    private var videoScalingMode = C.VIDEO_SCALING_MODE_SCALE_TO_FIT

    private val player: ExoPlayer

    private val mainHandler = Handler(Looper.getMainLooper())

    /** 最多 2 条后台取流线程且空闲 30 秒回收，避免连按换台无限起线程和并发连接 */
    private val resolveExecutor = ThreadPoolExecutor(
        2,
        2,
        30L,
        TimeUnit.SECONDS,
        LinkedBlockingQueue(),
    ) { r ->
        Thread(r, "ysp-resolve").apply { isDaemon = true }
    }.apply { allowCoreThreadTimeOut(true) }

    private val generation = StreamGeneration()

    /** 挂着的这路流的地址。起播阶段解码器出错换人重来时用它 */
    private var appliedUrl: String? = null

    /** 这一路用的视频解码器名字与 MIME，还不知道的时候是空 */
    private var videoDecoder: String? = null
    private var videoMimeType: String? = null

    /** 挂着的这路流出过画面没有；用来区分「起播时的缓冲」和「看着看着卡住」 */
    private var renderedSinceApply = false

    /** 这一路上报过「卡住了」，还没等到画面恢复 */
    private var stallReported = false

    /** 首帧看门狗计时器（暂停期间冻结剩余时间，不计入超时） */
    private val firstFrameTimer = PausableTimer()

    /** 上次从「放」变成「不放」的时刻 */
    private var pausedAt = SystemClock.uptimeMillis()

    /** 当前是不是被别的应用的瞬态音频焦点压着（此时 playWhenReady 仍然是 true，不会走暂停回调） */
    private var suppressedByFocus = false

    /** 上一次接着放的时候跳到直播最新位置的时刻，uptimeMillis */
    private var liveEdgeJumpAt = Long.MIN_VALUE / 4

    /** 当前这路流地址的 vkey 续期间隔（秒），每次取流成功时更新；0 = 不续期 */
    private var renewIntervalSec: Long = 0L

    @Volatile
    private var currentChannel: Channel? = null

    @Volatile
    private var released = false

    /**
     * 缓冲看门狗：进了缓冲就排一个检查，到点还在缓冲就当断流。
     * 分片一直不回来这种卡法 ExoPlayer 自己不报错，只会一直等。
     */
    private val stallCheckRunnable = Runnable {
        if (!isAppliedCurrent()) return@Runnable
        if (player.playbackState != Player.STATE_BUFFERING || !player.playWhenReady || suppressedByFocus) return@Runnable
        Log.w(TAG, "still buffering after $WATCHDOG_TIMEOUT_MS ms, treat as stream lost")
        cancelWatchdogs()
        listener.onStreamLost()
    }

    /**
     * 首帧看门狗：地址交给播放器之后这么久还没出画面，就当这路流有问题。
     * 解码器初始化成功却不出帧、或者视频格式设备不认，ExoPlayer 不报错，
     * 只报「就绪」（只有声音），界面会一直停在「正在打开…」。
     */
    private val firstFrameRunnable = Runnable {
        if (!firstFrameTimer.armed || !isAppliedCurrent()) return@Runnable
        if (player.playbackState == Player.STATE_READY && retryWithAnotherDecoder(videoDecoder, videoMimeType, catchupStartAtSec)) {
            return@Runnable
        }
        Log.w(TAG, "no first frame within $WATCHDOG_TIMEOUT_MS ms, treat as stream failure")
        cancelWatchdogs()
        listener.onError("没有画面")
    }

    /**
     * vkey 静默续期：播放地址里的票据到期后 CDN 会 403，按官方 TVK 的做法在间隔的 80% 处
     * 重新取一次 net video info。走无缝换台那条路（旧流一直放到新流首帧），用户看不到中断；
     * 回看中把回看起点往后推「间隔的 80%」（官方也是直接加在 liveBackPlayTimeSec 上）。
     * 失败和官方一样只记日志、不重试也不惊动页面：旧流还在放，真到期了由缓冲看门狗按断流处理。
     */
    private val renewRunnable = Runnable {
        if (released || !isAppliedCurrent()) return@Runnable
        val channel = currentChannel ?: return@Runnable
        Log.d(TAG, "vkey renew: re-resolve ${channel.name} defn=$defn")
        resolveAsync(
            channel = channel,
            targetDefn = defn,
            gen = generation.beginSwitch(),
            resetSurface = false,
            catchupStartAtSec = catchupStartAtSec?.plus(VkeyRenewal.catchupAdvanceSec(renewIntervalSec)),
            renewing = true,
        )
    }

    /** 记下这一路用的视频解码器。用 MediaItem tag 校验代数，丢弃上一代迟到的异步回调。 */
    private val decoderListener = object : AnalyticsListener {
        override fun onVideoDecoderInitialized(
            eventTime: AnalyticsListener.EventTime,
            decoderName: String,
            initializedTimestampMs: Long,
            initializationDurationMs: Long,
        ) {
            if (!isAppliedCurrent()) return
            val tag = player.currentMediaItem?.localConfiguration?.tag
            if (tag is Int && tag != generation.appliedGeneration) return
            videoDecoder = decoderName
            videoMimeType = player.videoFormat?.sampleMimeType
            Log.i(TAG, "video decoder $decoderName initialised in $initializationDurationMs ms")
        }
    }

    private val playerListener = object : Player.Listener {
        override fun onVideoSizeChanged(videoSize: VideoSize) {
            if (!isAppliedCurrent() || videoSize.width <= 0 || videoSize.height <= 0) return
            val shrank = lastVideoWidth > 0 &&
                (videoSize.width < lastVideoWidth || videoSize.height < lastVideoHeight)
            val gen = generation.appliedGeneration
            Log.d(
                TAG,
                "video size ${videoSize.width}x${videoSize.height} (prev=${lastVideoWidth}x${lastVideoHeight}, gen=$gen)",
            )
            lastVideoWidth = videoSize.width
            lastVideoHeight = videoSize.height
            lastPixelRatio = videoSize.pixelWidthHeightRatio.takeIf { it > 0f } ?: 1f
            listener.onVideoAspectChanged(videoAspectRatio)
            // 换台时如果新频道分辨率比旧频道小，复用硬解可能残留旧帧；按代数最多重建一次 Surface 与解码器
            if (shrank && surfaceResetForGen != gen) {
                val url = appliedUrl ?: return
                surfaceResetForGen = gen
                Log.w(TAG, "resolution shrank on reused codec, recreating surface and decoder")
                resetSurfaceAndCodec()
                applyUrl(url, gen, catchupStartAtSec)
            }
        }

        override fun onRenderedFirstFrame() {
            if (!isAppliedCurrent()) return
            renderedSinceApply = true
            firstFrameTimer.disarm()
            mainHandler.removeCallbacks(firstFrameRunnable)
            Log.d(TAG, "first frame rendered (gen=${generation.appliedGeneration})")
            listener.onPlaying()
        }

        override fun onPlaybackStateChanged(state: Int) {
            if (!isAppliedCurrent()) return
            when (state) {
                Player.STATE_IDLE -> Unit

                Player.STATE_BUFFERING -> {
                    Log.d(TAG, "buffering (gen=${generation.appliedGeneration})")
                    val justJumped = SystemClock.uptimeMillis() - liveEdgeJumpAt < BUFFERING_AFTER_JUMP_MS
                    val active = player.playWhenReady && !suppressedByFocus
                    if (renderedSinceApply && active && !justJumped) {
                        stallReported = true
                        listener.onStalled()
                    }
                    if (active) scheduleStallCheck()
                }

                Player.STATE_READY -> {
                    Log.d(TAG, "ready (gen=${generation.appliedGeneration})")
                    mainHandler.removeCallbacks(stallCheckRunnable)
                    if (stallReported) {
                        stallReported = false
                        listener.onBufferingRecovered()
                    }
                }

                Player.STATE_ENDED -> {
                    cancelWatchdogs()
                    if (catchupStartAtSec != null) {
                        // 回看的改写列表播完了 = 追上了直播头，不是断流
                        Log.d(TAG, "catchup window ended (gen=${generation.appliedGeneration}), caught up to live")
                        listener.onCatchupWindowEnded()
                    } else {
                        Log.d(TAG, "ended (gen=${generation.appliedGeneration}), treat as stream lost")
                        listener.onStreamLost()
                    }
                }
            }
        }

        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            val now = SystemClock.uptimeMillis()
            if (!playWhenReady) {
                pausedAt = now
                // 暂停时冻结首帧看门狗剩余时间、取消缓冲检查
                firstFrameTimer.pause(now)
                mainHandler.removeCallbacks(stallCheckRunnable)
                mainHandler.removeCallbacks(firstFrameRunnable)
                if (reason == Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_FOCUS_LOSS && isAppliedCurrent()) {
                    Log.w(TAG, "audio focus taken by another app, playback paused")
                    listener.onPausedByOtherApp()
                }
                return
            }
            // 瞬态焦点还压着时先不恢复，等 onPlaybackSuppressionReasonChanged 放行
            if (suppressedByFocus) return
            firstFrameTimer.resume(now)?.let { remainingMs ->
                mainHandler.removeCallbacks(firstFrameRunnable)
                mainHandler.postDelayed(firstFrameRunnable, remainingMs)
            }
            if (player.playbackState == Player.STATE_BUFFERING) scheduleStallCheck()
            jumpToLiveEdgeIfNeeded(now - pausedAt)
        }

        /**
         * 瞬态焦点丢失（来通知、语音助手等）只会改变 suppression reason，playWhenReady 仍是 true，
         * 不会走 [onPlayWhenReadyChanged]。这里按暂停处理，把看门狗一起冻住：
         * 否则别的应用一直占着焦点时，15 秒看门狗会把正常起播误判成断流或「就绪却不出帧」。
         */
        override fun onPlaybackSuppressionReasonChanged(suppressionReason: Int) {
            if (!isAppliedCurrent()) return
            val suppressed = suppressionReason == Player.PLAYBACK_SUPPRESSION_REASON_TRANSIENT_AUDIO_FOCUS_LOSS
            if (suppressed == suppressedByFocus) return
            suppressedByFocus = suppressed
            val now = SystemClock.uptimeMillis()
            if (suppressed) {
                pausedAt = now
                firstFrameTimer.pause(now)
                mainHandler.removeCallbacks(stallCheckRunnable)
                mainHandler.removeCallbacks(firstFrameRunnable)
                return
            }
            // 焦点回来了；如果页面同时也把播放器暂停了，交给 onPlayWhenReadyChanged 那条路径
            if (!player.playWhenReady) return
            // 瞬态焦点还压着时先不恢复，等 onPlaybackSuppressionReasonChanged 放行
            if (suppressedByFocus) return
            firstFrameTimer.resume(now)?.let { remainingMs ->
                mainHandler.removeCallbacks(firstFrameRunnable)
                mainHandler.postDelayed(firstFrameRunnable, remainingMs)
            }
            if (player.playbackState == Player.STATE_BUFFERING) scheduleStallCheck()
            jumpToLiveEdgeIfNeeded(now - pausedAt)
        }

        override fun onPlayerError(error: PlaybackException) {
            if (!isAppliedCurrent()) return
            cancelWatchdogs()
            // 仅在起播阶段（尚未出帧）才降级解码器并用同一 URL 重试；
            // 已经正常播过一段时间再遇到偶发坏帧，不永久拉黑正常硬解，
            // 也不复用可能已过期的签名地址
            if (!renderedSinceApply) {
                val (badName, badMime) = failedDecoder(error)
                if (retryWithAnotherDecoder(badName, badMime ?: videoMimeType, catchupStartAtSec)) return
            }
            Log.e(TAG, "player error (gen=${generation.appliedGeneration})", error)
            listener.onError(error.errorCodeName)
        }
    }

    init {
        val appContext = context.applicationContext
        val renderersFactory = DefaultRenderersFactory(appContext)
            .setEnableDecoderFallback(true)
            .setMediaCodecSelector(codecSelector)
        val httpFactory = DefaultHttpDataSource.Factory()
            .setUserAgent(Http.UA)
            .setAllowCrossProtocolRedirects(true)
        // 只拉 HLS(m3u8)，用 HlsMediaSource.Factory 省去 DefaultMediaSourceFactory 的反射探测；
        // 调小直播起播和最大缓冲，加快换台出画，也降低老盒子内存占用
        // 数据源带回看拦截：普通直播时纯透传，回看时改写播放列表（见 CatchupDataSource）
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                LIVE_MIN_BUFFER_MS,
                LIVE_MAX_BUFFER_MS,
                LIVE_PLAYBACK_BUFFER_MS,
                LIVE_REBUFFER_MS,
            )
            .build()
        player = ExoPlayer.Builder(appContext, renderersFactory)
            .setLooper(Looper.getMainLooper())
            .setMediaSourceFactory(HlsMediaSource.Factory(CatchupDataSourceFactory(httpFactory)))
            .setLoadControl(loadControl)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(C.USAGE_MEDIA)
                    .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
                    .build(),
                /* handleAudioFocus= */ true,
            )
            .build()
            .also {
                it.setVideoSurfaceView(surfaceView)
                it.playWhenReady = true
                it.addListener(playerListener)
                it.addAnalyticsListener(decoderListener)
            }
        videoContainer.addView(
            surfaceView,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )
    }

    private fun createSurfaceView(context: Context): SurfaceView = SurfaceView(context).also {
        applySurfaceCornerRadius(it, cornerRadiusPx)
    }

    /** Android 13+ 支持对 SurfaceView 硬件裁剪圆角；老系统保持直角，不引入额外开销 */
    fun setVideoCornerRadius(radiusPx: Float) {
        if (cornerRadiusPx == radiusPx) return
        cornerRadiusPx = radiusPx
        applySurfaceCornerRadius(surfaceView, radiusPx)
    }

    private fun applySurfaceCornerRadius(target: SurfaceView, radiusPx: Float) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        if (radiusPx > 0f) {
            if (target.outlineProvider !== surfaceOutlineProvider) {
                target.outlineProvider = surfaceOutlineProvider
            }
            target.clipToOutline = true
            target.invalidateOutline()
        } else {
            target.clipToOutline = false
            target.outlineProvider = ViewOutlineProvider.BACKGROUND
        }
    }

    /** 重建 SurfaceView + 释放解码器：解决部分硬解在分辨率缩小（1080p→720p→540p）时残留旧尺寸画面在底下的问题 */
    private fun resetSurfaceAndCodec() {
        player.stop()
        player.clearVideoSurfaceView(surfaceView)
        videoContainer.removeView(surfaceView)
        surfaceView = createSurfaceView(videoContainer.context)
        videoContainer.addView(
            surfaceView,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )
        player.setVideoSurfaceView(surfaceView)
        lastVideoWidth = 0
        lastVideoHeight = 0
        lastPixelRatio = 1f
    }

    /**
     * 起播。调用方此时已用遮罩盖住画面，所以先把当前这路停掉：
     * 不能让上一路的声音在黑屏底下继续响。
     *
     * [catchupStartAtSec] 非空 = 回看起播：从该时刻（服务器时间，秒）开始放。
     */
    fun load(channel: Channel, catchupStartAtSec: Long? = null) {
        currentChannel = channel
        val gen = generation.beginLoad()
        cancelWatchdogs()
        player.stop()
        resolveAsync(channel, defn, gen, resetSurface = false, catchupStartAtSec)
    }

    /**
     * 停播，把流从播放器上摘下来：解码器和缓冲都放掉，也不再刷新 m3u8。
     * 页面退到后台时用。回到前台要重新 [load]。
     */
    fun stop() {
        generation.stop()
        cancelWatchdogs()
        mainHandler.removeCallbacks(renewRunnable)
        suppressedByFocus = false
        catchupStartAtSec = null
        CatchupSessions.clearAll()
        player.stop()
    }

    /** 换台：复用同一个播放器实例，当前这路一直放到新流出画面为止 */
    fun switch(channel: Channel, catchupStartAtSec: Long? = null) {
        currentChannel = channel
        resolveAsync(channel, defn, generation.beginSwitch(), resetSurface = false, catchupStartAtSec)
    }

    /**
     * 取消尚未落到播放器上的无缝换台/换画质：作废在途取流，
     * 保留当前仍在播放的那路流为活跃流（看门狗和断流监听继续生效）。
     */
    fun cancelPendingSwitch() {
        generation.cancelPendingSwitch()
    }

    private fun resolveAsync(
        channel: Channel,
        targetDefn: String,
        gen: Int,
        resetSurface: Boolean,
        catchupStartAtSec: Long?,
        renewing: Boolean = false,
    ) {
        if (released) return
        // 每次取流都取消排着的续期；成功后按新地址的间隔重排
        mainHandler.removeCallbacks(renewRunnable)
        resolveExecutor.execute {
            if (released || !generation.isResolveCurrent(gen)) return@execute
            try {
                val info = YspClient.resolve(channel, targetDefn, catchupStartAtSec) {
                    released || !generation.isResolveCurrent(gen)
                }
                mainHandler.post {
                    if (released || !generation.isResolveCurrent(gen)) return@post
                    renewIntervalSec = info.renewIntervalSec
                    listener.onDefinitions(info.definitions, info.defn)
                    // 页面可能在 onDefinitions 里当场又起了一路（这一档放不出来，退回默认档），这一路就作废了
                    if (released || !generation.isResolveCurrent(gen)) return@post
                    if (resetSurface) resetSurfaceAndCodec()
                    applyUrl(info.url, gen, catchupStartAtSec)
                    // 每次成功取到新的 net video info 都按新间隔重排续期（官方 TVK 也在 onNetVideoInfo 里重排）
                    scheduleVkeyRenewal(VkeyRenewal.delayMs(renewIntervalSec))
                }
            } catch (t: Throwable) {
                if (released || !generation.isResolveCurrent(gen)) {
                    if (t !is CancellationException) {
                        Log.d(TAG, "resolve for ${channel.name} discarded (stale): $t")
                    }
                    return@execute
                }
                Log.e(TAG, "resolve failed for ${channel.name}", t)
                mainHandler.post {
                    if (released || !generation.isResolveCurrent(gen)) return@post
                    if (renewing) {
                        // 和官方 TVK 一样：续期失败只记日志，不重排、不弹重连，旧流继续放。
                        // 恢复旧流的看门狗（beginSwitch 把代数推进了）；这条流可能在续期这一小段里
                        // 刚好卡住，期间的状态回调都被丢掉了，按当前状态补一次检查，
                        // 不然 15 秒看门狗不会重新武装。真到期了由它按断流处理，页面照常重连
                        generation.cancelPendingSwitch()
                        if (player.playbackState == Player.STATE_BUFFERING) scheduleStallCheck()
                        Log.w(TAG, "vkey renew failed for ${channel.name}: ${t.message}")
                        return@post
                    }
                    cancelWatchdogs()
                    listener.onError(t.message ?: "取流失败")
                }
            }
        }
    }

    private fun applyUrl(url: String, gen: Int, catchupStartAtSec: Long?) {
        generation.onApplied(gen)
        appliedUrl = url
        renderedSinceApply = false
        stallReported = false
        videoDecoder = null
        videoMimeType = null
        cancelWatchdogs()
        this.catchupStartAtSec = catchupStartAtSec
        if (catchupStartAtSec != null) {
            CatchupSessions.activate(
                CatchupSessions.Session(
                    playlistUrl = url,
                    startAtSec = catchupStartAtSec,
                    rewriter = CatchupPlaylistRewriter(catchupStartAtSec) { YspClient.serverNowSec() },
                ),
            )
            listener.onCatchupStreamApplied(catchupStartAtSec)
        } else {
            CatchupSessions.clearAll()
        }
        player.setMediaItem(
            MediaItem.Builder()
                .setUri(url)
                .setMimeType(MimeTypes.APPLICATION_M3U8)
                .setTag(gen)
                .build(),
        )
        player.prepare()
        // 换台时可能还压着别的应用的瞬态焦点：以播放器当前状态为准重新对齐，别沿用上一路的标志
        suppressedByFocus = player.playbackSuppressionReason ==
            Player.PLAYBACK_SUPPRESSION_REASON_TRANSIENT_AUDIO_FOCUS_LOSS
        val now = SystemClock.uptimeMillis()
        val running = player.playWhenReady && !suppressedByFocus
        firstFrameTimer.arm(now, WATCHDOG_TIMEOUT_MS, running)?.let { delayMs ->
            mainHandler.removeCallbacks(firstFrameRunnable)
            mainHandler.postDelayed(firstFrameRunnable, delayMs)
        }
    }

    /** 现在是不是「要放」的状态（不一定是真在放，可能还在缓冲） */
    val playWhenReady: Boolean
        get() = player.playWhenReady

    /**
     * 最近一次交给播放器 / 正在取流的频道。
     * 换台有 140ms 去抖，页面上的 channelIndex 可能已经滚到下一个台了；
     * 回调里认「实际出画的是哪个台」要用这个，不能用 channelIndex。
     */
    val channel: Channel? get() = currentChannel

    fun pause() {
        player.playWhenReady = false
    }

    fun resume() {
        player.playWhenReady = true
    }

    fun release() {
        if (released) return
        released = true
        suppressedByFocus = false
        generation.stop()
        catchupStartAtSec = null
        CatchupSessions.clearAll()
        mainHandler.removeCallbacksAndMessages(null)
        resolveExecutor.shutdownNow()
        // 先摘掉挂在 SurfaceView 上的监听，窗口销毁时就不会再来碰已经释放的播放器
        player.clearVideoSurfaceView(surfaceView)
        player.release()
    }

    /** 画质档位，取流前设置 */
    fun setDefn(fn: String) {
        defn = fn
    }

    /** 解码偏好。只影响下一次起播；页面换档后会重新 load 当前频道 */
    fun setDecoderMode(mode: DecoderMode) {
        codecSelector.setMode(mode)
    }

    /**
     * 视频画到 SurfaceView 上的缩放方式：SCALE_TO_FIT 拉满整个 Surface（会变形），
     * SCALE_TO_FIT_WITH_CROPPING 保持原始比例铺满并裁掉溢出部分。
     * 「适应屏幕」的留黑边靠缩小画面区域实现，不走这里。
     */
    fun setVideoScalingMode(@C.VideoScalingMode mode: Int) {
        if (videoScalingMode == mode) return
        val renderer = videoRenderer() ?: return
        videoScalingMode = mode
        player.createMessage(renderer)
            .setType(Renderer.MSG_SET_SCALING_MODE)
            .setPayload(mode)
            .send()
    }

    private fun videoRenderer(): Renderer? {
        for (i in 0 until player.rendererCount) {
            if (player.getRendererType(i) == C.TRACK_TYPE_VIDEO) return player.getRenderer(i)
        }
        return null
    }

    /** 换画质：重新取流；切换分辨率时重置解码器与 Surface，避免硬解缩小分辨率残留旧画面。
     *  回看中换档按当前播放位置折算回看时刻，接着看，不从头来。 */
    fun switchQuality(fn: String) {
        defn = fn
        val channel = currentChannel ?: return
        resolveAsync(
            channel = channel,
            targetDefn = fn,
            gen = generation.beginSwitch(),
            resetSurface = true,
            catchupStartAtSec = currentCatchupPosition(),
        )
    }

    /** 回看时已经播到的节目时刻（服务器时间，秒）；普通直播为 null。重取流时折进新的回看起点 */
    private fun currentCatchupPosition(): Long? = catchupStartAtSec?.let { start ->
        if (player.playbackState == Player.STATE_IDLE) start else start + player.currentPosition / 1000
    }

    /** 排下一次 vkey 续期；[delayMs] < 0 表示不续期 */
    private fun scheduleVkeyRenewal(delayMs: Long) {
        mainHandler.removeCallbacks(renewRunnable)
        if (delayMs >= 0L) mainHandler.postDelayed(renewRunnable, delayMs)
    }

    /** 播放器上挂着的那一路，是不是最新要播的 */
    private fun isAppliedCurrent(): Boolean = !released && generation.isAppliedCurrent()

    /** 解码器跑起来之后才出的错：返回出错的解码器名字和 MIME。别的错返回 Pair(null, null) */
    private fun failedDecoder(error: PlaybackException): Pair<String?, String?> {
        val ex = generateSequence(error as Throwable) { it.cause }
            .filterIsInstance<MediaCodecDecoderException>()
            .firstOrNull()
        val info = ex?.codecInfo
        return info?.name to info?.mimeType
    }

    /**
     * 解码器不行就换一个，同一个地址重来。
     * 必须先 `player.stop()` 再重新挂流，否则 ExoPlayer 会留着原解码器继续复用。
     */
    private fun retryWithAnotherDecoder(decoderName: String?, mimeType: String?, catchupStartAtSec: Long?): Boolean {
        val url = appliedUrl
        if (decoderName == null || url == null || !codecSelector.demote(decoderName, mimeType)) return false
        Log.w(TAG, "decoder $decoderName did not work out, restart this stream with another one")
        player.stop()
        applyUrl(url, generation.appliedGeneration, catchupStartAtSec)
        return true
    }

    private fun jumpToLiveEdgeIfNeeded(pausedMs: Long) {
        if (catchupStartAtSec != null) return // 回看接着原位放，不跳
        if (pausedMs <= LIVE_EDGE_SEEK_AFTER_MS || !isAppliedCurrent()) return
        if (player.playbackState == Player.STATE_IDLE) return
        Log.d(TAG, "paused for $pausedMs ms, jump to live edge")
        liveEdgeJumpAt = SystemClock.uptimeMillis()
        player.seekToDefaultPosition()
    }

    private fun scheduleStallCheck() {
        mainHandler.removeCallbacks(stallCheckRunnable)
        mainHandler.postDelayed(stallCheckRunnable, WATCHDOG_TIMEOUT_MS)
    }

    private fun cancelWatchdogs() {
        firstFrameTimer.disarm()
        mainHandler.removeCallbacks(stallCheckRunnable)
        mainHandler.removeCallbacks(firstFrameRunnable)
    }

    companion object {
        private const val TAG = "YspNative"

        /** 默认画质，取值由服务端的画质清单决定 */
        const val DEFAULT_DEFN = YspClient.DEFAULT_DEFN

        private const val WATCHDOG_TIMEOUT_MS = 15_000L
        private const val LIVE_EDGE_SEEK_AFTER_MS = 5_000L
        private const val BUFFERING_AFTER_JUMP_MS = 2_000L

        // 直播缓冲参数：比默认 50s/2.5s 更贴合直播换台，减少起播等待和老设备内存压力
        private const val LIVE_MIN_BUFFER_MS = 15_000
        private const val LIVE_MAX_BUFFER_MS = 30_000
        private const val LIVE_PLAYBACK_BUFFER_MS = 1_500
        private const val LIVE_REBUFFER_MS = 3_000
    }
}
