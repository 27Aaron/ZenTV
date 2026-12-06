package com.yangshipin.player.player

import android.content.Context
import android.graphics.SurfaceTexture
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Surface
import android.view.TextureView
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import com.yangshipin.player.data.Channel
import com.yangshipin.player.data.YspClient

/**
 * 播放器：ExoPlayer 直接拉 DLNA 通道的 m3u8（普通 TS，直接解）。
 *
 * 换台 = 一次 liveinfo HTTP + 一次 m3u8 拉取，实测 0.4 ~ 0.6 秒。
 */
class NativePlayer(
    context: Context,
    private val listener: Listener,
) {

    interface Listener {
        /** 首帧出来了 */
        fun onPlaying()

        /** 缓冲中／起播慢 */
        fun onStalled(reason: String)

        /** 播放出错 */
        fun onError(reason: String)

        /** 播放中途断流 */
        fun onStreamLost()

        /** 服务端下发了该频道的画质清单 */
        fun onDefinitions(definitions: List<YspClient.Definition>, currentFn: String)
    }

    /** 当前画质档位，取流参数 defn 的取值 */
    @Volatile
    var defn: String = DEFAULT_DEFN
        private set

    private val client = YspClient()

    private val textureView = TextureView(context).apply {
        surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(s: SurfaceTexture, w: Int, h: Int) {
                player?.setVideoSurface(Surface(s))
            }

            override fun onSurfaceTextureSizeChanged(s: SurfaceTexture, w: Int, h: Int) = Unit

            override fun onSurfaceTextureDestroyed(s: SurfaceTexture): Boolean {
                player?.clearVideoSurface()
                return true
            }

            override fun onSurfaceTextureUpdated(s: SurfaceTexture) = Unit
        }
    }

    val view: TextureView get() = textureView

    private val player: ExoPlayer

    /**
     * 换台代数：每次换台自增，回调里比对，防止上一路的迟到回调覆盖新频道。
     */
    @Volatile
    private var playbackGeneration = 0

    @Volatile
    private var lastUrl: String? = null

    @Volatile
    private var currentChannel: Channel? = null

    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    private var released = false

    private val playerListener = object : Player.Listener {
        override fun onRenderedFirstFrame() {
            Log.d(TAG, "first frame rendered (gen=$playbackGeneration)")
            listener.onPlaying()
        }

        override fun onPlaybackStateChanged(state: Int) {
            when (state) {
                Player.STATE_BUFFERING -> Log.d(TAG, "buffering")
                Player.STATE_READY -> Log.d(TAG, "ready")
                Player.STATE_ENDED -> {
                    Log.d(TAG, "ended, treat as stream lost")
                    listener.onStreamLost()
                }
            }
        }

        override fun onPlayerError(error: PlaybackException) {
            Log.e(TAG, "player error", error)
            listener.onError(error.errorCodeName)
        }
    }

    init {
        val renderersFactory = DefaultRenderersFactory(context)
            .setEnableDecoderFallback(true)
            .setMediaCodecSelector(VendorCodecSelector())
        val httpFactory = DefaultHttpDataSource.Factory()
            .setUserAgent("qqlive")
            .setAllowCrossProtocolRedirects(true)
        player = ExoPlayer.Builder(context, renderersFactory)
            .setMediaSourceFactory(DefaultMediaSourceFactory(context).setDataSourceFactory(httpFactory))
            .build()
            .also {
                it.setPlayWhenReady(true)
                it.repeatMode = Player.REPEAT_MODE_OFF
                it.addListener(playerListener)
            }
    }

    /** 起播：解析取流地址后交给 ExoPlayer */
    fun load(channel: Channel) {
        currentChannel = channel
        val generation = ++playbackGeneration
        lastUrl = null
        resolveAsync(channel, generation)
    }

    /** 换台：复用同一个播放器实例，只换流 */
    fun switch(channel: Channel) {
        currentChannel = channel
        val generation = ++playbackGeneration
        resolveAsync(channel, generation)
    }

    private fun resolveAsync(channel: Channel, generation: Int) {
        Thread({
            try {
                val info = client.resolve(channel, defn)
                if (generation != playbackGeneration) {
                    Log.d(TAG, "resolve for ${channel.name} discarded (stale)")
                    return@Thread
                }
                lastUrl = info.url
                mainHandler.post { listener.onDefinitions(info.definitions, info.defn) }
                applyUrl(info.url)
            } catch (t: Throwable) {
                Log.e(TAG, "resolve failed for ${channel.name}", t)
                if (generation == playbackGeneration) {
                    listener.onError(t.message ?: "取流失败")
                }
            }
        }, "ysp-resolve").start()
    }

    private fun applyUrl(url: String) {
        // ExoPlayer 只能在创建它的线程（主线程）上访问
        mainHandler.post {
            if (released) return@post
            player.setMediaItem(
                MediaItem.Builder()
                    .setUri(url)
                    .setMimeType(MimeTypes.APPLICATION_M3U8)
                    .build(),
            )
            player.prepare()
            player.setPlayWhenReady(true)
        }
    }

    fun pause() {
        mainHandler.post { if (!released) player.playWhenReady = false }
    }

    fun resume() {
        mainHandler.post { if (!released) player.playWhenReady = true }
    }

    fun release() {
        released = true
        mainHandler.removeCallbacksAndMessages(null)
        // onDestroy 在主线程，直接释放；不在主线程就 post 过去
        if (Looper.myLooper() == Looper.getMainLooper()) {
            player.removeListener(playerListener)
            player.release()
        } else {
            mainHandler.post {
                player.removeListener(playerListener)
                player.release()
            }
        }
    }

    /** 当前实际播放的地址，排障用 */
    fun currentUrl(): String? = lastUrl

    /** 起始画质，取流前设置 */
    fun setDefn(fn: String) {
        defn = fn
    }

    /** 换画质：重新取流，复用同一个播放器实例 */
    fun switchQuality(fn: String) {
        if (fn == defn) return
        defn = fn
        val channel = currentChannel ?: return
        val generation = ++playbackGeneration
        lastUrl = null
        resolveAsync(channel, generation)
    }

    companion object {
        private const val TAG = "YspNative"

        /** 默认画质：1080P（蓝光），画质清单里最好的一档 */
        const val DEFAULT_DEFN = "fhd"
    }
}
