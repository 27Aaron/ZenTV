package com.yangshipin.player.data

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import java.io.IOException
import java.util.UUID

/**
 * 节目单缓存：一次请求覆盖全部频道，按服务端给的刷新间隔（`intervalSec`，现在是 3 分钟）缓存。
 *
 * 节目单是锦上添花：取不到、过期都不影响播放，换台链路也不经过这里。
 */
object ProgramGuide {

    private const val TAG = "YspProgram"
    private const val KEY_GUID = "epg_guid"

    /** 服务端没给、或者给了个离谱的刷新间隔时用它（服务端现在是 3 分钟） */
    private const val DEFAULT_TTL_SEC = 180L
    private const val MIN_TTL_SEC = 60L
    private const val MAX_TTL_SEC = 1800L

    /** 取不到之后隔这么久再试，接口失效时不至于每开一次侧边栏都请求一遍 */
    private const val RETRY_BACKOFF_MS = 30_000L

    /** 没有节目正好落在「现在」时，最多把这么多秒之前结束的那档当成正在播 */
    private const val ENDED_GRACE_SEC = 600L

    private const val GUID_LENGTH = 32

    private val handler = Handler(Looper.getMainLooper())

    @Volatile
    private var programs: Map<String, List<Program>> = emptyMap()

    /** 下面几个时间都是 SystemClock.elapsedRealtime() 的读数，系统时间被校准也不受影响 */
    private var ttlSec = DEFAULT_TTL_SEC
    private var fetchedAtMs = -1L
    private var failedAtMs = 0L
    private var fetching = false

    /** 数据更新了，在主线程回调，界面自己刷新 */
    var onUpdated: (() -> Unit)? = null

    /** 服务器时间（秒），和节目单里的时间戳同一套时钟 */
    fun nowSec(): Long = YspClient.serverNowSec()

    /** 正在播出的那档 */
    fun current(pid: String, nowSec: Long = nowSec()): Program? {
        val list = programs[pid].orEmpty()
        return list.firstOrNull { nowSec >= it.startAt && nowSec < it.startAt + it.durationSec }
            ?: list.lastOrNull {
                // 节目单和实际播出常有几分钟出入，没有正好落在区间里的，取最近结束的那档。
                // 结束太久的不算，那是这份节目单已经过期（比如一直取不到新的）。
                it.startAt <= nowSec && nowSec < it.startAt + it.durationSec + ENDED_GRACE_SEC
            }
    }

    /** 下一档 */
    fun next(pid: String, nowSec: Long = nowSec()): Program? {
        val list = programs[pid].orEmpty()
        return list.firstOrNull { it.startAt > nowSec }
    }

    /**
     * 缓存里还没有、或者已经过期，就重新取一份（后台线程，不阻塞界面）。
     * 取不到不动缓存里的旧数据，隔 [RETRY_BACKOFF_MS] 再试。
     */
    @Synchronized
    fun refresh(context: Context, pids: List<String>) {
        if (pids.isEmpty() || fetching) return
        val now = SystemClock.elapsedRealtime()
        if (fetchedAtMs >= 0 && now - fetchedAtMs < ttlSec * 1000) return
        if (failedAtMs != 0L && now - failedAtMs < RETRY_BACKOFF_MS) return
        fetching = true
        val guid = guid(context)
        Thread({
            try {
                val guide = ProgramClient(guid).fetch(pids)
                synchronized(this) {
                    programs = guide.programs
                    ttlSec = guide.intervalSec.takeIf { it in MIN_TTL_SEC..MAX_TTL_SEC } ?: DEFAULT_TTL_SEC
                    fetchedAtMs = SystemClock.elapsedRealtime()
                    failedAtMs = 0L
                }
                handler.post { onUpdated?.invoke() }
            } catch (t: Throwable) {
                synchronized(this) {
                    failedAtMs = SystemClock.elapsedRealtime()
                }
                // 自己抛的（带说明的 IllegalStateException）和网络错误（IOException）一行就够看；
                // 别的都是没料到的，带上堆栈才查得下去
                if (t is IllegalStateException || t is IOException) {
                    Log.w(TAG, "节目单取不到: $t")
                } else {
                    Log.w(TAG, "节目单取不到", t)
                }
            } finally {
                synchronized(this) {
                    fetching = false
                }
            }
        }, "ysp-epg").start()
    }

    /**
     * 设备 id。不用登录，服务端只要求它是个 32 位的字符串，
     * 存下来保证这台机器每次用的是同一个。
     */
    private fun guid(context: Context): String {
        val prefs = context.applicationContext.getSharedPreferences(Channels.PREFS_NAME, Context.MODE_PRIVATE)
        val stored = prefs.getString(KEY_GUID, null)
        if (stored != null && stored.length == GUID_LENGTH && stored.all { it.isHexDigit() }) {
            return stored
        }
        val fresh = UUID.randomUUID().toString().replace("-", "")
        prefs.edit().putString(KEY_GUID, fresh).apply()
        return fresh
    }

    private fun Char.isHexDigit(): Boolean = this in '0'..'9' || this in 'a'..'f'
}
