package com.zentv.app.data

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import java.io.IOException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * 节目单缓存：一次请求覆盖全部频道，
 * 按服务端给的刷新间隔（`intervalSec`，现在是 3 分钟）缓存。
 *
 * 节目单是锦上添花：取不到、过期都不影响播放，换台链路也不经过这里。
 */
object ProgramGuide {

    private const val TAG = "YspProgram"
    private const val KEY_GUID = "epg_guid"

    /** 服务端没给、或给了个离谱的刷新间隔时用它（服务端现在是 3 分钟） */
    internal const val DEFAULT_TTL_SEC = 180L
    internal const val MIN_TTL_SEC = 60L
    internal const val MAX_TTL_SEC = 1800L

    /** 取不到之后隔这么久再试，接口失效时不至于每开一次侧边栏都请求一遍 */
    internal const val RETRY_BACKOFF_MS = 30_000L
    private const val DAILY_RETRY_BACKOFF_MS = 60_000L

    /** 没有节目正好落在「现在」时，最多把这么多秒之前结束的那档当成正在播 */
    internal const val ENDED_GRACE_SEC = 600L

    /** 跨日补出来的那档最长多久（再长说明前后两份节目单对不上，不硬拼） */
    internal const val MAX_CARRY_SEC = 12 * 3600L

    private const val GUID_LENGTH = 32

    private class DailyCache(val dateYmd: String, val programs: List<Program>)

    private val handler by lazy { Handler(Looper.getMainLooper()) }

    @Volatile
    private var programs: Map<String, List<Program>> = emptyMap()

    /** 按需拉取的次日/当日全天节目单兜底缓存：pid → (dateYmd, 节目列表) */
    private val dailyPrograms = ConcurrentHashMap<String, DailyCache>()
    private val dailyInFlight = HashSet<String>()
    private val dailyFailedAt = HashMap<String, Long>()

    /**
     * 跨日正在播：午夜前开播、现在还在这档里的节目。
     * 主接口的节目单是按「当天」给的，这档的节目名和时长都查不到，只有列表里下一档的开始时间；
     * 用它去前一天的全天节目单里把名字找回来，时长补到下一档开始（服务端把跨日的节目在 0 点截断了）。
     */
    private val midnightCarry = ConcurrentHashMap<String, Program>()
    private val midnightInFlight = HashSet<String>()
    private val midnightFailedAt = HashMap<String, Long>()

    /** 确认过「前一天最后一档没有跨到午夜」的频道：当晚不用再拉，免得每个进度 tick 都重试 */
    private val midnightNoCarry = HashSet<String>()

    private val dailyExecutor by lazy {
        ThreadPoolExecutor(
            1,
            1,
            15L,
            TimeUnit.SECONDS,
            LinkedBlockingQueue(),
        ) { r ->
            Thread(r, "ysp-epg-day").apply { isDaemon = true }
        }.apply { allowCoreThreadTimeOut(true) }
    }

    /** 主节目单也复用一条 daemon 线程，别每次刷新都新建线程 */
    private val refreshExecutor by lazy {
        ThreadPoolExecutor(
            1,
            1,
            15L,
            TimeUnit.SECONDS,
            LinkedBlockingQueue(),
        ) { r ->
            Thread(r, "ysp-epg").apply { isDaemon = true }
        }.apply { allowCoreThreadTimeOut(true) }
    }

    @Volatile
    private var cachedGuid: String? = null

    /** 下面几个时间都是 SystemClock.elapsedRealtime() 的读数，系统时间被校准也不受影响 */
    private var ttlSec = DEFAULT_TTL_SEC
    private var fetchedAtMs = -1L
    @Volatile
    private var failedAtMs = -1L
    private var fetching = false

    /** 数据更新了，在主线程回调，界面自己刷新 */
    var onUpdated: (() -> Unit)? = null

    /** 服务器时间（秒），和节目单里的时间戳同一套时钟 */
    fun nowSec(): Long = YspClient.serverNowSec()

    /** 正在播出的那档（主列表没有时，回退看跨日补出来的和已缓存的单日全天兜底） */
    fun current(pid: String, nowSec: Long = nowSec()): Program? {
        val main = programs[pid].orEmpty()
        pickCurrent(main, nowSec)?.let { return it }
        // 半夜那一段：主列表的第一档还在后面，说明正在播的这档是昨天开播的，主接口没给
        val first = main.firstOrNull()
        if (first != null && nowSec < first.startAt) {
            val carry = midnightCarry[pid]
            if (carry != null && nowSec >= carry.startAt && nowSec < carry.startAt + carry.durationSec) {
                return carry
            }
            ensureMidnightCarry(pid, first.startAt, nowSec)
        }
        return dailyPrograms[pid]?.let { pickCurrent(it.programs, nowSec) }
    }

