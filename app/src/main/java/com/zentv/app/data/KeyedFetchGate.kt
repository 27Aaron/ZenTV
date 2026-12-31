package com.zentv.app.data

import android.os.Process
import android.os.SystemClock
import android.util.Log
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * 后台元数据 I/O 共享执行器：合并主节目单、单日兜底、回看节目单与异步对时，
 * 统一降到 [Process.THREAD_PRIORITY_BACKGROUND] 避免侧边栏动画期与主线程抢核，
 * 空闲 30 秒自动缩回 0 线程。
 */
internal object BgIo {

    val epg: ThreadPoolExecutor by lazy {
        ThreadPoolExecutor(
            2,
            2,
            30L,
            TimeUnit.SECONDS,
            LinkedBlockingQueue(),
        ) { r -> newThread("ysp-epg", r) }.apply {
            allowCoreThreadTimeOut(true)
        }
    }

    fun newThread(name: String, task: Runnable): Thread =
        Thread({
            runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND) }
            task.run()
        }, name).apply { isDaemon = true }
}

/**
 * 节目单/回看类请求的统一失败日志：可预期协议/网络异常只打一行摘要，未预期异常附带完整堆栈。
 */
internal fun logFetchError(tag: String, label: String, t: Throwable) {
    if (t is IllegalStateException || t is IOException) {
        Log.w(tag, "$label: $t")
    } else {
        Log.w(tag, label, t)
    }
}

/**
 * 轮询式等待 [CountDownLatch]，周期性检查 [shouldCancel] 以便被更新请求顶掉时及时退出。
 * 返回 true 表示在超时和取消前等到了 countDown；[handleInterrupt] 为 true 时捕获
 * [InterruptedException]、恢复中断标记并返回 false，否则向上抛出。
 */
internal fun CountDownLatch.awaitUntil(
    timeoutMs: Long,
    pollMs: Long = 100L,
    clockMs: () -> Long = { SystemClock.elapsedRealtime() },
    handleInterrupt: Boolean = true,
    shouldCancel: () -> Boolean,
): Boolean {
    val deadline = clockMs() + timeoutMs
    while (!shouldCancel()) {
        val left = deadline - clockMs()
        if (left <= 0L) return false
        try {
            if (await(minOf(left, pollMs), TimeUnit.MILLISECONDS)) return true
        } catch (e: InterruptedException) {
            if (!handleInterrupt) throw e
            Thread.currentThread().interrupt()
            return false
        }
    }
    return false
}

/**
 * 按 key 去重在途请求 + 失败退避的通用门控，供主节目单、单日/跨日兜底与回看节目单共用。
 *
 * 所有状态变更在单次同步块内原子完成：先清完在途与退避记录再触发完成回调，
 * 保证主线程在回调里查询 [isInBackoff] 时状态已经落定。
 */
internal class KeyedFetchGate(
    private val backoffMs: Long,
    private val clockMs: () -> Long = { SystemClock.elapsedRealtime() },
) {
    private val inFlight = HashSet<String>()
    private val failedAtMs = HashMap<String, Long>()

    @Synchronized
    fun tryEnter(key: String, nowMs: Long = clockMs()): Boolean {
        if (key in inFlight) return false
        val failedAt = failedAtMs[key]
        if (failedAt != null && isWithinBackoff(nowMs, failedAt)) return false
        inFlight.add(key)
        return true
    }

    @Synchronized
    fun complete(key: String, succeeded: Boolean, nowMs: Long = clockMs()) {
        inFlight.remove(key)
        if (succeeded) {
            failedAtMs.remove(key)
        } else {
            failedAtMs[key] = nowMs
        }
    }

    /** 当前不在途且仍处于失败退避期 */
    @Synchronized
    fun isInBackoff(key: String, nowMs: Long = clockMs()): Boolean {
        if (key in inFlight) return false
        val failedAt = failedAtMs[key] ?: return false
        return isWithinBackoff(nowMs, failedAt)
    }

    /** 上一次请求是否失败过（成功一次后清除） */
    @Synchronized
    fun hasFailed(key: String): Boolean = key in failedAtMs

    /** 仅保留满足条件的退避记录，跨日清理用 */
    @Synchronized
    fun retainBackoffs(keep: (String) -> Boolean) {
        failedAtMs.keys.removeAll { !keep(it) }
    }

    @Synchronized
    fun clear() {
        failedAtMs.clear()
    }

    /**
     * 通过门控后向 [executor] 投递任务；[block] 返回本次请求是否成功。
     * 无论成功、失败或线程池拒收，都在释放门控之后按需执行 [onDone]。
     */
    fun launch(
        key: String,
        executor: Executor,
        notifyOnFailure: Boolean = false,
        onError: (Throwable) -> Unit,
        onDone: () -> Unit,
        block: () -> Boolean,
    ): Boolean {
        if (!tryEnter(key)) return false
        try {
            executor.execute {
                var succeeded = false
                try {
                    succeeded = block()
                } catch (t: Throwable) {
                    onError(t)
                } finally {
                    complete(key, succeeded)
                }
                if (succeeded || notifyOnFailure) onDone()
            }
            return true
        } catch (t: Throwable) {
            complete(key, succeeded = false)
            onError(t)
            if (notifyOnFailure) onDone()
            return false
        }
    }

    private fun isWithinBackoff(nowMs: Long, failedAt: Long): Boolean {
        val elapsed = nowMs - failedAt
        return elapsed in 0L until backoffMs
    }
}
