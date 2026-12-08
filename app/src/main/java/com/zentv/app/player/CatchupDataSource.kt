package com.zentv.app.player

import android.net.Uri
import android.util.Log
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultHttpDataSource

/** 当前挂着的回看播放会话；普通直播为空 */
internal object CatchupSessions {

    class Session(
        /** 这次回看铸出来的播放列表地址（精确匹配播放器的取列表请求） */
        val playlistUrl: String,
        /** 回看起点，服务器时间（秒） */
        val startAtSec: Long,
        /** 列表改写器，时钟走服务器时间 */
        val rewriter: CatchupPlaylistRewriter,
    )

    @Volatile
    private var active: Session? = null

    fun activate(session: Session) {
        active = session
    }

    fun clearAll() {
        active = null
    }

    /** 这条请求是不是当前回看会话的播放列表 */
    fun forUri(uri: String): Session? = active?.takeIf { it.playlistUrl == uri }
}

/**
 * 回看数据源：包一层 HTTP，拦下当前回看会话的 m3u8 请求，把「直播形态」的播放列表
 * 经 [CatchupPlaylistRewriter] 改写成从回看点开始的 VOD 列表再交给 ExoPlayer；
 * 分片请求原样透传。没有回看会话时（普通直播）整个数据源就是纯透传，零开销。
 */
@UnstableApi
class CatchupDataSource(httpFactory: DefaultHttpDataSource.Factory) : BaseDataSource(/* isNetwork= */ true) {

    private val http = httpFactory.createDataSource()

    private var openedUri: Uri? = null
    private var servingRewritten = false
    private var rewritten: ByteArray = EMPTY
    private var readPos = 0
    private var upstreamOpen = false

    override fun open(dataSpec: DataSpec): Long {
        transferInitializing(dataSpec)
        openedUri = dataSpec.uri
        val session = CatchupSessions.forUri(dataSpec.uri.toString())
        val isPlaylist = dataSpec.uri.path?.endsWith(".m3u8") == true
        if (session == null || !isPlaylist) {
            servingRewritten = false
            val length = http.open(dataSpec)
            upstreamOpen = true
            transferStarted(dataSpec)
            return length
        }
        servingRewritten = true
        rewritten = EMPTY
        readPos = 0
        http.open(dataSpec)
        val upstream = try {
            readAllUpstream()
        } finally {
            http.close()
        }
        val result = session.rewriter.rewrite(upstream, dataSpec.uri.toString())
        Log.d(
            TAG,
            "catchup playlist rewritten: firstSeq=${result.firstSequence} " +
                "segs=${result.segmentCount} atLiveEdge=${result.atLiveEdge}",
        )
        rewritten = result.bytes
        transferStarted(dataSpec)
        return rewritten.size.toLong()
    }

    private fun readAllUpstream(): ByteArray {
        val out = java.io.ByteArrayOutputStream(16 * 1024)
        val buf = ByteArray(16 * 1024)
        while (true) {
            val n = http.read(buf, 0, buf.size)
            if (n == C.RESULT_END_OF_INPUT) break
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
        if (upstreamOpen) {
            upstreamOpen = false
            http.close()
        }
    }

    override fun getUri(): Uri? = if (servingRewritten) openedUri else http.uri

    /** 关闭时 http 还没开过（改写路径）不能去 close 它，会抛状态错 */
    private companion object {
        const val TAG = "YspCatchup"
        val EMPTY = ByteArray(0)
    }
}

/** 给 [HlsMediaSource] 用的工厂：造出来的每个数据源都带回看拦截 */
@UnstableApi
class CatchupDataSourceFactory(
    private val httpFactory: DefaultHttpDataSource.Factory,
) : DataSource.Factory {
    override fun createDataSource(): DataSource = CatchupDataSource(httpFactory)
}
