package com.zentv.app.data

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import java.io.IOException
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * 回看节目单仓库：按频道缓存（[CatchupClient] 自带 30 分钟有效期），
 * 打开「节目单」页或进入回看时才取，不做轮询。取失败隔 [RETRY_BACKOFF_MS] 再试。
 */
object CatchupGuides {

    private const val TAG = "YspCatchupApi"
    private const val RETRY_BACKOFF_MS = 60_000L

    private val handler = Handler(Looper.getMainLooper())

    /** 复用一条 daemon 线程，别每次都新建 */
    private val executor by lazy {
        ThreadPoolExecutor(
            1,
            1,
            15L,
            TimeUnit.SECONDS,
            LinkedBlockingQueue(),
        ) { r ->
            Thread(r, "ysp-catchup").apply { isDaemon = true }
        }.apply { allowCoreThreadTimeOut(true) }
    }

    /** 主线程上读写；后台线程只用捕获的局部引用发请求 */
    private var client: CatchupClient? = null
    private val failedAtMs = HashMap<String, Long>()
    private val inFlight = HashSet<String>()

    /** 数据更新了，在主线程回调，界面自己刷新 */
    var onUpdated: (() -> Unit)? = null

    /** 缓存里的节目单（含过期但在兜底期内的旧数据），没有就是 null */
    fun guide(pid: String): CatchupGuide? = client?.peek(pid)

    /** 内存吃紧时释放已缓存的回看节目单 */
    fun trim() {
        client?.trim()
    }

    /** 最近一次请求失败且还在退避期内（页面据此从「正在获取…」切到失败提示） */
    fun isFailed(pid: String): Boolean = synchronized(inFlight) {
        if (pid in inFlight) return false
        val failedAt = failedAtMs[pid] ?: return false
        SystemClock.elapsedRealtime() - failedAt < RETRY_BACKOFF_MS
    }

    /**
     * 缓存新鲜就直接用；过期或没有就在后台取一份。
     * 取到了经 [onUpdated] 通知界面；失败不动旧数据，通知界面切失败提示并隔 [RETRY_BACKOFF_MS] 再试。
     */
    fun ensure(context: Context, pid: String) {
        if (pid.isEmpty()) return
        val c = client ?: CatchupClient(ProgramGuide.deviceGuid(context.applicationContext)).also { client = it }
        if (c.isFresh(pid)) return
        val nowMs = SystemClock.elapsedRealtime()
        synchronized(inFlight) {
            if (pid in inFlight) return
            val failedAt = failedAtMs[pid]
            if (failedAt != null && nowMs - failedAt < RETRY_BACKOFF_MS) return
            inFlight.add(pid)
        }
        try {
            executor.execute {
                try {
                    c.load(pid, forceRefresh = true)
                    synchronized(inFlight) {
                        failedAtMs.remove(pid)
                        inFlight.remove(pid)
                    }
                } catch (t: Throwable) {
                    synchronized(inFlight) {
                        failedAtMs[pid] = SystemClock.elapsedRealtime()
                        inFlight.remove(pid)
                    }
                    if (t is IllegalStateException || t is IOException) {
                        Log.w(TAG, "回看节目单取不到 pid=$pid: $t")
                    } else {
                        Log.w(TAG, "回看节目单取不到 pid=$pid", t)
                    }
                } finally {
                    synchronized(inFlight) { inFlight.remove(pid) }
                }
                // 先清完 inFlight 再投递主线程回调，否则主线程调 isFailed(pid) 时还在 inFlight 里导致永久卡在加载态
                handler.post { onUpdated?.invoke() }
            }
        } catch (t: Throwable) {
            synchronized(inFlight) {
                inFlight.remove(pid)
                failedAtMs[pid] = SystemClock.elapsedRealtime()
            }
            Log.w(TAG, "启动回看节目单线程失败 pid=$pid", t)
            handler.post { onUpdated?.invoke() }
        }
    }
}
