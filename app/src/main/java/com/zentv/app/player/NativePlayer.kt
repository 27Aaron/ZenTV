package com.zentv.app.player

import android.content.Context
import android.graphics.Outline
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.util.Log
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.widget.FrameLayout
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.DecoderCounters
import androidx.media3.exoplayer.DecoderReuseEvaluation
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.drm.DrmSessionManager
import androidx.media3.exoplayer.hls.HlsExtractorFactory
import androidx.media3.exoplayer.hls.HlsMediaChunkExtractor
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.mediacodec.MediaCodecDecoderException
import androidx.media3.exoplayer.metadata.MetadataOutput
import androidx.media3.exoplayer.text.TextOutput
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorInput
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.text.SubtitleParser
import androidx.media3.extractor.ts.DefaultTsPayloadReaderFactory
import androidx.media3.extractor.ts.TsExtractor
import com.zentv.app.data.Channel
import com.zentv.app.data.DecoderMode
import com.zentv.app.data.Http
import com.zentv.app.data.YspClient
import java.io.ByteArrayOutputStream
import java.util.concurrent.CancellationException
import java.util.concurrent.CountDownLatch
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
         * 回看流被服务端标成了 DRM 加密（liveinfo `encrypt != 0`），我们没有许可密钥解不了。
         * 页面应清掉回看状态、退回直播，并说明这一档暂时看不了。
         */
        fun onCatchupDrmProtected() {}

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

    private val httpFactory: DefaultHttpDataSource.Factory
    private val catchupDataSourceFactory: CatchupDataSourceFactory

    private val player: ExoPlayer

    private val mainHandler = Handler(Looper.getMainLooper())

    /** 最多 4 条后台取流线程且空闲 30 秒回收：连按换台时旧请求慢也不挤占最新一次切台 */
    private val resolveExecutor = ThreadPoolExecutor(
        4,
        4,
        30L,
        TimeUnit.SECONDS,
        LinkedBlockingQueue(),
    ) { r ->
        Thread(r, "ysp-resolve").apply { isDaemon = true }
    }.apply { allowCoreThreadTimeOut(true) }

    /**
     * 换台预取单独一条后台线程：全局只有 1 个预取槽位，单线程即可串行预热且免双线程争抢网络/CPU；
     * 设内核级后台优先级，不和正在起播的流及 UI 动画抢调度。
     */
    private val prefetchExecutor = ThreadPoolExecutor(
        1,
        1,
        30L,
        TimeUnit.SECONDS,
        LinkedBlockingQueue(),
    ) { r ->
        Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
            r.run()
        }, "ysp-prefetch").apply { isDaemon = true }
    }.apply { allowCoreThreadTimeOut(true) }

    private val prefetchLock = Any()

    @Volatile
    private var prefetchSlot: Prefetch? = null

    /** 最近解析或预取过的 3 路直播地址缓存（双台来回切、全屏方向扫台直接 0 ms 命中） */
    private val addressCache = PlayInfoCache()

    /** 最新预取频道的 1 份 m3u8 + 1 个起播首片 TS 内存缓存，命中时 0 ms 直供 ExoPlayer */
    private val prefetchMediaCache = PrefetchMediaCache()

    private val generation = StreamGeneration()

    /** 挂着的这路流的地址。起播阶段解码器出错换人重来时用它 */
    private var appliedUrl: String? = null

    /** 这一路用的视频解码器名字与 MIME，还不知道的时候是空 */
    private var videoDecoder: String? = null
    private var videoMimeType: String? = null

    /** 这一路上报过「卡住了」，还没等到画面恢复 */
    private var stallReported = false

    /** 首帧看门狗计时器（暂停期间冻结剩余时间，不计入超时） */
    private val firstFrameTimer = PausableTimer()

    /** 上次从「放」变成「不放」的时刻 */
    private var pausedAt = SystemClock.uptimeMillis()

    /** 当前是不是被别的应用的瞬态音频焦点压着（此时 playWhenReady 仍然是 true，不会走暂停回调） */
    private var suppressedByFocus = false

    /** 播放器当前是否处于活跃推进态（playWhenReady && !suppressedByFocus），用于边沿记录 [pausedAt] */
    private var playbackActive = true

    /** 上一次主动跳转（回看窗口内 seekTo 或暂停恢复跳到直播最新位置）的时刻，uptimeMillis */
    private var intentionalSeekAt = Long.MIN_VALUE / 4

    /** 下一次 vkey 续期的目标时刻（uptimeMillis）；<= 0 表示未安排 */
    private var renewAtUptimeMs: Long = -1L

    @Volatile
    private var currentChannel: Channel? = null

    @Volatile
    private var released = false

    /**
     * 慢网提示防抖：短暂的分片缓冲（< 2.5 秒）或回看/直播边缘主动跳转后的常规加载（< 3.5 秒）
     * 不打扰用户，只有持续卡顿超过阈值才提示「网络有点慢，正在加载…」。
     */
    private val stallHintRunnable = Runnable {
        if (!isAppliedCurrent() || stallReported || !generation.renderedSinceApply) return@Runnable
        if (player.playbackState != Player.STATE_BUFFERING || !player.playWhenReady || suppressedByFocus) return@Runnable
        stallReported = true
        listener.onStalled()
    }

    /**
     * 缓冲看门狗：进了缓冲就排一个检查，到点还在缓冲就当断流。
     * 分片一直不回来这种卡法 ExoPlayer 自己不报错，只会一直等。
     */
    private val stallCheckRunnable = Runnable {
        if (!isAppliedCurrent()) return@Runnable
        if (player.playbackState != Player.STATE_BUFFERING || !player.playWhenReady || suppressedByFocus) return@Runnable
        Log.w(TAG, "still buffering after $WATCHDOG_TIMEOUT_MS ms, treat as stream lost")
        currentChannel?.let { addressCache.evict(it.pid, defn) }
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
        currentChannel?.let { addressCache.evict(it.pid, defn) }
        cancelWatchdogs()
        listener.onError("没有画面")
    }

    /**
     * vkey 静默续期：播放地址里的票据到期后 CDN 会 403，按官方 TVK 的做法在间隔的 80% 处
     * 重新取一次 net video info。走无缝换台那条路（旧流一直放到新流首帧），用户看不到中断；
     * 回看中按播放器当前真实的播放时刻 [currentCatchupPosition] 重取流，避免窗口内快进/暂停后再续期跳变。
     * 失败和官方一样只记日志、不重试也不惊动页面：旧流还在放，真到期了由缓冲看门狗按断流处理。
     */
    private val renewRunnable = Runnable {
        if (released || !isAppliedCurrent()) return@Runnable
        val channel = currentChannel ?: return@Runnable
        Log.i(TAG, "vkey renew: re-resolve ${channel.name} defn=$defn")
        resolveAsync(
            channel = channel,
            targetDefn = defn,
            gen = generation.beginSwitch(),
            catchupStartAtSec = currentCatchupPosition(),
            renewing = true,
        )
    }

    /**
     * 记下这一路用的视频解码器与 MIME。
     * 无缝换台复用解码器时不会重新触发 onVideoDecoderInitialized，所以不在 applyUrl 清空，
     * 改在解码器释放/停用/player.stop 时清，并在格式变化时同步更新 MIME。
     */
    private val decoderListener = object : AnalyticsListener {
        override fun onVideoDecoderInitialized(
            eventTime: AnalyticsListener.EventTime,
            decoderName: String,
            initializedTimestampMs: Long,
            initializationDurationMs: Long,
        ) {
            if (released || !generation.itemApplied) return
            val tag = player.currentMediaItem?.localConfiguration?.tag
            if (tag is Int && tag != generation.appliedGeneration) return
            videoDecoder = decoderName
            videoMimeType = player.videoFormat?.sampleMimeType
            Log.i(TAG, "video decoder $decoderName initialised in $initializationDurationMs ms")
        }

        override fun onVideoDecoderReleased(
            eventTime: AnalyticsListener.EventTime,
            decoderName: String,
        ) {
            if (videoDecoder == decoderName) {
                videoDecoder = null
            }
        }

        override fun onVideoDisabled(
            eventTime: AnalyticsListener.EventTime,
            decoderCounters: DecoderCounters,
        ) {
            if (released || !generation.itemApplied) return
            videoDecoder = null
            videoMimeType = null
        }

        override fun onVideoInputFormatChanged(
            eventTime: AnalyticsListener.EventTime,
            format: Format,
            decoderReuseEvaluation: DecoderReuseEvaluation?,
        ) {
            if (released || !generation.itemApplied) return
            val tag = player.currentMediaItem?.localConfiguration?.tag
            if (tag is Int && tag != generation.appliedGeneration) return
            videoMimeType = format.sampleMimeType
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
            // 换台/降画质时如果新流分辨率比旧流小，复用硬解可能残留旧帧；软解不复现此问题。按代数最多重建一次
            if (shrank && surfaceResetForGen != gen && !isSoftwareDecoderActive()) {
                val url = appliedUrl ?: return
                surfaceResetForGen = gen
                val catchupAt = currentCatchupPosition()
                Log.w(TAG, "resolution shrank on reused hw codec, recreating surface and decoder")
                resetSurfaceAndCodec()
                applyUrl(url, gen, catchupAt)
            }
        }

        override fun onRenderedFirstFrame() {
            if (released || !generation.itemApplied) return
            val shouldReport = generation.onFirstFrameRendered()
            firstFrameTimer.disarm()
            mainHandler.removeCallbacks(firstFrameRunnable)
            if (shouldReport) {
                Log.d(TAG, "first frame rendered (gen=${generation.appliedGeneration})")
                listener.onPlaying()
            }
        }

        override fun onPlaybackStateChanged(state: Int) {
            if (!isAppliedCurrent()) return
            when (state) {
                Player.STATE_IDLE, Player.STATE_READY -> {
                    if (state == Player.STATE_READY) {
                        Log.d(TAG, "ready (gen=${generation.appliedGeneration})")
                    }
                    clearStallState()
                }

                Player.STATE_BUFFERING -> {
                    Log.d(TAG, "buffering (gen=${generation.appliedGeneration})")
                    if (player.playWhenReady && !suppressedByFocus) {
                        scheduleStallHintIfNeeded()
                        scheduleStallCheck()
                    }
                }

                Player.STATE_ENDED -> {
                    cancelWatchdogs()
                    stallReported = false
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
            if (released) return
            syncPlaybackActive()
            if (!playWhenReady &&
                (reason == Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_FOCUS_LOSS ||
                    reason == Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_BECOMING_NOISY) &&
                isAppliedCurrent()
            ) {
                Log.w(TAG, "playback paused by audio event (reason=$reason)")
                listener.onPausedByOtherApp()
            }
        }

        /**
         * 瞬态焦点丢失（来通知、语音助手等）只会改变 suppression reason，playWhenReady 仍是 true，
         * 不会走 [onPlayWhenReadyChanged]。这里按暂停处理，把看门狗一起冻住：
         * 否则别的应用一直占着焦点时，15 秒看门狗会把正常起播误判成断流或「就绪却不出帧」。
         */
        override fun onPlaybackSuppressionReasonChanged(suppressionReason: Int) {
            if (released) return
            val suppressed = suppressionReason == Player.PLAYBACK_SUPPRESSION_REASON_TRANSIENT_AUDIO_FOCUS_LOSS
            if (suppressed == suppressedByFocus) return
            // 即使在途切换尚未 apply 也要保持标志同步，避免切换取消后标志滞留导致看门狗永久失效
            suppressedByFocus = suppressed
            syncPlaybackActive()
        }

        override fun onPlayerError(error: PlaybackException) {
            if (!isAppliedCurrent()) return
            cancelWatchdogs()
            // 仅在起播阶段（尚未出帧）才降级解码器并用同一 URL 重试；
            // 已经正常播过一段时间再遇到偶发坏帧，不永久拉黑正常硬解，
            // 也不复用可能已过期的签名地址
            if (!generation.renderedSinceApply) {
                val (badName, badMime) = failedDecoder(error)
                if (retryWithAnotherDecoder(badName, badMime ?: videoMimeType, catchupStartAtSec)) return
            }
            Log.e(TAG, "player error (gen=${generation.appliedGeneration})", error)
            currentChannel?.let { addressCache.evict(it.pid, defn) }
            listener.onError(error.errorCodeName)
        }
    }

    init {
        val appContext = context.applicationContext
        val renderersFactory = object : DefaultRenderersFactory(appContext) {
            override fun buildTextRenderers(
                context: Context,
                output: TextOutput,
                outputLooper: Looper,
                extensionRendererMode: Int,
                out: ArrayList<Renderer>,
            ) = Unit

            override fun buildMetadataRenderers(
                context: Context,
                output: MetadataOutput,
                outputLooper: Looper,
                extensionRendererMode: Int,
                out: ArrayList<Renderer>,
            ) = Unit

            override fun buildCameraMotionRenderers(
                context: Context,
                extensionRendererMode: Int,
                out: ArrayList<Renderer>,
            ) = Unit

            override fun buildImageRenderers(out: ArrayList<Renderer>) = Unit
        }
            .setEnableDecoderFallback(true)
            .setMediaCodecSelector(codecSelector)
        httpFactory = DefaultHttpDataSource.Factory()
            .setUserAgent(Http.UA)
            .setAllowCrossProtocolRedirects(true)
        catchupDataSourceFactory = CatchupDataSourceFactory(httpFactory, prefetchMediaCache)
        // vkey 过期或陈旧预取收到 CDN 403/410 时立刻失败让页面重新取流，不白等默认 6~15 秒重试退避
        val fastFailAuthPolicy = object : DefaultLoadErrorHandlingPolicy() {
            override fun getRetryDelayMsFor(loadErrorInfo: LoadErrorHandlingPolicy.LoadErrorInfo): Long {
                val ex = loadErrorInfo.exception
                if (ex is HttpDataSource.InvalidResponseCodeException &&
                    (ex.responseCode == 403 || ex.responseCode == 410)
                ) {
                    return C.TIME_UNSET
                }
                return super.getRetryDelayMsFor(loadErrorInfo)
            }
        }
        // DLNA 直播与回看分片都是纯 MPEG-TS：直包 TsExtractor 省去首片多格式嗅探与虚假 CEA-608 字幕轨开销，
        // 并配合三参 ExoPlayer.Builder 切断 DefaultExtractorsFactory / 字幕 / fMP4 / MP3 / DRM 死依赖；
        // 调小直播起播和最大缓冲，加快换台出画，也降低老盒子内存占用；
        // 数据源带回看拦截：普通直播时纯透传，回看时改写播放列表（见 CatchupDataSource）
        val tsExtractorFactory = HlsExtractorFactory { _, format, muxedCaptionFormats, timestampAdjuster, _, _, _ ->
            var flags = DefaultTsPayloadReaderFactory.FLAG_ALLOW_NON_IDR_KEYFRAMES or
                DefaultTsPayloadReaderFactory.FLAG_IGNORE_SPLICE_INFO_STREAM
            val codecs = format.codecs
            if (!codecs.isNullOrEmpty()) {
                if (!MimeTypes.containsCodecsCorrespondingToMimeType(codecs, MimeTypes.AUDIO_AAC)) {
                    flags = flags or DefaultTsPayloadReaderFactory.FLAG_IGNORE_AAC_STREAM
                }
                if (!MimeTypes.containsCodecsCorrespondingToMimeType(codecs, MimeTypes.VIDEO_H264)) {
                    flags = flags or DefaultTsPayloadReaderFactory.FLAG_IGNORE_H264_STREAM
                }
            }
            val captionFormats = if (muxedCaptionFormats != null) {
                flags = flags or DefaultTsPayloadReaderFactory.FLAG_OVERRIDE_CAPTION_DESCRIPTORS
                muxedCaptionFormats
            } else {
                emptyList()
            }
            val tsExtractor = TsExtractor(
                TsExtractor.MODE_HLS,
                TsExtractor.FLAG_EMIT_RAW_SUBTITLE_DATA,
                SubtitleParser.Factory.UNSUPPORTED,
                timestampAdjuster,
                DefaultTsPayloadReaderFactory(flags, captionFormats),
                TsExtractor.DEFAULT_TIMESTAMP_SEARCH_BYTES,
            )
            object : HlsMediaChunkExtractor {
                private val positionHolder = PositionHolder()
                override fun init(extractorOutput: ExtractorOutput) = tsExtractor.init(extractorOutput)
                override fun read(extractorInput: ExtractorInput): Boolean =
                    tsExtractor.read(extractorInput, positionHolder) == Extractor.RESULT_CONTINUE
                override fun isPackedAudioExtractor(): Boolean = false
                override fun isReusable(): Boolean = true
                override fun recreate(): HlsMediaChunkExtractor =
                    throw IllegalStateException("TsExtractor is reusable")
                override fun onTruncatedSegmentParsed() = tsExtractor.seek(0L, 0L)
            }
        }
        val mediaSourceFactory = HlsMediaSource.Factory(catchupDataSourceFactory)
            .setExtractorFactory(tsExtractorFactory)
            .setDrmSessionManagerProvider { DrmSessionManager.DRM_UNSUPPORTED }
            .setLoadErrorHandlingPolicy(fastFailAuthPolicy)
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                LIVE_MIN_BUFFER_MS,
                LIVE_MAX_BUFFER_MS,
                LIVE_PLAYBACK_BUFFER_MS,
                LIVE_REBUFFER_MS,
            )
            .setTargetBufferBytes(LIVE_TARGET_BUFFER_BYTES)
            .build()
        player = ExoPlayer.Builder(appContext, renderersFactory, mediaSourceFactory)
            .setLooper(Looper.getMainLooper())
            .setLoadControl(loadControl)
            .setHandleAudioBecomingNoisy(true)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(C.USAGE_MEDIA)
                    .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
                    .build(),
                /* handleAudioFocus= */ true,
            )
            .build()
            .also {
                it.playWhenReady = true
                it.addListener(playerListener)
                it.addAnalyticsListener(decoderListener)
            }
        attachSurfaceView()
    }

    private fun attachSurfaceView() {
        videoContainer.addView(
            surfaceView,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )
        player.setVideoSurfaceView(surfaceView)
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
        // 保留刚刚测出的 lastVideoWidth/Height/PixelRatio，避免重连窗口内侧栏预览框在 4:3 ↔ 16:9 之间闪跳
        videoDecoder = null
        videoMimeType = null
        player.clearVideoSurfaceView(surfaceView)
        videoContainer.removeView(surfaceView)
        surfaceView = createSurfaceView(videoContainer.context)
        attachSurfaceView()
    }

    private fun clearCodecAndVideoSize() {
        lastVideoWidth = 0
        lastVideoHeight = 0
        lastPixelRatio = 1f
        videoDecoder = null
        videoMimeType = null
    }

    private fun isSoftwareDecoderActive(): Boolean =
        videoDecoder?.let { VendorCodecSelector.isSoftwareName(it) } == true

    /**
     * 起播。调用方此时已用遮罩盖住画面，所以先把当前这路停掉：
     * 不能让上一路的声音在黑屏底下继续响。
     *
     * [catchupStartAtSec] 非空 = 回看起播：从该时刻（服务器时间，秒）开始放。
     */
    fun load(channel: Channel, catchupStartAtSec: Long? = null) {
        currentChannel = channel
        addressCache.evict(channel.pid, defn)
        val gen = generation.beginLoad()
        cancelWatchdogs()
        player.stop()
        clearCodecAndVideoSize()
        if (!player.playWhenReady) player.playWhenReady = true
        resolveAsync(channel, defn, gen, catchupStartAtSec, usePrefetch = false)
    }

    /**
     * 停播，把流从播放器上摘下来：解码器和缓冲都放掉，也不再刷新 m3u8。
     * 页面退到后台时用。回到前台要重新 [load]。
     */
    fun stop() {
        generation.stop()
        cancelWatchdogs()
        cancelPrefetch()
        addressCache.clear()
        clearVkeyRenewal()
        suppressedByFocus = false
        playbackActive = player.playWhenReady
        catchupStartAtSec = null
        catchupDataSourceFactory.clearSession()
        player.stop()
        clearCodecAndVideoSize()
    }

    /** 换台：复用同一个播放器实例，当前这路一直放到新流出画面为止 */
    fun switch(channel: Channel, catchupStartAtSec: Long? = null) {
        currentChannel = channel
        val gen = generation.beginSwitch()
        if (!player.playWhenReady) player.playWhenReady = true
        resolveAsync(channel, defn, gen, catchupStartAtSec)
    }

    /**
     * 尝试在当前已加载的回看 VOD 播放列表内直接跳转，免去重新走 liveinfo + 列表改写。
     * 目标落在已加载窗口内时直接 seekTo 并返回 true；否则返回 false，由调用方回落到 [switch]。
     */
    fun seekCatchup(targetSec: Long): Boolean {
        if (!isAppliedCurrent()) return false
        val streamStart = catchupStartAtSec ?: return false
        val state = player.playbackState
        if (state != Player.STATE_READY && state != Player.STATE_BUFFERING) return false
        if (!player.isCurrentMediaItemSeekable) return false
        val durationMs = player.duration
        if (durationMs == C.TIME_UNSET) return false
        val offsetMs = CatchupSeekWindow.inWindowOffsetMs(streamStart, targetSec, durationMs) ?: return false
        Log.d(TAG, "catchup in-window seekTo ${offsetMs}ms (start=$streamStart target=$targetSec dur=${durationMs}ms)")
        intentionalSeekAt = SystemClock.uptimeMillis()
        player.seekTo(offsetMs)
        return true
    }

    /**
     * 取消尚未落到播放器上的无缝换台/换画质：作废在途取流，
     * 保留当前仍在播放的那路流为活跃流（看门狗、vkey 续期和断流监听继续生效）。
     */
    fun cancelPendingSwitch() {
        generation.cancelPendingSwitch()
        rescheduleExistingVkeyRenewal()
        reconcileActiveStreamState()
    }

    /**
     * 侧边栏滚到/按下某个台，或电视全屏稳态方向预测时提前取流（尽力而为，失败静默）。
     *
     * - [immediate] 为假时等停下 [PREFETCH_DEBOUNCE_MS] 再跑，长按连滚只取最后停下来的那个台；
     *   手机 `ACTION_DOWN` 按下或电视延迟邻居预取传 true，立刻发请求抢跑；
     * - [warmMedia] 为真时地址到手后再预热 CDN/m3u8；邻居静默预取传 false，只缓存轻量地址零媒体流量。
     */
    fun prefetch(channel: Channel, immediate: Boolean = false, warmMedia: Boolean = true) {
        if (released) return
        // 滚回正在看的台：之前为别的台做的预取没用了，放掉
        if (channel == currentChannel) {
            if (warmMedia) cancelPrefetch()
            return
        }
        val targetDefn = defn
        // 仅地址预取且多槽缓存里已有保鲜地址：无需重复发起网络请求
        if (!warmMedia && addressCache.getFresh(channel.pid, targetDefn, SystemClock.elapsedRealtime()) != null) {
            return
        }
        val existing = synchronized(prefetchLock) {
            val current = prefetchSlot
            if (current != null &&
                !current.canceled &&
                current.channel == channel &&
                current.defn == targetDefn &&
                (current.warmMedia || !warmMedia)
            ) {
                current
            } else {
                null
            }
        }
        if (existing != null) {
            if (!existing.submitted) {
                if (immediate) {
                    mainHandler.removeCallbacks(prefetchLaunchRunnable)
                    existing.submitted = true
                    launchPrefetch(existing)
                }
                return
            }
            val completed = existing.info
            val stillValid = !existing.done || (
                completed != null &&
                    PrefetchPolicy.isFresh(
                        (SystemClock.elapsedRealtime() - existing.readyAtMs).coerceAtLeast(0L),
                        completed.renewIntervalSec,
                    ) &&
                    (!warmMedia || prefetchMediaCache.hasFreshPlaylist(completed.url))
                )
            if (stillValid) return
        }
        val slot = Prefetch(channel, targetDefn, warmMedia)
        val previous = synchronized(prefetchLock) {
            val old = prefetchSlot
            prefetchSlot = slot
            old
        }
        previous?.cancel()
        // 排着的都是滚动路过的台，没必要再跑；只留最后停下来的那一次
        prefetchExecutor.queue.clear()
        mainHandler.removeCallbacks(prefetchLaunchRunnable)
        if (immediate) {
            slot.submitted = true
            launchPrefetch(slot)
        } else {
            mainHandler.postDelayed(prefetchLaunchRunnable, PREFETCH_DEBOUNCE_MS)
        }
    }

    /** 去抖结束：滚动停下来了，开始取当前槽位这一路 */
    private val prefetchLaunchRunnable = Runnable {
        val slot = synchronized(prefetchLock) { prefetchSlot } ?: return@Runnable
        if (slot.canceled || slot.submitted) return@Runnable
        slot.submitted = true
        launchPrefetch(slot)
    }

    private fun launchPrefetch(slot: Prefetch) {
        prefetchExecutor.execute {
            if (released || slot.canceled || prefetchSlot !== slot) {
                slot.done = true
                return@execute
            }
            slot.running = true
            Log.d(TAG, "prefetch ${slot.channel.name} defn=${slot.defn} warm=${slot.warmMedia}")
            try {
                val nowMs = SystemClock.elapsedRealtime()
                val cached = addressCache.getFresh(slot.channel.pid, slot.defn, nowMs)
                val info = if (cached != null) {
                    slot.complete(cached.first, readyAtMs = nowMs - cached.second)
                    cached.first
                } else {
                    val fresh = YspClient.resolve(
                        channel = slot.channel,
                        defn = slot.defn,
                        timeoutMs = PREFETCH_TIMEOUT_MS,
                    ) { released || slot.canceled || prefetchSlot !== slot }
                    val readyAt = SystemClock.elapsedRealtime()
                    addressCache.put(slot.channel.pid, slot.defn, fresh, readyAt)
                    slot.complete(fresh, readyAtMs = readyAt)
                    fresh
                }
                // 地址到手后再预热 CDN 并把 m3u8 + 起播首片 TS 缓存在内存里，
                // 真切台时 ExoPlayer 直接 0 ms 内存直供；若换台线程已认领此槽位或仅做地址预取则跳过
                if (slot.warmMedia && !released && !slot.canceled && prefetchSlot === slot) {
                    runCatching {
                        warmUpPlaylist(slot.channel.name, info.url) {
                            released || slot.canceled || prefetchSlot !== slot
                        }
                    }.onFailure {
                        Log.d(TAG, "prefetch warm-up for ${slot.channel.name} failed: ${it.message}")
                    }
                }
            } catch (t: Throwable) {
                if (!slot.canceled && t !is CancellationException) {
                    Log.d(TAG, "prefetch ${slot.channel.name} failed: ${t.message}")
                }
                slot.cancel()
            } finally {
                slot.done = true
            }
        }
    }

    private fun warmUpPlaylist(channelName: String, url: String, isCanceled: () -> Boolean) {
        if (isCanceled() || prefetchMediaCache.hasFreshPlaylist(url)) return
        val playlistResp = downloadToMemory(
            url = url,
            maxBytes = PREFETCH_WARM_MAX_BYTES,
            initialCapacity = PREFETCH_PLAYLIST_INIT_BYTES,
            chunkBytes = 4096,
            isCanceled = isCanceled,
        ) ?: return
        val parsed = HlsPrefetchParser.parseStartSegment(playlistResp.bytes, playlistResp.effectiveUri)
        if (isCanceled()) return
        prefetchMediaCache.putPlaylist(
            requestUrl = url,
            effectiveUri = playlistResp.effectiveUri,
            responseHeaders = playlistResp.headers,
            bytes = playlistResp.bytes,
            targetDurationSec = parsed?.targetDurationSec ?: 0,
        )
        val startSegmentUrl = parsed?.startSegmentUrl ?: return
        if (isCanceled()) return
        val segResp = downloadToMemory(
            url = startSegmentUrl,
            maxBytes = PREFETCH_SEGMENT_MAX_BYTES,
            initialCapacity = PREFETCH_SEGMENT_INIT_BYTES,
            chunkBytes = 16 * 1024,
            isCanceled = isCanceled,
        ) ?: return
        if (isCanceled()) return
        prefetchMediaCache.putSegment(
            requestUrl = startSegmentUrl,
            effectiveUri = segResp.effectiveUri,
            responseHeaders = segResp.headers,
            bytes = segResp.bytes,
        )
        Log.d(
            TAG,
            "prefetch warmed $channelName: m3u8=${playlistResp.bytes.size}B, startTs=${segResp.bytes.size}B",
        )
    }

    private class DownloadedPayload(
        val effectiveUri: String,
        val headers: Map<String, List<String>>,
        val bytes: ByteArray,
    )

    private fun downloadToMemory(
        url: String,
        maxBytes: Int,
        initialCapacity: Int,
        chunkBytes: Int,
        isCanceled: () -> Boolean,
    ): DownloadedPayload? {
        val dataSource = httpFactory.createDataSource()
        return try {
            val contentLength = dataSource.open(DataSpec(Uri.parse(url)))
            if (isCanceled() || contentLength > maxBytes.toLong()) return null
            val effectiveUri = (dataSource.uri ?: Uri.parse(url)).toString()
            val headers = dataSource.responseHeaders
            val cap = if (contentLength in 1L..maxBytes.toLong()) contentLength.toInt() else initialCapacity
            val out = ByteArrayOutputStream(cap)
            val buf = ByteArray(chunkBytes)
            var total = 0
            while (!isCanceled()) {
                val n = dataSource.read(buf, 0, buf.size)
                if (n == C.RESULT_END_OF_INPUT) break
                total += n
                if (total > maxBytes) return null
                out.write(buf, 0, n)
            }
            if (isCanceled() || total == 0) return null
            DownloadedPayload(effectiveUri, headers, out.toByteArray())
        } finally {
            runCatching { dataSource.close() }
        }
    }

    /** 一次预取。`running == false` 说明任务还在队列里没开始跑，换台不用等它，自己取更快。 */
    private class Prefetch(
        val channel: Channel,
        val defn: String,
        val warmMedia: Boolean,
    ) {
        private val latch = CountDownLatch(1)

        /** 仅主线程读写：防重复提交到线程池 */
        var submitted = false

        @Volatile
        var running = false

        @Volatile
        var done = false

        @Volatile
        var canceled = false

        @Volatile
        var info: YspClient.PlayInfo? = null

        @Volatile
        var readyAtMs: Long = 0L

        fun complete(value: YspClient.PlayInfo, readyAtMs: Long = SystemClock.elapsedRealtime()) {
            if (canceled) return
            this.readyAtMs = readyAtMs
            info = value
            latch.countDown()
        }

        fun cancel() {
            canceled = true
            latch.countDown()
        }

        /** 等结果；超时、被取消或 [isStale] 变真就返回 null */
        fun await(timeoutMs: Long, isStale: () -> Boolean): YspClient.PlayInfo? {
            val deadline = SystemClock.elapsedRealtime() + timeoutMs
            while (true) {
                if (isStale() || canceled) return null
                val left = deadline - SystemClock.elapsedRealtime()
                if (left <= 0L) return null
                if (latch.await(minOf(left, POLL_MS), TimeUnit.MILLISECONDS)) {
                    return if (canceled) null else info
                }
            }
        }

        private companion object {
            /** 等待时多久看一眼代际，换台被顶掉后及时放手 */
            const val POLL_MS = 100L
        }
    }

    /**
     * 真正的换台/续期开始了：和它无关的预取让路，别占网络。
     * 同一路的预取留着，[takePrefetched] 马上要用。
     */
    private fun dropStalePrefetch(channel: Channel, targetDefn: String) {
        val stale = synchronized(prefetchLock) {
            val slot = prefetchSlot
            if (slot != null && (slot.channel != channel || slot.defn != targetDefn)) {
                prefetchSlot = null
                slot
            } else {
                null
            }
        }
        stale?.cancel()
        if (stale != null) prefetchMediaCache.clear()
    }

    /** 停播、退后台时把预取一并放掉，不占网络也不留排着的任务与首片内存 */
    private fun cancelPrefetch() {
        mainHandler.removeCallbacks(prefetchLaunchRunnable)
        val slot = synchronized(prefetchLock) {
            val old = prefetchSlot
            prefetchSlot = null
            old
        }
        slot?.cancel()
        prefetchExecutor.queue.clear()
        prefetchMediaCache.clear()
    }

    /** 内存吃紧时释放预取的 m3u8 与起播首片缓冲，不影响当前播放 */
    fun trimCaches() {
        prefetchMediaCache.clear()
    }

    /**
     * 有匹配的预取就用它。任务还没开始跑就直接作废——自己取比等队列快；
     * 已经开始跑了最多等 [PrefetchPolicy.JOIN_TIMEOUT_MS]，取到的地址太旧也重新取。
     */
    private fun takePrefetched(channel: Channel, targetDefn: String, gen: Int): Pair<YspClient.PlayInfo, Long>? {
        val slot = synchronized(prefetchLock) {
            val current = prefetchSlot
            if (current != null && current.channel == channel && current.defn == targetDefn) current else null
        }
        if (slot != null) {
            if (!slot.running) {
                synchronized(prefetchLock) { if (prefetchSlot === slot) prefetchSlot = null }
                slot.cancel()
            } else {
                val info = slot.await(PrefetchPolicy.JOIN_TIMEOUT_MS) {
                    released || !generation.isResolveCurrent(gen)
                }
                synchronized(prefetchLock) { if (prefetchSlot === slot) prefetchSlot = null }
                if (released || !generation.isResolveCurrent(gen)) {
                    slot.cancel()
                    throw CancellationException("superseded")
                }
                if (info != null) {
                    val ageMs = (SystemClock.elapsedRealtime() - slot.readyAtMs).coerceAtLeast(0L)
                    if (PrefetchPolicy.isFresh(ageMs, info.renewIntervalSec)) {
                        Log.i(TAG, "prefetch hit for ${channel.name} defn=${info.defn} age=${ageMs}ms")
                        return info to ageMs
                    }
                    Log.d(TAG, "prefetch for ${channel.name} too old (${ageMs}ms), resolve again")
                } else {
                    slot.cancel()
                    Log.d(TAG, "prefetch for ${channel.name} not ready in time or failed, resolve again")
                }
            }
        }
        val cached = addressCache.getFresh(channel.pid, targetDefn, SystemClock.elapsedRealtime())
        if (cached != null) {
            Log.i(TAG, "address cache hit for ${channel.name} defn=${cached.first.defn} age=${cached.second}ms")
        }
        return cached
    }

    private fun resolveFresh(
        channel: Channel,
        targetDefn: String,
        catchupStartAtSec: Long?,
        gen: Int,
    ): YspClient.PlayInfo = YspClient.resolve(channel, targetDefn, catchupStartAtSec) {
        released || !generation.isResolveCurrent(gen)
    }

    private fun resolveAsync(
        channel: Channel,
        targetDefn: String,
        gen: Int,
        catchupStartAtSec: Long?,
        renewing: Boolean = false,
        usePrefetch: Boolean = true,
    ) {
        if (released) return
        // 每次取流都取消排着的续期；成功后按新地址的间隔重排
        mainHandler.removeCallbacks(renewRunnable)
        // 预取与地址缓存只服务普通直播换台；冷启动/重试、回看、续期和换画质都走新鲜取流
        val liveSwitch = usePrefetch && !renewing && catchupStartAtSec == null
        if (liveSwitch) {
            dropStalePrefetch(channel, targetDefn)
        } else {
            // 预取的是直播地址，这些路径用不上，放掉
            cancelPrefetch()
        }
        resolveExecutor.execute {
            if (released || !generation.isResolveCurrent(gen)) return@execute
            try {
                var prefetchedAgeMs = -1L
                var info = if (liveSwitch) {
                    val hit = takePrefetched(channel, targetDefn, gen)
                    if (hit != null) {
                        prefetchedAgeMs = hit.second
                        hit.first
                    } else {
                        resolveFresh(channel, targetDefn, catchupStartAtSec, gen).also { fresh ->
                            addressCache.put(channel.pid, targetDefn, fresh, SystemClock.elapsedRealtime())
                        }
                    }
                } else {
                    resolveFresh(channel, targetDefn, catchupStartAtSec, gen).also { fresh ->
                        if (catchupStartAtSec == null && !fresh.drmProtected) {
                            addressCache.put(channel.pid, targetDefn, fresh, SystemClock.elapsedRealtime())
                        }
                    }
                }
                // 不可播音轨（如 acode=16 AVS Audio Vivid 3A）：在后台取流线程就地回退一次，
                // 保住无缝换台不黑闪，且不依赖页面回调重入（严格最多回退 1 次）。
                var fallbackFn: String? = null
                if (!(catchupStartAtSec != null && info.drmProtected)) {
                    AudioCapability.pickPlayableFallback(info.definitions, info.defn)?.let { fn ->
                        if (released || !generation.isResolveCurrent(gen)) return@execute
                        Log.w(TAG, "quality ${info.defn} can't be played on this device, fall back to $fn")
                        fallbackFn = fn
                        prefetchedAgeMs = -1L
                        info = resolveFresh(channel, fn, catchupStartAtSec, gen).also { fresh ->
                            if (catchupStartAtSec == null && !fresh.drmProtected) {
                                addressCache.put(channel.pid, fn, fresh, SystemClock.elapsedRealtime())
                            }
                        }
                    }
                }
                val finalInfo = info
                val finalAgeMs = prefetchedAgeMs
                val finalFallbackFn = fallbackFn
                mainHandler.post {
                    if (released || !generation.isResolveCurrent(gen)) return@post
                    if (catchupStartAtSec != null && finalInfo.drmProtected) {
                        // DRM 回看流：没有许可密钥，密文交给解码器只会花屏、停在旧帧上。
                        // 取消这次无缝切换，旧流（通常是同一频道的直播）继续放；
                        // 续期定时器在开头被停了，这里补回去。
                        Log.w(
                            TAG,
                            "catchup for ${channel.name} is DRM protected, keep current stream and fall back to live",
                        )
                        cancelPendingSwitch()
                        listener.onCatchupDrmProtected()
                        return@post
                    }
                    if (finalFallbackFn != null) defn = finalFallbackFn
                    listener.onDefinitions(finalInfo.definitions, finalInfo.defn)
                    // 页面可能在 onDefinitions 里当场又起了一路，这一路就作废了
                    if (released || !generation.isResolveCurrent(gen)) return@post
                    applyUrl(finalInfo.url, gen, catchupStartAtSec)
                    // 每次成功取到新的 net video info 都按新间隔重排续期（官方 TVK 也在 onNetVideoInfo 里重排）。
                    // 预取来的地址已经放了一会儿，续期点要相应提前
                    scheduleVkeyRenewal(
                        if (finalAgeMs >= 0L) {
                            PrefetchPolicy.renewDelayMs(finalInfo.renewIntervalSec, finalAgeMs)
                        } else {
                            VkeyRenewal.delayMs(finalInfo.renewIntervalSec)
                        },
                    )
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
                        // 清掉已过期的续期截止点，避免后续 cancelPendingSwitch 误将其复活；
                        // 恢复旧流的看门狗（beginSwitch 把代数推进了）；这条流可能在续期这一小段里
                        // 刚好卡住，期间的状态回调都被丢掉了，按当前状态补一次检查，
                        // 不然 15 秒看门狗不会重新武装。真到期了由它按断流处理，页面照常重连
                        clearVkeyRenewal()
                        generation.cancelPendingSwitch()
                        Log.w(TAG, "vkey renew failed for ${channel.name}: ${t.message}")
                        reconcileActiveStreamState()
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
        stallReported = false
        cancelWatchdogs()
        this.catchupStartAtSec = catchupStartAtSec
        if (catchupStartAtSec != null) {
            catchupDataSourceFactory.activateSession(
                CatchupDataSourceFactory.Session(
                    playlistUrl = url,
                    rewriter = CatchupPlaylistRewriter(catchupStartAtSec) { YspClient.serverNowSec() },
                ),
            )
            listener.onCatchupStreamApplied(catchupStartAtSec)
        } else {
            catchupDataSourceFactory.clearSession()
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
        if (playbackActive && !running) pausedAt = now
        playbackActive = running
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
        playbackActive = false
        generation.stop()
        cancelPrefetch()
        addressCache.clear()
        clearVkeyRenewal()
        catchupStartAtSec = null
        catchupDataSourceFactory.clearSession()
        mainHandler.removeCallbacksAndMessages(null)
        resolveExecutor.shutdownNow()
        prefetchExecutor.shutdownNow()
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
        player.videoScalingMode = mode
    }

    /**
     * 换画质：走无缝切换（升档或软解无黑闪）；
     * 若硬解发生分辨率缩小导致残留旧帧，由 [playerListener] 的 `onVideoSizeChanged` 自动重建 Surface 与解码器。
     * 回看中换档按当前播放位置折算回看时刻，接着看，不从头来。
     */
    fun switchQuality(fn: String) {
        defn = fn
        val channel = currentChannel ?: return
        val catchupAt = currentCatchupPosition()
        val gen = generation.beginSwitch()
        if (!player.playWhenReady) player.playWhenReady = true
        resolveAsync(
            channel = channel,
            targetDefn = fn,
            gen = gen,
            catchupStartAtSec = catchupAt,
            usePrefetch = false,
        )
    }

    /** 回看时已经播到的节目时刻（服务器时间，秒）；普通直播为 null。重取流时折进新的回看起点 */
    private fun currentCatchupPosition(): Long? = catchupStartAtSec?.let { start ->
        if (player.playbackState == Player.STATE_IDLE) {
            start
        } else {
            start + (player.currentPosition / 1000).coerceAtLeast(0L)
        }
    }

    /** 排下一次 vkey 续期；[delayMs] < 0 表示不续期 */
    private fun scheduleVkeyRenewal(delayMs: Long) {
        mainHandler.removeCallbacks(renewRunnable)
        if (delayMs >= 0L) {
            renewAtUptimeMs = SystemClock.uptimeMillis() + delayMs
            mainHandler.postDelayed(renewRunnable, delayMs)
        } else {
            renewAtUptimeMs = -1L
        }
    }

    private fun clearVkeyRenewal() {
        mainHandler.removeCallbacks(renewRunnable)
        renewAtUptimeMs = -1L
    }

    /** 取消在途切换 / 回退旧流时，按原续期截止点恢复剩余续期定时 */
    private fun rescheduleExistingVkeyRenewal() {
        val remaining = VkeyRenewal.remainingDelayMs(renewAtUptimeMs, SystemClock.uptimeMillis())
        if (remaining >= 0L) scheduleVkeyRenewal(remaining)
    }

    /**
     * 收敛 `playWhenReady` 与瞬态音频焦点压制为单一活跃态：
     * - 仅在 活跃 -> 非活跃 边沿记一次 [pausedAt]，避免二次暂停覆盖真实暂停起点；
     * - 非活跃 -> 活跃 边沿恢复首帧看门狗、按真实暂停时长决定是否跳回直播头并补挂缓冲看门狗。
     */
    private fun syncPlaybackActive(now: Long = SystemClock.uptimeMillis()) {
        val active = player.playWhenReady && !suppressedByFocus
        if (active == playbackActive) return
        playbackActive = active
        if (!active) {
            pausedAt = now
            // 暂停时冻结首帧看门狗剩余时间、取消缓冲检查与慢网提示
            firstFrameTimer.pause(now)
            mainHandler.removeCallbacks(stallHintRunnable)
            mainHandler.removeCallbacks(stallCheckRunnable)
            mainHandler.removeCallbacks(firstFrameRunnable)
            return
        }
        firstFrameTimer.resume(now)?.let { remainingMs ->
            mainHandler.removeCallbacks(firstFrameRunnable)
            mainHandler.postDelayed(firstFrameRunnable, remainingMs)
        }
        jumpToLiveEdgeIfNeeded(now - pausedAt)
        if (isAppliedCurrent() && player.playbackState == Player.STATE_BUFFERING) {
            scheduleStallHintIfNeeded()
            scheduleStallCheck()
        }
    }

    /**
     * 在途切换被取消或静默续期失败、旧流重新成为活跃流后，按播放器当前真实状态补齐看门狗、
     * 首帧单次上报与终止/出错事件，防止在切换窗口内被代数过滤丢掉的事件导致播放卡死或误杀硬解。
     */
    private fun reconcileActiveStreamState() {
        if (!isAppliedCurrent()) return
        suppressedByFocus = player.playbackSuppressionReason ==
            Player.PLAYBACK_SUPPRESSION_REASON_TRANSIENT_AUDIO_FOCUS_LOSS
        player.playerError?.let { err ->
            cancelWatchdogs()
            if (!generation.renderedSinceApply) {
                val (badName, badMime) = failedDecoder(err)
                if (retryWithAnotherDecoder(badName, badMime ?: videoMimeType, catchupStartAtSec)) return
            }
            listener.onError(err.errorCodeName)
            return
        }
        val now = SystemClock.uptimeMillis()
        syncPlaybackActive(now)
        when (player.playbackState) {
            Player.STATE_IDLE, Player.STATE_READY -> clearStallState()

            Player.STATE_BUFFERING -> {
                if (playbackActive) {
                    scheduleStallHintIfNeeded()
                    scheduleStallCheck()
                }
            }

            Player.STATE_ENDED -> {
                cancelWatchdogs()
                stallReported = false
                if (catchupStartAtSec != null) {
                    listener.onCatchupWindowEnded()
                } else {
                    listener.onStreamLost()
                }
                return
            }
        }
        if (generation.renderedSinceApply) {
            if (generation.consumePendingPlayingReport()) {
                Log.d(TAG, "first frame rendered (gen=${generation.appliedGeneration})")
                listener.onPlaying()
            }
        } else {
            firstFrameTimer.currentDelayMs(now)?.let { delayMs ->
                mainHandler.removeCallbacks(firstFrameRunnable)
                mainHandler.postDelayed(firstFrameRunnable, delayMs)
            }
        }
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
        clearCodecAndVideoSize()
        applyUrl(url, generation.appliedGeneration, catchupStartAtSec)
        return true
    }

    private fun jumpToLiveEdgeIfNeeded(pausedMs: Long) {
        if (catchupStartAtSec != null) return // 回看接着原位放，不跳
        if (pausedMs <= LIVE_EDGE_SEEK_AFTER_MS || !isAppliedCurrent()) return
        if (player.playbackState == Player.STATE_IDLE) return
        Log.d(TAG, "paused for $pausedMs ms, jump to live edge")
        intentionalSeekAt = SystemClock.uptimeMillis()
        player.seekToDefaultPosition()
    }

    private fun scheduleStallHintIfNeeded() {
        if (!generation.renderedSinceApply || stallReported) return
        mainHandler.removeCallbacks(stallHintRunnable)
        val justSought = SystemClock.uptimeMillis() - intentionalSeekAt < BUFFERING_AFTER_SEEK_MS
        val delayMs = if (justSought) STALL_HINT_AFTER_SEEK_MS else STALL_HINT_DELAY_MS
        mainHandler.postDelayed(stallHintRunnable, delayMs)
    }

    private fun scheduleStallCheck() {
        mainHandler.removeCallbacks(stallCheckRunnable)
        mainHandler.postDelayed(stallCheckRunnable, WATCHDOG_TIMEOUT_MS)
    }

    private fun clearStallState() {
        mainHandler.removeCallbacks(stallHintRunnable)
        mainHandler.removeCallbacks(stallCheckRunnable)
        if (stallReported) {
            stallReported = false
            listener.onBufferingRecovered()
        }
    }

    private fun cancelWatchdogs() {
        firstFrameTimer.disarm()
        mainHandler.removeCallbacks(stallHintRunnable)
        mainHandler.removeCallbacks(stallCheckRunnable)
        mainHandler.removeCallbacks(firstFrameRunnable)
    }

    companion object {
        private const val TAG = "YspNative"

        /** 默认画质，取值由服务端的画质清单决定 */
        const val DEFAULT_DEFN = YspClient.DEFAULT_DEFN

        private const val WATCHDOG_TIMEOUT_MS = 15_000L
        /** 连续缓冲超过 2.5 秒才弹出慢网提示，过滤正常分片衔接和瞬时网络抖动 */
        private const val STALL_HINT_DELAY_MS = 2_500L
        /** 主动跳转（回看 seekTo / 暂停恢复跳直播头）后的常规拉片宽限期，超过 3.5 秒未恢复再提示 */
        private const val STALL_HINT_AFTER_SEEK_MS = 3_500L
        private const val LIVE_EDGE_SEEK_AFTER_MS = 5_000L
        private const val BUFFERING_AFTER_SEEK_MS = 2_000L

        /** 预取是尽力而为：liveinfo 超时就放弃，不拖正常换台；直播 m3u8 32 KB 封顶、起播首片 3 MB 封顶 */
        private const val PREFETCH_TIMEOUT_MS = 4_000
        private const val PREFETCH_WARM_MAX_BYTES = 32 * 1024
        private const val PREFETCH_PLAYLIST_INIT_BYTES = 2 * 1024
        private const val PREFETCH_SEGMENT_MAX_BYTES = 3 * 1024 * 1024
        private const val PREFETCH_SEGMENT_INIT_BYTES = 256 * 1024

        /** 滚动停下多久后开始预取：换台去抖 140 ms，留 80 ms 给它先跑 */
        private const val PREFETCH_DEBOUNCE_MS = 60L

        // 直播缓冲参数：收紧首帧起播阈值到 350ms 加快换台出画，保留 2s 重缓冲与 15~30s 稳态窗口及 16 MB 堆上限
        private const val LIVE_MIN_BUFFER_MS = 15_000
        private const val LIVE_MAX_BUFFER_MS = 30_000
        private const val LIVE_PLAYBACK_BUFFER_MS = 350
        private const val LIVE_REBUFFER_MS = 2_000
        private const val LIVE_TARGET_BUFFER_BYTES = 16 * 1024 * 1024
    }
}
