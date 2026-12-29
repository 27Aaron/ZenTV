package com.zentv.app.data

import android.app.ActivityManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.drawable.BitmapDrawable
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.util.LruCache
import android.widget.ImageView
import com.zentv.app.Motion
import java.io.File
import java.lang.ref.WeakReference
import java.util.concurrent.LinkedBlockingDeque
import java.util.concurrent.PriorityBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * 选台侧边栏节目快照的轻量加载器（零三方依赖，兼顾老旧电视盒子低内存与丝滑浏览）：
 * - 按设备内存分级：普通设备 6 MB LRU（全量 53 个台常驻内存不互挤），低内存盒子维持 3 MB；
 *   统一 RGB_565 + 降采样到 320×180 内；
 * - 独立 1 线程本地磁盘快车道 + 4 线程分级网络池（可见冷缺 > 过期静默刷新 > 后台预取）；
 * - 轻量本地磁盘缓存（cacheDir/snapshots，上限 2 MB）：退后台或重开后 1~3 ms 先出旧图不黑块，
 *   超过 60 秒后台静默拉最新实时截图替换（Stale-While-Revalidate）；
 * - 相同 URL 并发去重且支持从预取无损升级为高优可见请求，ImageView 复用时用 tag 比对丢弃迟到回调。
 */
object SnapshotLoader {

    private const val TAG = "YspSnapshot"
    internal const val LOW_RAM_CACHE_KB = 3 * 1024
    internal const val NORMAL_CACHE_KB = 6 * 1024
    private const val CACHE_TTL_MS = 60_000L
    internal const val FAILURE_BACKOFF_MS = 30_000L
    private const val MAX_FAILED_TRACKED = 128
    private const val MAX_IMAGE_BYTES = 512 * 1024
    private const val MAX_DECODE_WIDTH = 320
    private const val MAX_DECODE_HEIGHT = 180
    private const val NET_THREADS = 4
    private const val MAX_PREFETCH_BATCH = 64

    internal const val PRIORITY_VISIBLE_COLD = 0
    internal const val PRIORITY_VISIBLE_REFRESH = 1
    internal const val PRIORITY_PREFETCH = 2

    private class CachedBitmap(val bitmap: Bitmap, val fetchedAtMs: Long)

    /** LIFO 阻塞队列：本地磁盘快车道也优先服务最新可见槽位 */
    private class LifoBlockingDeque<E : Any> : LinkedBlockingDeque<E>() {
        override fun offer(e: E): Boolean = offerFirst(e)
        override fun offer(e: E, timeout: Long, unit: TimeUnit): Boolean = offerFirst(e, timeout, unit)
    }

