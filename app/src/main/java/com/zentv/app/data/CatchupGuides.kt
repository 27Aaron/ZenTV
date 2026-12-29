package com.zentv.app.data

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import java.io.IOException

/**
 * 回看节目单仓库：按频道缓存（[CatchupClient] 自带 30 分钟有效期），
 * 打开「节目单」页或进入回看时才取，不做轮询。取失败隔 [RETRY_BACKOFF_MS] 再试。
 */
object CatchupGuides {

    private const val TAG = "YspCatchupApi"
    private const val RETRY_BACKOFF_MS = 60_000L

    private val handler = Handler(Looper.getMainLooper())
    private val gate = KeyedFetchGate(RETRY_BACKOFF_MS)

    @Volatile
    private var client: CatchupClient? = null

    /** 数据更新了，在主线程回调，界面自己刷新 */
    var onUpdated: (() -> Unit)? = null

    /** 缓存里的节目单（含过期但在兜底期内的旧数据），没有就是 null */
    fun guide(pid: String): CatchupGuide? = client?.peek(pid)

    /** 内存吃紧时释放已缓存的回看节目单 */
    fun trim() {
        client?.trim()
        gate.clear()
    }

    /** 最近一次请求失败且还在退避期内（页面据此从「正在获取…」切到失败提示） */
    fun isFailed(pid: String): Boolean = gate.isInBackoff(pid)

    /**
     * 缓存新鲜就直接用；过期或没有就在后台取一份。
     * 取到了经 [onUpdated] 通知界面；失败不动旧数据，通知界面切失败提示并隔 [RETRY_BACKOFF_MS] 再试。
     */
    fun ensure(context: Context, pid: String) {
        if (pid.isEmpty()) return
        val c = getClient(context.applicationContext)
        if (c.isFresh(pid)) return
        gate.launch(
            key = pid,
            executor = BgIo.epg,
            notifyOnFailure = true,
            onError = { t ->
                if (t is IllegalStateException || t is IOException) {
                    Log.w(TAG, "回看节目单取不到 pid=$pid: $t")
                } else {
                    Log.w(TAG, "回看节目单取不到 pid=$pid", t)
                }
            },
            onDone = { handler.post { onUpdated?.invoke() } },
        ) {
            c.load(pid)
            true
        }
    }

    private fun getClient(appContext: Context): CatchupClient =
        client ?: synchronized(this) {
            client ?: CatchupClient(ProgramGuide.deviceGuid(appContext)).also { client = it }
        }
}
