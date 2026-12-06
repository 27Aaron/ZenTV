package com.yangshipin.player.player

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.TextureView
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.mediacodec.MediaCodecDecoderException
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import com.yangshipin.player.data.Channel
import com.yangshipin.player.data.Http
import com.yangshipin.player.data.YspClient
import java.util.concurrent.CancellationException

/**
 * 播放器：ExoPlayer 直接拉 DLNA 通道的 m3u8（普通 TS，直接解）。
 *
 * 换台 = 一次 liveinfo + 一次 m3u8；模拟器上按键到出画面 0.2 ~ 1.0 秒，大头在等 CDN 的第一个分片。
 *
 * [Listener] 的回调都在主线程，而且只会上报「当前这一路」的事件：
 * 取流结果和播放器事件都按换台代数比对，被顶掉的那一路迟到的回调一律丢掉。
 *
 * 解码器出了小问题不上报给页面，自己换一个解码器用同一个地址重来，见 [retryWithAnotherDecoder]。
 *
 * 公开方法只能在主线程调，ExoPlayer 只能在创建它的线程上访问。
 */
// 用到的 ExoPlayer 接口（解码器选择、跨协议跳转、音频焦点接管）都还挂着「可能变」的标记，升级 media3 之后看一眼这几处还认不认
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

        /** 服务端下发了该频道的画质清单 */
        fun onDefinitions(definitions: List<YspClient.Definition>, currentFn: String)
    }

    /** 当前请求的画质档位，取流参数 defn 的取值 */
    @Volatile
    var defn: String = DEFAULT_DEFN
        private set

    private val client = YspClient()

    private val codecSelector = VendorCodecSelector()

    private val textureView = TextureView(context)

    val view: TextureView get() = textureView

    private val player: ExoPlayer

    private val mainHandler = Handler(Looper.getMainLooper())

    /**
     * 换台代数：每次换台、起播、停播都自增。
     * 取流结果和播放器事件都拿它比对，上一路的迟到回调覆盖不了新频道。
     */
    @Volatile
    private var playbackGeneration = 0

    /** 播放器上现在挂着的是第几代流（主线程读写） */
    private var appliedGeneration = 0

    /** 播放器上现在有没有挂着流。没有的话，它发来的事件跟哪一路都对不上，一律丢 */
    private var itemApplied = false

    /** 挂着的这路流的地址。解码器出错、换一个重来的时候还用它 */
    private var appliedUrl: String? = null

    /** 这一路用的视频解码器，还不知道的时候是空 */
    private var videoDecoder: String? = null

    /** 挂着的这路流出过画面没有；用来区分「起播时的缓冲」和「看着看着卡住」 */
    private var renderedSinceApply = false

    /** 这一路上报过「卡住了」，还没等到画面恢复 */
    private var stallReported = false

    /** 首帧看门狗开着：这路流的地址交给播放器之后还没出画面，也没报错 */
    private var firstFrameWatchArmed = false

    /** 首帧看门狗到点的时刻。[android.os.SystemClock] 的 uptimeMillis，暂停的时候不往下走 */
    private var firstFrameDeadline = 0L

    /** 上次从「放」变成「不放」的时刻 */
    private var pausedAt = SystemClock.uptimeMillis()

    /** 上一次接着放的时候跳到直播最新位置的时刻，uptimeMillis */
    private var liveEdgeJumpAt = Long.MIN_VALUE / 4

    @Volatile
    private var currentChannel: Channel? = null

    @Volatile
    private var released = false

    /**
     * 缓冲看门狗：进了缓冲就排一个检查，到点还在缓冲就当断流。
     * 分片一直不回来这种卡法，ExoPlayer 自己是不报错的，只会一直等。
     */
    private val stallCheckRunnable = Runnable {
        if (!isAppliedCurrent()) return@Runnable
        if (player.playbackState != Player.STATE_BUFFERING || !player.playWhenReady) return@Runnable
        Log.w(TAG, "still buffering after ${WATCHDOG_TIMEOUT_MS} ms, treat as stream lost")
        cancelWatchdogs()
        listener.onStreamLost()
    }

    /**
     * 首帧看门狗：地址交给播放器之后这么久还没出画面，就当这路流有问题。
     * 解码器初始化成功却不出帧、或者流的视频格式设备不认，ExoPlayer 会报「就绪」（只有声音），
     * 不报错，界面就会一直停在「正在打开…」。
     */
    private val firstFrameRunnable = Runnable {
        if (!firstFrameWatchArmed || !isAppliedCurrent()) return@Runnable
        // 报了就绪、视频解码器也建好了，却一帧都不出：流是通的，是解码器的问题，换一个再来
        if (player.playbackState == Player.STATE_READY && retryWithAnotherDecoder(videoDecoder)) return@Runnable
        Log.w(TAG, "no first frame within ${WATCHDOG_TIMEOUT_MS} ms, treat as stream failure")
        cancelWatchdogs()
        listener.onError("没有画面")
    }

    /**
     * 记下这一路用的视频解码器。[playerListener] 里拿不到用的是哪个解码器，只有分析监听里有。
     * 换台时挑了谁、初始化花了多久也顺手记进日志，真机上排查解码问题用得上。
     */
    private val decoderListener = object : AnalyticsListener {
        override fun onVideoDecoderInitialized(
            eventTime: AnalyticsListener.EventTime,
            decoderName: String,
            initializedTimestampMs: Long,
            initializationDurationMs: Long,
        ) {
            videoDecoder = decoderName
            Log.i(TAG, "video decoder $decoderName initialised in $initializationDurationMs ms")
        }
    }

    private val playerListener = object : Player.Listener {
        override fun onRenderedFirstFrame() {
            if (!isAppliedCurrent()) return
            renderedSinceApply = true
            mainHandler.removeCallbacks(firstFrameRunnable)
            firstFrameWatchArmed = false
            Log.d(TAG, "first frame rendered (gen=$appliedGeneration)")
            listener.onPlaying()
        }

        override fun onPlaybackStateChanged(state: Int) {
            if (!isAppliedCurrent()) return
            when (state) {
                // 停播之后的状态，没什么要处理的
                Player.STATE_IDLE -> Unit

                Player.STATE_BUFFERING -> {
                    Log.d(TAG, "buffering (gen=$appliedGeneration)")
                    // 刚跳到直播最新位置时的那一下缓冲是自己跳出来的，不是网络卡，不用报
                    val justJumped = SystemClock.uptimeMillis() - liveEdgeJumpAt < BUFFERING_AFTER_JUMP_MS
                    if (renderedSinceApply && player.playWhenReady && !justJumped) {
                        stallReported = true
                        listener.onStalled()
                    }
                    scheduleStallCheck()
                }

                Player.STATE_READY -> {
                    Log.d(TAG, "ready (gen=$appliedGeneration)")
                    mainHandler.removeCallbacks(stallCheckRunnable)
                    if (stallReported) {
                        stallReported = false
                        listener.onBufferingRecovered()
                    }
                }

                Player.STATE_ENDED -> {
                    // 直播流不会正常播完，播到头就是断了
                    Log.d(TAG, "ended (gen=$appliedGeneration), treat as stream lost")
                    cancelWatchdogs()
                    listener.onStreamLost()
                }
            }
        }

        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            val now = SystemClock.uptimeMillis()
            if (!playWhenReady) {
                pausedAt = now
                // 不放的时候卡在缓冲里、不出画面都是正常的（退到了后台、别的应用在出声），两个看门狗先停
                mainHandler.removeCallbacks(stallCheckRunnable)
                mainHandler.removeCallbacks(firstFrameRunnable)
                if (reason == Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_FOCUS_LOSS &&
                    isAppliedCurrent() && renderedSinceApply
                ) {
                    Log.w(TAG, "audio focus taken by another app, playback paused")
                    listener.onPausedByOtherApp()
                }
                return
            }
            if (firstFrameWatchArmed) {
                // 接着算：还剩多少时间就是多少，暂停期间不计时
                scheduleFirstFrameWatch((firstFrameDeadline - now).coerceAtLeast(1L))
            }
            if (player.playbackState == Player.STATE_BUFFERING) scheduleStallCheck()
            jumpToLiveEdgeIfNeeded(now - pausedAt)
        }

        override fun onPlayerError(error: PlaybackException) {
            if (!isAppliedCurrent()) return
            cancelWatchdogs()
            if (retryWithAnotherDecoder(failedDecoder(error))) return
            Log.e(TAG, "player error (gen=$appliedGeneration)", error)
            listener.onError(error.errorCodeName)
        }
    }

    init {
        // 播放器活得跟页面一样久，但非界面的部件只拿 Application，不攥着 Activity
        val appContext = context.applicationContext
        val renderersFactory = DefaultRenderersFactory(appContext)
            .setEnableDecoderFallback(true)
            .setMediaCodecSelector(codecSelector)
        val httpFactory = DefaultHttpDataSource.Factory()
            .setUserAgent(Http.UA)
            .setAllowCrossProtocolRedirects(true)
        player = ExoPlayer.Builder(appContext, renderersFactory)
            .setLooper(Looper.getMainLooper())
            .setMediaSourceFactory(DefaultMediaSourceFactory(appContext).setDataSourceFactory(httpFactory))
            // 声音按「媒体」类型走，并且接管音频焦点：别的应用在放声音时自动让路，不叠在一起响
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(C.USAGE_MEDIA)
                    .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
                    .build(),
                /* handleAudioFocus= */ true,
            )
            .build()
            .also {
                // 画面输出交给 ExoPlayer 自己管 Surface 的生命周期
                it.setVideoTextureView(textureView)
                it.setPlayWhenReady(true)
                it.addListener(playerListener)
                it.addAnalyticsListener(decoderListener)
            }
    }

    /**
     * 起播。调用方此时已经用遮罩盖住了画面，
     * 所以先把当前这路停掉：不能让上一路的声音在黑屏底下继续响。
     */
    fun load(channel: Channel) {
        currentChannel = channel
        val generation = ++playbackGeneration
        cancelWatchdogs()
        itemApplied = false
        player.stop()
        resolveAsync(channel, generation)
    }

    /**
     * 停播，把流从播放器上摘下来：解码器和缓冲都放掉，也不再刷新 m3u8。
     * 页面退到后台时用。回到前台要重新 [load]。
     */
    fun stop() {
        // 还在路上的取流结果一并作废
        ++playbackGeneration
        cancelWatchdogs()
        itemApplied = false
        player.stop()
    }

    /** 换台：复用同一个播放器实例，当前这路一直放到新流出画面为止 */
    fun switch(channel: Channel) {
        currentChannel = channel
        resolveAsync(channel, ++playbackGeneration)
    }

    private fun resolveAsync(channel: Channel, generation: Int) {
        Thread({
            if (released || generation != playbackGeneration) return@Thread
            try {
                val info = client.resolve(channel, defn) { released || generation != playbackGeneration }
                // 界面和播放器都只能在主线程碰
                mainHandler.post {
                    if (released || generation != playbackGeneration) return@post
                    listener.onDefinitions(info.definitions, info.defn)
                    // 页面可能在 onDefinitions 里当场又起了一路（这一档放不出来，退回默认档），这一路就作废了
                    if (released || generation != playbackGeneration) return@post
                    applyUrl(info.url, generation)
                }
            } catch (t: Throwable) {
                if (released || generation != playbackGeneration) {
                    // 已经被更新的换台顶掉，这次失败不算数
                    if (t !is CancellationException) {
                        Log.d(TAG, "resolve for ${channel.name} discarded (stale): $t")
                    }
                    return@Thread
                }
                Log.e(TAG, "resolve failed for ${channel.name}", t)
                mainHandler.post {
                    if (released || generation != playbackGeneration) return@post
                    cancelWatchdogs()
                    // 换台、换画质取流失败时，上一路还挂在播放器上放着：停掉还是继续放，由页面定
                    listener.onError(t.message ?: "取流失败")
                }
            }
        }, "ysp-resolve").start()
    }

    private fun applyUrl(url: String, generation: Int) {
        appliedGeneration = generation
        itemApplied = true
        appliedUrl = url
        renderedSinceApply = false
        stallReported = false
        videoDecoder = null
        cancelWatchdogs()
        player.setMediaItem(
            MediaItem.Builder()
                .setUri(url)
                .setMimeType(MimeTypes.APPLICATION_M3U8)
                .build(),
        )
        player.prepare()
        // 暂停着的话（退到了后台之后才取到地址）等页面让放了再计时：计时暂停，不是取消
        firstFrameWatchArmed = true
        scheduleFirstFrameWatch(WATCHDOG_TIMEOUT_MS)
        if (!player.playWhenReady) mainHandler.removeCallbacks(firstFrameRunnable)
        // 不在这里设 playWhenReady：页面退到后台后取流才完成的话，
        // 设成 true 就会在后台出声。沿用播放器现在的状态就对了。
    }

    /** 现在是不是「要放」的状态（不一定是真在放，可能还在缓冲） */
    val playWhenReady: Boolean
        get() = player.playWhenReady

    fun pause() {
        player.playWhenReady = false
    }

    fun resume() {
        player.playWhenReady = true
    }

    fun release() {
        if (released) return
        released = true
        mainHandler.removeCallbacksAndMessages(null)
        val releasePlayer = {
            // 先摘掉挂在 TextureView 上的监听，窗口销毁时就不会再来碰已经释放的播放器
            player.clearVideoTextureView(textureView)
            player.release()
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            releasePlayer()
        } else {
            mainHandler.post { releasePlayer() }
        }
    }

    /** 起始画质，取流前设置 */
    fun setDefn(fn: String) {
        defn = fn
    }

    /** 换画质：重新取流，复用同一个播放器实例 */
    fun switchQuality(fn: String) {
        defn = fn
        val channel = currentChannel ?: return
        resolveAsync(channel, ++playbackGeneration)
    }

    /** 播放器上挂着的那一路，是不是最新要播的 */
    private fun isAppliedCurrent(): Boolean =
        !released && itemApplied && appliedGeneration == playbackGeneration

    /** 解码器跑起来之后才出的错：返回出错的那个解码器的名字。别的错、不知道是谁的错，都返回空 */
    private fun failedDecoder(error: PlaybackException): String? =
        generateSequence(error as Throwable) { it.cause }
            .filterIsInstance<MediaCodecDecoderException>()
            .firstOrNull()
            ?.codecInfo
            ?.name

    /**
     * 解码器不行就换一个，同一个地址重来一遍。
     *
     * ExoPlayer 自带的解码器回退只管初始化失败；初始化成功、喂进去才报错，或者干脆不出帧，
     * 它要么报错要么一直等，以前交给页面就是「出错 → 重连 → 还是这个解码器 → 再出错」。
     * 这里不上报页面，用户也只会觉得这次起播慢了一点。
     *
     * @return 已经重试了。[decoderName] 为空、没有地址可重来、或者能换的都换过了，返回 false，调用方按一般的出错处理
     */
    private fun retryWithAnotherDecoder(decoderName: String?): Boolean {
        val url = appliedUrl
        if (decoderName == null || url == null || !codecSelector.demote(decoderName)) return false
        Log.w(TAG, "decoder $decoderName did not work out, restart this stream with another one")
        // 先把旧流停掉再挂新的。直接换节目的话，ExoPlayer 会把原来的解码器留着接着用，重新排的顺序轮不到下一个
        player.stop()
        applyUrl(url, appliedGeneration)
        return true
    }

    /**
     * 直播流停了一会儿再接着放：手头的缓存已经是十几秒前的画面了，
     * 放完缓存还会掉到直播窗口外面，再断一次。停得久的话直接跳到最新的位置。
     */
    private fun jumpToLiveEdgeIfNeeded(pausedMs: Long) {
        if (pausedMs <= LIVE_EDGE_SEEK_AFTER_MS || !isAppliedCurrent()) return
        if (player.playbackState == Player.STATE_IDLE) return
        Log.d(TAG, "paused for ${pausedMs} ms, jump to live edge")
        liveEdgeJumpAt = SystemClock.uptimeMillis()
        player.seekToDefaultPosition()
    }

    private fun scheduleFirstFrameWatch(delayMs: Long) {
        firstFrameDeadline = SystemClock.uptimeMillis() + delayMs
        mainHandler.removeCallbacks(firstFrameRunnable)
        mainHandler.postDelayed(firstFrameRunnable, delayMs)
    }

    private fun scheduleStallCheck() {
        mainHandler.removeCallbacks(stallCheckRunnable)
        mainHandler.postDelayed(stallCheckRunnable, WATCHDOG_TIMEOUT_MS)
    }

    private fun cancelWatchdogs() {
        firstFrameWatchArmed = false
        mainHandler.removeCallbacks(stallCheckRunnable)
        mainHandler.removeCallbacks(firstFrameRunnable)
    }

    companion object {
        private const val TAG = "YspNative"

        /** 默认画质，取值由服务端的画质清单决定 */
        const val DEFAULT_DEFN = YspClient.DEFAULT_DEFN

        /**
         * 看门狗的超时：进了缓冲、或者交出了地址，这么久还没有画面就当这路流断了。
         * 正常起播是 0.2 ~ 1.0 秒，留这么宽是为了不把慢网络上的正常起播误判成断流。
         */
        private const val WATCHDOG_TIMEOUT_MS = 15_000L

        /** 不放超过这么久，再放的时候直接跳到直播的最新位置 */
        private const val LIVE_EDGE_SEEK_AFTER_MS = 5_000L

        /** 跳到最新位置之后这么久之内进缓冲，算跳转本身带来的 */
        private const val BUFFERING_AFTER_JUMP_MS = 2_000L
    }
}