    /** 分级任务：可见请求按 LIFO（快滑保当前屏），后台预取按 FIFO（由近及远顺序预热） */
    internal class PriorityTask(
        val priority: Int,
        val seq: Long,
        private val block: Runnable,
    ) : Runnable, Comparable<PriorityTask> {
        override fun run() = block.run()

        override fun compareTo(other: PriorityTask): Int {
            if (priority != other.priority) return priority.compareTo(other.priority)
            return if (priority < PRIORITY_PREFETCH) {
                other.seq.compareTo(seq)
            } else {
                seq.compareTo(other.seq)
            }
        }
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val taskSeq = AtomicLong(0L)
    private val initLock = Any()

    @Volatile
    private var initialized = false

    @Volatile
    var isLowRamDevice: Boolean = false
        private set

    @Volatile
    private var diskCache: SnapshotDiskCache? = null

    private val cache = object : LruCache<String, CachedBitmap>(LOW_RAM_CACHE_KB) {
        override fun sizeOf(key: String, value: CachedBitmap): Int =
            (value.bitmap.allocationByteCount / 1024).coerceAtLeast(1)
    }

    /** 失败 URL 退避表（elapsedRealtime 毫秒）：坏图/404 在退避期内不反复抢占下载线程 */
    private val failedAt = HashMap<String, Long>()

    /** 正在拉取中的 URL 与代次（弱引用等待者，避免持有已销毁页面，也防止旧代次完成时误删新代次） */
    private val inFlight = InFlightTracker<WeakReference<ImageView>>()

    /** 1 条独立本地读盘快车道：1~3 ms 读盘解码，绝不被慢网请求堵住 */
    private val diskExecutor = ThreadPoolExecutor(
        1,
        1,
        15L,
        TimeUnit.SECONDS,
        LifoBlockingDeque(),
    ) { r -> BgIo.newThread("ysp-thumb-disk", r) }.apply { allowCoreThreadTimeOut(true) }

    /** 4 条后台低优先网络线程（贴合单域名 Keep-Alive 池），按三级优先级调度 */
    private val netExecutor = ThreadPoolExecutor(
        NET_THREADS,
        NET_THREADS,
        15L,
        TimeUnit.SECONDS,
        PriorityBlockingQueue(),
    ) { r -> BgIo.newThread("ysp-thumb", r) }.apply { allowCoreThreadTimeOut(true) }

    /** 各解码线程各自复用 16 KB 临时缓冲（兼容 API 21 不用 ThreadLocal.withInitial） */
    private val decodeScratch = object : ThreadLocal<ByteArray>() {
        override fun initialValue(): ByteArray = ByteArray(16 * 1024)
    }

    /**
     * 登记应用上下文：零主线程磁盘 I/O，仅按设备内存分级配置 LRU 上限并指向 `cacheDir/snapshots`。
     * 在 `PlayerActivity.onCreate` 调用一次即可，重复调用安全幂等。
     */
    fun init(context: Context) {
        if (initialized) return
        synchronized(initLock) {
            if (initialized) return
            val appCtx = context.applicationContext
            val am = appCtx.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            val lowRam = am?.isLowRamDevice == true
            isLowRamDevice = lowRam
            val targetKb = if (lowRam) LOW_RAM_CACHE_KB else NORMAL_CACHE_KB
            synchronized(cache) {
                cache.resize(targetKb)
            }
            diskCache = SnapshotDiskCache(File(appCtx.cacheDir, "snapshots"))
            initialized = true
        }
    }

    /**
     * 退到后台或系统内存吃紧时，把内存缓存和排队任务一起放掉（保留磁盘小缓存，回来可 1~3 ms 先出图）。
     * 在跑的任务完成时发现代次变了，不再误删新一代在途记录，也不回填内存缓存。
     * 只能在主线程调用。
     */
    fun trim() {
        inFlight.reset()
        diskExecutor.queue.clear()
        netExecutor.queue.clear()
        synchronized(failedAt) {
            failedAt.clear()
        }
        synchronized(cache) {
            cache.evictAll()
        }
    }

    /**
     * 把 [url] 的快照异步贴到 [target] 上；[url] 为空时清空已有位图露出占位底色。
     * [allowNetwork] 为 false 时（高速惯性滑行中）仅命中内存与本地磁盘，不新发网络请求，
     * 滑行停稳后再补拉当前屏，避免把并发线程浪费在飞速划过的行上。
     * 只能在主线程调用。
     */
    fun bind(target: ImageView, url: String, allowNetwork: Boolean = true) {
        if (url.isEmpty() || !isSafeImageUrl(url)) {
            target.tag = null
            clearBitmap(target)
            return
        }
        val prevTag = target.tag as? String
        target.tag = url

        val cached = cache.get(url)
        val now = SystemClock.elapsedRealtime()
        if (cached != null) {
            applyBitmap(target, cached.bitmap, animate = false)
            if (now - cached.fetchedAtMs < CACHE_TTL_MS) return
            // 内存缓存已过期：先留着旧图不闪烁，后台静默拉一张新的
            if (allowNetwork) {
                enqueueNetwork(
                    url = url,
                    targetRef = WeakReference(target),
                    priority = PRIORITY_VISIBLE_REFRESH,
                    keepAliveWithoutWaiters = false,
                )
            }
            return
        }

        if (prevTag != url) {
            clearBitmap(target)
        }
        val disk = diskCache
        val targetRef = WeakReference(target)
        if (disk != null) {
            val gen = inFlight.generation
            diskExecutor.execute {
                loadFromDiskForBind(disk, url, targetRef, gen, allowNetwork)
            }
        } else if (allowNetwork) {
            enqueueNetwork(
                url = url,
                targetRef = targetRef,
                priority = PRIORITY_VISIBLE_COLD,
                keepAliveWithoutWaiters = false,
            )
        }
    }

    /**
     * 后台低优先预热一批缩略图地址（顺序按近到远）：
     * 已有保鲜内存图或处于失败退避期的地址直接跳过；若随后滚入可见区，[bind] 会将其无损升级为高优。
     */
    fun prefetch(urls: Collection<String>) {
        if (urls.isEmpty()) return
        val now = SystemClock.elapsedRealtime()
        var accepted = 0
        for (url in urls) {
            if (accepted >= MAX_PREFETCH_BATCH) break
            if (url.isEmpty() || !isSafeImageUrl(url)) continue
            val cached = cache.get(url)
            if (cached != null && now - cached.fetchedAtMs < CACHE_TTL_MS) continue
            if (isInFailureBackoff(url, now)) continue
            enqueueNetwork(
                url = url,
                targetRef = null,
                priority = PRIORITY_PREFETCH,
                keepAliveWithoutWaiters = true,
            )
            accepted++
        }
    }

    /** 释放引用、避免复用池里的视图再被迟到回调改图 */
    fun clearTarget(target: ImageView) {
        target.tag = null
        clearBitmap(target)
    }

    /**
     * 异步新图从占位底色上淡入，别让缩略图一帧蹦出来；
     * 命中内存或本地磁盘缓存直接显示（避免切分组、滚动或退后台回来时发虚），同一地址的 60 秒静默刷新也直接换。
     */
    private fun applyBitmap(target: ImageView, bitmap: Bitmap, animate: Boolean) {
        val showing = (target.drawable as? BitmapDrawable)?.bitmap
        target.animate().cancel()
        if (showing === bitmap) {
            target.alpha = 1f
            return
        }
        if (!animate || showing != null) {
            target.alpha = 1f
            target.setImageBitmap(bitmap)
            return
        }
        target.alpha = 0f
        target.setImageBitmap(bitmap)
        target.animate()
            .alpha(1f)
            .setDuration(Motion.THUMB_FADE_IN_MS)
            .setInterpolator(Motion.FLUID_OUT)
            .start()
    }

    private fun clearBitmap(target: ImageView) {
        target.animate().cancel()
        target.alpha = 1f
        target.setImageDrawable(null)
    }

    private fun loadFromDiskForBind(
        disk: SnapshotDiskCache,
        url: String,
        targetRef: WeakReference<ImageView>,
        gen: Int,
        allowNetwork: Boolean,
    ) {
        if (gen != inFlight.generation) return
        val liveView = targetRef.get()
        if (liveView == null || liveView.tag != url) return

        // 排队 1~2 ms 期间可能已有并发任务把图写进了内存
        val mem = cache.get(url)
        val now = SystemClock.elapsedRealtime()
        if (mem != null) {
            postApply(targetRef, url, mem.bitmap, gen, animate = false)
            if (allowNetwork && now - mem.fetchedAtMs >= CACHE_TTL_MS) {
                enqueueNetwork(url, targetRef, PRIORITY_VISIBLE_REFRESH, keepAliveWithoutWaiters = false)
            }
            return
        }

        val entry = disk.read(url, MAX_IMAGE_BYTES)
        if (entry != null) {
            val bitmap = decodeSampled(entry.bytes)
            if (bitmap != null) {
                val stale = entry.ageMs >= CACHE_TTL_MS
                val fetchedAt = if (stale) now - CACHE_TTL_MS else (now - entry.ageMs).coerceAtLeast(0L)
                putMemoryIfFresher(url, bitmap, fetchedAt, gen)
                postApply(targetRef, url, bitmap, gen, animate = false)
                if (stale && allowNetwork) {
                    enqueueNetwork(url, targetRef, PRIORITY_VISIBLE_REFRESH, keepAliveWithoutWaiters = false)
                }
                return
            }
            disk.delete(url)
        }

        if (allowNetwork && gen == inFlight.generation && targetRef.get()?.tag == url) {
            enqueueNetwork(url, targetRef, PRIORITY_VISIBLE_COLD, keepAliveWithoutWaiters = false)
        }
    }

    private fun enqueueNetwork(
        url: String,
        targetRef: WeakReference<ImageView>?,
        priority: Int,
        keepAliveWithoutWaiters: Boolean,
    ) {
        if (isInFailureBackoff(url, SystemClock.elapsedRealtime())) return
        val gen = inFlight.enqueue(
            url = url,
            waiter = targetRef,
            priority = priority,
            keepAliveWithoutWaiters = keepAliveWithoutWaiters,
        ) { existing, incoming ->
            val a = existing.get()
            a != null && a === incoming.get()
        } ?: return

        val task = PriorityTask(priority, taskSeq.incrementAndGet()) {
            runNetworkTask(url, gen, priority == PRIORITY_PREFETCH)
        }
        netExecutor.execute(task)
    }

    private fun runNetworkTask(url: String, gen: Int, isPrefetch: Boolean) {
        if (gen != inFlight.generation) return
        // 排队期间用户可能已经划走：发请求前再确认一次，纯可见绑定没有活着的等待者就放弃，
        // 若已被高优插队任务抢先 claim，这里也会直接空退。
        if (!inFlight.claim(url, gen) { it.get()?.tag == url }) return

        // 后台预取路径先看本地磁盘：未过期则免网络直入内存，过期则先温热旧图再拉新图
        if (isPrefetch) {
            val existingMem = cache.get(url)
            val now = SystemClock.elapsedRealtime()
            if (existingMem != null && now - existingMem.fetchedAtMs < CACHE_TTL_MS) {
                val waiters = inFlight.complete(url, gen)
                notifyWaiters(waiters, url, existingMem.bitmap, gen, animate = false)
                return
            }
            val disk = diskCache
            val diskEntry = disk?.read(url, MAX_IMAGE_BYTES)
            if (diskEntry != null) {
                val diskBitmap = decodeSampled(diskEntry.bytes)
                if (diskBitmap != null) {
                    val stale = diskEntry.ageMs >= CACHE_TTL_MS
                    val fetchedAt = if (stale) now - CACHE_TTL_MS else (now - diskEntry.ageMs).coerceAtLeast(0L)
                    putMemoryIfFresher(url, diskBitmap, fetchedAt, gen)
                    if (!stale) {
                        val waiters = inFlight.complete(url, gen)
                        notifyWaiters(waiters, url, diskBitmap, gen, animate = false)
                        return
                    }
                } else {
                    disk.delete(url)
                }
            }
        }

        val fetched = fetchAndDecode(url)
        val waiters = inFlight.complete(url, gen)
        if (gen != inFlight.generation) return
        if (fetched == null) {
            recordFailure(url, SystemClock.elapsedRealtime())
            return
        }
        clearFailure(url)
        diskCache?.write(url, fetched.bytes)
        putMemoryIfFresher(url, fetched.bitmap, SystemClock.elapsedRealtime(), gen)
        notifyWaiters(waiters, url, fetched.bitmap, gen, animate = true)
    }

    private fun putMemoryIfFresher(url: String, bitmap: Bitmap, fetchedAtMs: Long, gen: Int) {
        synchronized(cache) {
            if (gen != inFlight.generation) return
            val existing = cache.get(url)
            if (existing == null || fetchedAtMs >= existing.fetchedAtMs) {
                cache.put(url, CachedBitmap(bitmap, fetchedAtMs))
            }
        }
    }

    private fun postApply(
        targetRef: WeakReference<ImageView>,
        url: String,
        bitmap: Bitmap,
        gen: Int,
        animate: Boolean,
    ) {
        mainHandler.post {
            if (gen != inFlight.generation) return@post
            val view = targetRef.get() ?: return@post
            if (view.tag == url) {
                applyBitmap(view, bitmap, animate = animate)
            }
        }
    }

    private fun notifyWaiters(
        waiters: List<WeakReference<ImageView>>,
        url: String,
        bitmap: Bitmap,
        gen: Int,
        animate: Boolean,
    ) {
        if (waiters.isEmpty()) return
        mainHandler.post {
            if (gen != inFlight.generation) return@post
            for (ref in waiters) {
                val view = ref.get() ?: continue
                if (view.tag == url) {
                    applyBitmap(view, bitmap, animate = animate)
                }
            }
        }
    }

    internal fun isInFailureBackoff(url: String, nowMs: Long): Boolean = synchronized(failedAt) {
        val ts = failedAt[url] ?: return false
        val elapsed = nowMs - ts
        if (elapsed in 0L until FAILURE_BACKOFF_MS) {
            true
        } else {
            failedAt.remove(url)
            false
        }
    }

    internal fun recordFailure(url: String, nowMs: Long) {
        synchronized(failedAt) {
            if (failedAt.size >= MAX_FAILED_TRACKED) {
                failedAt.entries.removeAll { (_, ts) ->
                    (nowMs - ts) !in 0L until FAILURE_BACKOFF_MS
                }
                if (failedAt.size >= MAX_FAILED_TRACKED) failedAt.clear()
            }
            failedAt[url] = nowMs
        }
    }

    internal fun clearFailure(url: String) {
        synchronized(failedAt) {
            failedAt.remove(url)
        }
    }

    /**
     * 跟踪正在拉取的 URL 及其代次：
     * - [reset] 抬高代次并清空在途表后，旧代次的下载完成时只能移除自己这一代的记录，
     *   不会把新代次刚刚入队的同 URL 请求误删导致永久丢失缩略图；
     * - 支持从后台预取无损升级为高优可见请求：未开始前允许插队，最先 [claim] 到的那次真正下载，
     *   低优老任务轮到时看到 `started == true` 直接空退。
     */
    internal class InFlightTracker<T> {
        private class Entry<T>(
            val gen: Int,
            val waiters: MutableList<T>,
            var keepAliveWithoutWaiters: Boolean,
            var bestPriority: Int,
            var started: Boolean = false,
        )

        private val entries = HashMap<String, Entry<T>>()

        @Volatile
        var generation: Int = 0
            private set

        @Synchronized
        fun enqueue(
            url: String,
            waiter: T? = null,
            priority: Int = PRIORITY_VISIBLE_COLD,
            keepAliveWithoutWaiters: Boolean = waiter == null,
            sameWaiter: (T, T) -> Boolean = { a, b -> a == b },
        ): Int? {
            val gen = generation
            val existing = entries[url]
            if (existing != null && existing.gen == gen) {
                if (waiter != null && existing.waiters.none { sameWaiter(it, waiter) }) {
                    existing.waiters.add(waiter)
                }
                if (keepAliveWithoutWaiters) existing.keepAliveWithoutWaiters = true
                if (!existing.started && priority < existing.bestPriority) {
                    existing.bestPriority = priority
                    return gen
                }
                return null
            }
            val list = ArrayList<T>(2)
            if (waiter != null) list.add(waiter)
            entries[url] = Entry(gen, list, keepAliveWithoutWaiters, priority)
            return gen
        }

        @Synchronized
        fun claim(url: String, gen: Int, isAlive: (T) -> Boolean): Boolean {
            if (gen != generation) return false
            val entry = entries[url] ?: return false
            if (entry.gen != gen || entry.started) return false
            if (entry.keepAliveWithoutWaiters || entry.waiters.any(isAlive)) {
                entry.started = true
                return true
            }
            entries.remove(url)
            return false
        }

        @Synchronized
        fun complete(url: String, gen: Int): List<T> {
            val entry = entries[url] ?: return emptyList()
            if (entry.gen != gen) return emptyList()
            entries.remove(url)
            return entry.waiters
        }

        @Synchronized
        fun reset(): Int {
            generation++
            entries.clear()
            return generation
        }
    }

    private class FetchedImage(val bytes: ByteArray, val bitmap: Bitmap)

    private fun fetchAndDecode(url: String): FetchedImage? {
        return try {
            val bytes = Http.getBytes(url, Http.QUICK_TIMEOUT_MS, MAX_IMAGE_BYTES)
            val bitmap = decodeSampled(bytes) ?: return null
            FetchedImage(bytes, bitmap)
        } catch (t: Throwable) {
            Log.d(TAG, "load failed: $url ($t)")
            null
        }
    }

    private fun decodeSampled(bytes: ByteArray): Bitmap? {
        val scratch = decodeScratch.get()
        val bounds = BitmapFactory.Options().apply {
            inJustDecodeBounds = true
            inTempStorage = scratch
        }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        val opts = BitmapFactory.Options().apply {
            inSampleSize = computeSampleSize(bounds.outWidth, bounds.outHeight, MAX_DECODE_WIDTH, MAX_DECODE_HEIGHT)
            inPreferredConfig = Bitmap.Config.RGB_565
            inTempStorage = scratch
        }
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
    }

    /** 只接受合法的 http/https 图片地址，防异常字符串进入网络层 */
    internal fun isSafeImageUrl(url: String): Boolean {
        if (url.length > 512) return false
        return url.startsWith("http://") || url.startsWith("https://")
    }

    /** 计算 2 的幂次降采样率，保证解码后的宽高都不超过上限（过大封面也不会 OOM） */
    internal fun computeSampleSize(rawW: Int, rawH: Int, maxW: Int, maxH: Int): Int {
        if (rawW <= 0 || rawH <= 0 || maxW <= 0 || maxH <= 0) return 1
        var sample = 1
        while (rawW / sample > maxW || rawH / sample > maxH) {
            sample *= 2
        }
        return sample
    }
}