    /** 下一档（临近午夜主列表没有下一档时，自动回退看已拉取的次日节目单） */
    fun next(pid: String, nowSec: Long = nowSec()): Program? =
        pickNext(programs[pid].orEmpty(), nowSec)
            ?: dailyPrograms[pid]?.let { pickNext(it.programs, nowSec) }

    /**
     * 侧边栏缩略图地址。服务端给的是**按频道**的实时截图，同一个频道每档节目都是同一个地址，
     * 所以「现在这档」缺失或没给图时，列表里任意一条的地址照样是这台台的画面，不用留空。
     */
    fun snapshotUrl(pid: String, nowSec: Long = nowSec()): String {
        val list = programs[pid].orEmpty()
        pickCurrent(list, nowSec)?.snapshotUrl?.takeIf { it.isNotEmpty() }?.let { return it }
        return list.firstOrNull { it.snapshotUrl.isNotEmpty() }?.snapshotUrl.orEmpty()
    }

    /**
     * 清掉已经跨日的单日节目单缓存和失败记录：
     * 只留今天和兜底目标日（18 点后是明天，否则是今天）的条目，
     * 长期不关机的盒子不会因为每天跨日而越积越多。
     */
    internal fun pruneDailyCache(nowSec: Long = nowSec()) {
        val today = DailyProgramClient.dateYmd(nowSec)
        val target = DailyProgramClient.targetDateYmd(nowSec)
        for (pid in dailyPrograms.keys.toList()) {
            val cache = dailyPrograms[pid] ?: continue
            if (!isDailyDateAllowed(cache.dateYmd, today, target)) {
                dailyPrograms.remove(pid, cache)
            }
        }
        // 跨日补出来的那档过了就扔；它只在下一档开始前有用
        for (pid in midnightCarry.keys.toList()) {
            val carry = midnightCarry[pid] ?: continue
            if (nowSec >= carry.startAt + carry.durationSec) {
                midnightCarry.remove(pid, carry)
            }
        }
        synchronized(dailyInFlight) {
            val stale = dailyFailedAt.keys.filterNot {
                isDailyDateAllowed(it.substringAfter(':'), today, target)
            }
            stale.forEach { dailyFailedAt.remove(it) }
        }
        // 跨日补拉的键记的是「昨天」，进 0 点后要留到第二天才能清，否则当晚又会重新一遍遍重试
        val yesterday = DailyProgramClient.previousDateYmd(nowSec)
        synchronized(midnightInFlight) {
            midnightFailedAt.keys.removeAll {
                val date = it.substringAfter(':')
                date != today && date != yesterday
            }
            midnightNoCarry.removeAll {
                val date = it.substringAfter(':')
                date != today && date != yesterday
            }
        }
    }

    internal fun isDailyDateAllowed(
        dateYmd: String,
        todayYmd: String,
        targetYmd: String,
    ): Boolean = dateYmd == todayYmd || dateYmd == targetYmd

    /**
     * 当前频道临近跨日没有「下一档」时，按需在后台拉该频道的次日（或当日）全天节目单；
     * 白天主列表已有下一档就不发请求，命中同日期缓存也不重复拉。
     */
    fun ensureNextProgram(pid: String, nowSec: Long = nowSec()) {
        if (pid.isEmpty()) return
        pruneDailyCache(nowSec)
        // 主节目单还在首次拉取途中时不抢跑，避免白天多发单日请求
        if (programs.isEmpty() && failedAtMs < 0L) return
        if (next(pid, nowSec) != null) return
        val dateYmd = DailyProgramClient.targetDateYmd(nowSec)
        if (dailyPrograms[pid]?.dateYmd == dateYmd) return
        val key = "$pid:$dateYmd"
        val nowMs = SystemClock.elapsedRealtime()
        synchronized(dailyInFlight) {
            if (key in dailyInFlight) return
            val failedAt = dailyFailedAt[key]
            if (failedAt != null && nowMs - failedAt < DAILY_RETRY_BACKOFF_MS) return
            dailyInFlight.add(key)
        }
        try {
            dailyExecutor.execute {
                var updated = false
                try {
                    val list = DailyProgramClient.fetch(pid, dateYmd)
                    if (list.isNotEmpty()) {
                        dailyPrograms[pid] = DailyCache(dateYmd, list)
                        synchronized(dailyInFlight) {
                            dailyFailedAt.remove(key)
                            dailyInFlight.remove(key)
                        }
                        Log.d(TAG, "补齐跨日节目单 pid=$pid date=$dateYmd (${list.size} 档)")
                        updated = true
                    } else {
                        synchronized(dailyInFlight) {
                            dailyFailedAt[key] = SystemClock.elapsedRealtime()
                            dailyInFlight.remove(key)
                        }
                    }
                } catch (t: Throwable) {
                    synchronized(dailyInFlight) {
                        dailyFailedAt[key] = SystemClock.elapsedRealtime()
                        dailyInFlight.remove(key)
                    }
                    Log.w(TAG, "次日节目单取不到 pid=$pid date=$dateYmd: $t")
                } finally {
                    synchronized(dailyInFlight) { dailyInFlight.remove(key) }
                }
                if (updated) handler.post { onUpdated?.invoke() }
            }
        } catch (t: Throwable) {
            synchronized(dailyInFlight) {
                dailyInFlight.remove(key)
                dailyFailedAt[key] = SystemClock.elapsedRealtime()
            }
            Log.w(TAG, "启动次日节目单线程失败 pid=$pid date=$dateYmd", t)
        }
    }

