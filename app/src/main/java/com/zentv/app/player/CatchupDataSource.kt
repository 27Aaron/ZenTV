package com.zentv.app.player

import android.net.Uri
import android.util.Log
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultHttpDataSource
import java.io.ByteArrayOutputStream
import java.io.IOException

/**
 * 回看数据源：包一层 HTTP，拦下当前回看会话的 m3u8 请求，把「直播形态」的播放列表
 * 经 [CatchupPlaylistRewriter] 改写成从回看点开始的 VOD 列表再交给 ExoPlayer；
 * 分片请求原样透传。没有回看会话时（普通直播）整个数据源就是纯透传，零开销。
 */
@UnstableApi
class CatchupDataSource(
    httpFactory: DefaultHttpDataSource.Factory,
    private val sessionForUri: (String) -> CatchupDataSourceFactory.Session?,
) : BaseDataSource(/* isNetwork= */ true) {

    private val http = httpFactory.createDataSource()

    private var openedUri: Uri? = null
    private var servingRewritten = false
    private var rewritten: ByteArray = EMPTY
    private var readPos = 0
    private var upstreamOpen = false
    private var transferActive = false

    override fun open(dataSpec: DataSpec): Long {
        transferInitializing(dataSpec)
        openedUri = dataSpec.uri
        val session = sessionForUri(dataSpec.uri.toString())
        val isPlaylist = dataSpec.uri.path?.endsWith(".m3u8") == true
        if (session == null || !isPlaylist) {
            servingRewritten = false
            val length = http.open(dataSpec)
            upstreamOpen = true
            transferStarted(dataSpec)
            transferActive = true
            return length
        }
        servingRewritten = true
        rewritten = EMPTY
        readPos = 0
        http.open(dataSpec)
        // CDN 可能 302 跳转到边缘节点：关闭前取重定向后的最终地址，避免相对分片路径拼错域名
        val effectiveUri = http.uri ?: dataSpec.uri
        val upstream = try {
            readAllUpstream()
        } finally {
            http.close()
        }
        openedUri = effectiveUri
        val result = session.rewriter.rewrite(upstream, effectiveUri.toString())
        Log.d(
            TAG,
            "catchup playlist rewritten: firstSeq=${result.firstSequence} " +
                "segs=${result.segmentCount} atLiveEdge=${result.atLiveEdge}",
        )
        rewritten = result.bytes
        transferStarted(dataSpec)
        transferActive = true
        return rewritten.size.toLong()
    }

    private fun readAllUpstream(): ByteArray {
        val out = ByteArrayOutputStream(16 * 1024)
        val buf = ByteArray(16 * 1024)
        var total = 0
        while (true) {
            val n = http.read(buf, 0, buf.size)
            if (n == C.RESULT_END_OF_INPUT) break
            total += n
            if (total > MAX_PLAYLIST_BYTES) {
                throw IOException("catchup playlist exceeds $MAX_PLAYLIST_BYTES bytes")
            }
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    override fun read(target: ByteArray, offset: Int, length: Int): Int {
        if (!servingRewritten) {
            val n = http.read(target, offset, length)
            if (n > 0) bytesTransferred(n)
            return n
        }
        if (readPos >= rewritten.size) return C.RESULT_END_OF_INPUT
        val n = minOf(length, rewritten.size - readPos)
        System.arraycopy(rewritten, readPos, target, offset, n)
        readPos += n
        bytesTransferred(n)
        return n
    }

    override fun close() {
        openedUri = null
        rewritten = EMPTY
        readPos = 0
        servingRewritten = false
        try {
            if (upstreamOpen) {
                upstreamOpen = false
                http.close()
            }
        } finally {
            if (transferActive) {
                transferActive = false
                transferEnded()
            }
        }
    }

    override fun getUri(): Uri? = if (servingRewritten) openedUri else http.uri

    /** 关闭时 http 还没开过（改写路径）不能去 close 它，会抛状态错 */
    private companion object {
        const val TAG = "YspCatchup"
        const val MAX_PLAYLIST_BYTES = 1024 * 1024
        val EMPTY = ByteArray(0)
    }
}

/**
 * 给 [HlsMediaSource] 用的工厂：每个 [NativePlayer] 独占一份实例，
 * 回看会话挂在工厂自身而非全局单例，避免页面重建重叠期互相清掉会话。
 */
@UnstableApi
class CatchupDataSourceFactory(
    private val httpFactory: DefaultHttpDataSource.Factory,
) : DataSource.Factory {

    class Session(
        /** 这次回看铸出来的播放列表地址（精确匹配播放器的取列表请求） */
        val playlistUrl: String,
        /** 回看起点，服务器时间（秒） */
        val startAtSec: Long,
        /** 列表改写器，时钟走服务器时间 */
        val rewriter: CatchupPlaylistRewriter,
    )

    @Volatile
    private var activeSession: Session? = null

    fun activateSession(session: Session) {
        activeSession = session
    }

    fun clearSession() {
        activeSession = null
    }

    internal fun sessionForUri(uri: String): Session? =
        activeSession?.takeIf { it.playlistUrl == uri }

    override fun createDataSource(): DataSource =
        CatchupDataSource(httpFactory, ::sessionForUri)
}
