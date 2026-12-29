package com.zentv.app.player

import android.net.Uri
import android.util.Log
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.TransferListener
import java.io.ByteArrayOutputStream
import java.io.IOException

/**
 * 回看数据源：包一层 HTTP，拦下当前回看会话的 m3u8 请求，把「直播形态」的播放列表
 * 经 [CatchupPlaylistRewriter] 改写成从回看点开始的 VOD 列表再交给 ExoPlayer；
 * 分片请求原样透传。没有回看会话时（普通直播）整个数据源就是纯透传，零开销。
 *
 * 直接实现 [DataSource] 并把 [TransferListener] 与响应头透传给真实 [http]：
 * - 普通分片与上游 m3u8 的真实网络字节如实上报给带宽计，不经过二次转发；
 * - 改写后内存中合成的 VOD 列表不再虚报给带宽计，避免把带宽估计污染成数 Gbps。
 */
@UnstableApi
class CatchupDataSource(
    httpFactory: DefaultHttpDataSource.Factory,
    private val sessionForUri: (String) -> CatchupDataSourceFactory.Session?,
) : DataSource {

    private val http = httpFactory.createDataSource()

    private var openedUri: Uri? = null
    private var servingRewritten = false
    private var rewritten: ByteArray = EMPTY
    private var rewrittenHeaders: Map<String, List<String>> = emptyMap()
    private var readPos = 0
    private var upstreamOpen = false

    override fun addTransferListener(transferListener: TransferListener) {
        http.addTransferListener(transferListener)
    }

    override fun open(dataSpec: DataSpec): Long {
        openedUri = dataSpec.uri
        val session = sessionForUri(dataSpec.uri.toString())
        val isPlaylist = dataSpec.uri.path?.endsWith(".m3u8") == true
        if (session == null || !isPlaylist) {
            servingRewritten = false
            rewritten = EMPTY
            rewrittenHeaders = emptyMap()
            readPos = 0
            val length = http.open(dataSpec)
            upstreamOpen = true
            return length
        }
        servingRewritten = true
        rewritten = EMPTY
        rewrittenHeaders = emptyMap()
        readPos = 0
        val contentLength = http.open(dataSpec)
        // CDN 可能 302 跳转到边缘节点：关闭前取重定向后的最终地址与响应头，避免相对分片路径拼错域名
        val effectiveUri = http.uri ?: dataSpec.uri
        val headers = http.responseHeaders
        val upstream = try {
            readAllUpstream(contentLength)
        } finally {
            http.close()
        }
        openedUri = effectiveUri
        rewrittenHeaders = headers
        val result = session.rewriter.rewrite(upstream, effectiveUri.toString())
        Log.d(
            TAG,
            "catchup playlist rewritten: firstSeq=${result.firstSequence} " +
                "segs=${result.segmentCount} atLiveEdge=${result.atLiveEdge}",
        )
        rewritten = result.bytes
        return rewritten.size.toLong()
    }

    private fun readAllUpstream(contentLength: Long): ByteArray {
        val initialCapacity = if (contentLength in 1L..MAX_PLAYLIST_BYTES) {
            contentLength.toInt()
        } else {
            DEFAULT_PLAYLIST_CAPACITY
        }
        val out = ByteArrayOutputStream(initialCapacity)
        val buf = ByteArray(READ_BUFFER_BYTES)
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
            return http.read(target, offset, length)
        }
        if (length == 0) return 0
        if (readPos >= rewritten.size) return C.RESULT_END_OF_INPUT
        val n = minOf(length, rewritten.size - readPos)
        System.arraycopy(rewritten, readPos, target, offset, n)
        readPos += n
        return n
    }

    override fun getUri(): Uri? = if (servingRewritten) openedUri else http.uri

    override fun getResponseHeaders(): Map<String, List<String>> =
        if (servingRewritten) rewrittenHeaders else http.responseHeaders

    override fun close() {
        openedUri = null
        rewritten = EMPTY
        rewrittenHeaders = emptyMap()
        readPos = 0
        servingRewritten = false
        if (upstreamOpen) {
            upstreamOpen = false
            http.close()
        }
    }

    private companion object {
        const val TAG = "YspCatchup"
        const val MAX_PLAYLIST_BYTES = 1024 * 1024
        const val DEFAULT_PLAYLIST_CAPACITY = 2048
        const val READ_BUFFER_BYTES = 4096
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