    /**
     * 主列表第一档开始之前，当前这档是午夜前开播的：去前一天的全天节目单把名字找回来。
     * 一天只在半夜这一小段里按频道各发一次，拉到了就缓存到下一档开始为止。
     */
    private fun ensureMidnightCarry(pid: String, nextStartAt: Long, nowSec: Long) {
        val yesterday = DailyProgramClient.previousDateYmd(nowSec)
        val key = "$pid:$yesterday"
        val nowMs = SystemClock.elapsedRealtime()
        synchronized(midnightInFlight) {
            if (midnightCarry[pid]?.let { it.startAt + it.durationSec == nextStartAt } == true) return
            if (key in midnightInFlight) return
            if (key in midnightNoCarry) return
            val failedAt = midnightFailedAt[key]
            if (failedAt != null && nowMs - failedAt < DAILY_RETRY_BACKOFF_MS) return
            midnightInFlight.add(key)
        }
        try {
            dailyExecutor.execute {
                var updated = false
                try {
                    val list = DailyProgramClient.fetch(pid, yesterday)
                    val carry = carryProgram(list.lastOrNull(), nextStartAt, DailyProgramClient.dayStartSec(nowSec))
                    if (carry != null) {
                        midnightCarry[pid] = carry
                        synchronized(midnightInFlight) {
                            midnightFailedAt.remove(key)
                            midnightNoCarry.remove(key)
                            midnightInFlight.remove(key)
                        }
                        Log.d(TAG, "跨日正在播 pid=$pid ${carry.title}（${carry.durationSec / 60} 分钟）")
                        updated = true
                    } else if (list.isNotEmpty()) {
                        // 拿到了全天节目单、最后一档确实没跨到午夜：这是当晚的结论，别再反复拉
                        synchronized(midnightInFlight) {
                            midnightFailedAt.remove(key)
                            midnightNoCarry.add(key)
                            midnightInFlight.remove(key)
                        }
                    } else {
                        // 空列表更像是一次没取到，按失败退避，下次再试
                        synchronized(midnightInFlight) {
                            midnightFailedAt[key] = SystemClock.elapsedRealtime()
                            midnightInFlight.remove(key)
                        }
                    }
                } catch (t: Throwable) {
                    synchronized(midnightInFlight) {
                        midnightFailedAt[key] = SystemClock.elapsedRealtime()
                        midnightInFlight.remove(key)
                    }
                    Log.w(TAG, "跨日节目单取不到 pid=$pid date=$yesterday: $t")
                } finally {
                    synchronized(midnightInFlight) { midnightInFlight.remove(key) }
                }
                if (updated) handler.post { onUpdated?.invoke() }
            }
        } catch (t: Throwable) {
            synchronized(midnightInFlight) {
                midnightInFlight.remove(key)
                midnightFailedAt[key] = SystemClock.elapsedRealtime()
            }
            Log.w(TAG, "启动跨日节目单线程失败 pid=$pid date=$yesterday", t)
        }
    }

    /**
     * 前一天全天节目单的最后一档 + 当天第一档的开始时间 → 跨过午夜的那档节目：
     * 开始时间取前一天那档，时长补到当天第一档开始（服务端把跨日的节目在 0 点截断了）。
     * 前一天最后一档得一直播到午夜才算「跨日还在播」（半夜停播的台不硬拼），
     * 时长明显不合理时也返回 null。
     */
    internal fun carryProgram(lastYesterday: Program?, nextStartAt: Long, midnightSec: Long): Program? {
        val last = lastYesterday ?: return null
        val lastEnd = safeAdd(last.startAt, last.durationSec)
        if (last.startAt <= 0L || lastEnd < midnightSec - ENDED_GRACE_SEC) return null
        val duration = nextStartAt - last.startAt
        if (duration !in 1..MAX_CARRY_SEC) return null
        return Program(last.title, last.startAt, duration)
    }

