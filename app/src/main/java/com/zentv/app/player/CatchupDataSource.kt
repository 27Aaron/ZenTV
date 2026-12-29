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
 * 播放器数据源：包一层 HTTP，承担两类内存直供：
 * - 回看会话：拦下当前回看 m3u8 请求，经 [CatchupPlaylistRewriter] 改写成 VOD 列表再交给 ExoPlayer；
 * - 直播预取：完整 GET 命中 [PrefetchMediaCache] 时（预拉好的 m3u8 或起播首片 TS），0 ms 内存直供；
 * - 其余请求纯透传给 [http]，零额外拷贝。
 *
 * 直接实现 [DataSource] 并把 [TransferListener] 挂在真实 [http] 上：
 * - 普通分片与上游 m3u8 的真实网络字节如实上报给带宽计，不经过二次转发；
 * - 内存直供（改写后的 VOD 列表与预取缓存）不向带宽计虚报字节，避免把带宽估计污染成数 Gbps。
 */
@UnstableApi
class CatchupDataSource(
    httpFactory: DefaultHttpDataSource.Factory,
    private val sessionForUri: (String) -> CatchupDataSourceFactory.Session?,
    private val prefetchCache: PrefetchMediaCache? = null,
) : DataSource {

    private val http = httpFactory.createDataSource()

    private var openedUri: Uri? = null
    private var servingMemory = false
    private var memoryBytes: ByteArray = EMPTY
    private var memoryHeaders: Map<String, List<String>> = emptyMap()
    private var readPos = 0
    private var upstreamOpen = false

    override fun addTransferListener(transferListener: TransferListener) {
        http.addTransferListener(transferListener)
    }

    override fun open(dataSpec: DataSpec): Long {
        openedUri = dataSpec.uri
        val uriStr = dataSpec.uri.toString()
        val session = sessionForUri(uriStr)
        val isPlaylist = dataSpec.uri.path?.endsWith(".m3u8") == true
        if (session == null) {
            if (dataSpec.position == 0L && dataSpec.length == C.LENGTH_UNSET.toLong()) {
                val cached = prefetchCache?.take(uriStr)
                if (cached != null) {
                    servingMemory = true
                    memoryBytes = cached.bytes
                    memoryHeaders = cached.responseHeaders
                    openedUri = if (cached.effectiveUri == uriStr) dataSpec.uri else Uri.parse(cached.effectiveUri)
                    readPos = 0
                    Log.d(
                        TAG,
                        "prefetch media hit (${cached.bytes.size} B): ${dataSpec.uri.lastPathSegment}",
                    )
                    return memoryBytes.size.toLong()
                }
            }
            return openPassthrough(dataSpec)
        }
        if (!isPlaylist) {
            return openPassthrough(dataSpec)
        }
        servingMemory = true
        memoryBytes = EMPTY
        memoryHeaders = emptyMap()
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
        memoryHeaders = headers
        val result = session.rewriter.rewrite(upstream, effectiveUri.toString())
        Log.d(
            TAG,
            "catchup playlist rewritten: firstSeq=${result.firstSequence} " +
                "segs=${result.segmentCount} atLiveEdge=${result.atLiveEdge}",
        )
        memoryBytes = result.bytes
        return memoryBytes.size.toLong()
    }

    private fun openPassthrough(dataSpec: DataSpec): Long {
        servingMemory = false
        memoryBytes = EMPTY
        memoryHeaders = emptyMap()
        readPos = 0
        val length = http.open(dataSpec)
        upstreamOpen = true
        return length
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
        if (!servingMemory) {
            return http.read(target, offset, length)
        }
        if (length == 0) return 0
        if (readPos >= memoryBytes.size) return C.RESULT_END_OF_INPUT
        val n = minOf(length, memoryBytes.size - readPos)
        System.arraycopy(memoryBytes, readPos, target, offset, n)
        readPos += n
        return n
    }

    override fun getUri(): Uri? = if (servingMemory) openedUri else http.uri

    override fun getResponseHeaders(): Map<String, List<String>> =
        if (servingMemory) memoryHeaders else http.responseHeaders

    override fun close() {
        openedUri = null
        memoryBytes = EMPTY
        memoryHeaders = emptyMap()
        readPos = 0
        servingMemory = false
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
    private val prefetchCache: PrefetchMediaCache? = null,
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
        CatchupDataSource(httpFactory, ::sessionForUri, prefetchCache)
}