    internal fun clampTtl(intervalSec: Long): Long =
        intervalSec.takeIf { it in MIN_TTL_SEC..MAX_TTL_SEC } ?: DEFAULT_TTL_SEC

    internal fun shouldSkipRefresh(
        nowMs: Long,
        fetchedAtMs: Long,
        ttlSec: Long,
        failedAtMs: Long,
    ): Boolean {
        if (fetchedAtMs >= 0L && nowMs - fetchedAtMs < ttlSec * 1000L) return true
        if (failedAtMs >= 0L && nowMs - failedAtMs < RETRY_BACKOFF_MS) return true
        return false
    }

    internal fun pickCurrent(list: List<Program>, nowSec: Long): Program? {
        var bestGrace: Program? = null
        var bestGraceEnd = Long.MIN_VALUE
        for (item in list) {
            val endAt = safeAdd(item.startAt, item.durationSec)
            if (nowSec >= item.startAt && nowSec < endAt) return item
            // 节目单和实际播出常有几分钟出入，没有正好落在区间里的，取最近结束的那档。
            // 结束太久的不算，那是这份节目单已经过期。
            if (item.startAt <= nowSec && nowSec < safeAdd(endAt, ENDED_GRACE_SEC) && endAt >= bestGraceEnd) {
                bestGrace = item
                bestGraceEnd = endAt
            }
        }
        return bestGrace
    }

    internal fun pickNext(list: List<Program>, nowSec: Long): Program? {
        for (item in list) {
            if (item.startAt > nowSec) return item
        }
        return null
    }

    private fun safeAdd(a: Long, b: Long): Long =
        if (b > 0L && a > Long.MAX_VALUE - b) Long.MAX_VALUE else a + b

    /**
     * 缓存里还没有、或者已经过期，就重新取一份（后台线程，不阻塞界面）。
     * 取不到不动缓存里的旧数据，隔 [RETRY_BACKOFF_MS] 再试。
     */
    @Synchronized
    fun refresh(context: Context, pids: List<String>) {
        if (pids.isEmpty() || fetching) return
        val now = SystemClock.elapsedRealtime()
        if (shouldSkipRefresh(now, fetchedAtMs, ttlSec, failedAtMs)) return
        fetching = true
        val appCtx = context.applicationContext
        val pidsSnapshot = pids.toList()
        try {
            refreshExecutor.execute {
                var updated = false
                try {
                    val guide = ProgramClient(guid(appCtx)).fetch(pidsSnapshot)
                    val nowSec = nowSec()
                    synchronized(this) {
                        programs = guide.programs
                        ttlSec = clampTtl(guide.intervalSec)
                        fetchedAtMs = SystemClock.elapsedRealtime()
                        failedAtMs = -1L
                        fetching = false
                    }
                    pruneDailyCache(nowSec)
                    updated = true
                } catch (t: Throwable) {
                    synchronized(this) {
                        failedAtMs = SystemClock.elapsedRealtime()
                        fetching = false
                    }
                    // 自己抛的（带说明的 IllegalStateException）和网络错误（IOException）一行就够看，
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
                if (updated) handler.post { onUpdated?.invoke() }
            }
        } catch (t: Throwable) {
            fetching = false
            failedAtMs = SystemClock.elapsedRealtime()
            Log.w(TAG, "启动节目单线程失败", t)
        }
    }

    /** 给同仓库的回看接口复用同一台机器的 guid（生成与存取只在这里） */
    internal fun deviceGuid(appContext: Context): String = guid(appContext)

    /**
     * 设备 id。不用登录，服务端只要求是个 32 位字符串。
     * 存下来保证这台机器每次用的是同一个（内存缓存，避免反复碰磁盘）。
     */
    private fun guid(appContext: Context): String {
        cachedGuid?.let { return it }
        synchronized(this) {
            cachedGuid?.let { return it }
            val prefs = appContext.getSharedPreferences(Channels.PREFS_NAME, Context.MODE_PRIVATE)
            val stored = prefs.getString(KEY_GUID, null)
            val resolved = if (stored != null && stored.length == GUID_LENGTH && stored.all { it.isHexDigit() }) {
                stored
            } else {
                UUID.randomUUID().toString().replace("-", "").also {
                    prefs.edit().putString(KEY_GUID, it).apply()
                }
            }
            cachedGuid = resolved
            return resolved
        }
    }

    private fun Char.isHexDigit(): Boolean = this in '0'..'9' || this in 'a'..'f'
}
