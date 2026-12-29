package com.zentv.app.data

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
import java.lang.ref.WeakReference
import java.util.concurrent.LinkedBlockingDeque
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * 选台侧边栏节目快照的轻量加载器（零三方依赖，专为老旧电视盒子控内存）：
 * - 内存 LRU 有上限（按解码字节数算，最多 3 MB；RGB_565 + 降采样到 320×180 内）；
 * - 实时截图 URL 不变但内容随播出更新：命中缓存立即展示不闪烁，
 *   超过 60 秒后台静默刷新；
 * - 相同 URL 并发去重，ImageView 复用时用 tag 比对丢弃迟到回调。
 */
object SnapshotLoader {

    private const val TAG = "YspSnapshot"
    private const val MAX_CACHE_KB = 3 * 1024
    private const val CACHE_TTL_MS = 60_000L
    internal const val FAILURE_BACKOFF_MS = 30_000L
    private const val MAX_FAILED_TRACKED = 128
    private const val MAX_IMAGE_BYTES = 512 * 1024
    private const val MAX_DECODE_WIDTH = 320
    private const val MAX_DECODE_HEIGHT = 180

    private class CachedBitmap(val bitmap: Bitmap, val fetchedAtMs: Long)

    /** LIFO 阻塞队列：快速滚动时把最新可见的槽位插到队头，优先加载当前屏幕上的缩略图 */
    private class LifoBlockingDeque<E : Any> : LinkedBlockingDeque<E>() {
        override fun offer(e: E): Boolean = offerFirst(e)
        override fun offer(e: E, timeout: Long, unit: TimeUnit): Boolean = offerFirst(e, timeout, unit)
    }

    private val mainHandler = Handler(Looper.getMainLooper())

    private val cache = object : LruCache<String, CachedBitmap>(MAX_CACHE_KB) {
        override fun sizeOf(key: String, value: CachedBitmap): Int =
            (value.bitmap.allocationByteCount / 1024).coerceAtLeast(1)
    }

    /** 失败 URL 退避表（elapsedRealtime 毫秒）：坏图/404 在退避期内不反复抢占 2 条下载线程 */
    private val failedAt = HashMap<String, Long>()

    /** 正在拉取中的 URL 与代次（弱引用等待者，避免持有已销毁页面，也防止旧代次完成时误删新代次） */
    private val inFlight = InFlightTracker<WeakReference<ImageView>>()

    private val executor = ThreadPoolExecutor(
        2,
        2,
        15L,
        TimeUnit.SECONDS,
        LifoBlockingDeque(),
    ) { r -> BgIo.newThread("ysp-thumb", r) }.apply { allowCoreThreadTimeOut(true) }

    /** 2 条解码线程各自复用 16 KB 临时缓冲（兼容 API 21 不用 ThreadLocal.withInitial） */
    private val decodeScratch = object : ThreadLocal<ByteArray>() {
        override fun initialValue(): ByteArray = ByteArray(16 * 1024)
    }

    /**
     * 退到后台或系统内存吃紧时，把缓存和排队任务一起放掉。
     * 在跑的最多两个任务完成时发现代次变了，不再误删新一代在途记录，也不回填缓存。
     * 只能在主线程调用（要清 ImageView 之外的状态）。
     */
    fun trim() {
        inFlight.reset()
        executor.queue.clear()
        synchronized(failedAt) {
            failedAt.clear()
        }
        synchronized(cache) {
            cache.evictAll()
        }
    }

    /**
     * 把 [url] 的快照异步贴到 [target] 上；[url] 为空时清空已有位图露出占位底色。
     * 只能在主线程调用。
     */
    fun bind(target: ImageView, url: String) {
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
            // 缓存已过期：先留着旧图不闪烁，后台静默拉一张新的
            enqueue(url, target)
            return
        }

        if (prevTag != url) {
            clearBitmap(target)
        }
        enqueue(url, target)
    }

    /** 释放引用、避免复用池里的视图再被迟到回调改图 */
    fun clearTarget(target: ImageView) {
        target.tag = null
        clearBitmap(target)
    }

    /**
     * 异步新图从占位底色上淡入，别让缩略图一帧蹦出来；
     * 命中内存缓存直接显示（避免快速滚动或切分组时发虚），同一地址的 60 秒静默刷新也直接换。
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

    private fun enqueue(url: String, target: ImageView) {
        if (isInFailureBackoff(url, SystemClock.elapsedRealtime())) return
        val gen = inFlight.enqueue(url, WeakReference(target)) { existing, _ ->
            existing.get() === target
        } ?: return

        executor.execute {
            if (gen != inFlight.generation) return@execute
            // 排队期间用户可能已经划走：发请求前再确认一次，没有活着的等待者就放弃，
            // 免得快速连划几十个台时把早已离屏的缩略图全部下载、解码一遍再丢掉。
            if (!inFlight.claim(url, gen) { it.get()?.tag == url }) return@execute
            val bitmap = fetchAndDecode(url)
            val waiters = inFlight.complete(url, gen)
            if (gen != inFlight.generation) return@execute
            if (bitmap == null) {
                recordFailure(url, SystemClock.elapsedRealtime())
                return@execute
            }
            clearFailure(url)
            if (waiters.isEmpty()) return@execute
            synchronized(cache) {
                if (gen == inFlight.generation) {
                    cache.put(url, CachedBitmap(bitmap, SystemClock.elapsedRealtime()))
                }
            }
            mainHandler.post {
                if (gen != inFlight.generation) return@post
                for (ref in waiters) {
                    val view = ref.get() ?: continue
                    if (view.tag == url) {
                        applyBitmap(view, bitmap, animate = true)
                    }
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
     * [reset] 抬高代次并清空在途表后，旧代次的下载完成时只能移除自己这一代的记录，
     * 不会把新代次刚刚入队的同 URL 请求误删导致永久丢失缩略图。
     */
    internal class InFlightTracker<T> {
        private class Entry<T>(val gen: Int, val waiters: MutableList<T>)

        private val entries = HashMap<String, Entry<T>>()

        @Volatile
        var generation: Int = 0
            private set

        @Synchronized
        fun enqueue(
            url: String,
            waiter: T,
            sameWaiter: (T, T) -> Boolean = { a, b -> a == b },
        ): Int? {
            val gen = generation
            val existing = entries[url]
            if (existing != null && existing.gen == gen) {
                if (existing.waiters.none { sameWaiter(it, waiter) }) {
                    existing.waiters.add(waiter)
                }
                return null
            }
            entries[url] = Entry(gen, mutableListOf(waiter))
            return gen
        }

        @Synchronized
        fun claim(url: String, gen: Int, isAlive: (T) -> Boolean): Boolean {
            if (gen != generation) return false
            val entry = entries[url] ?: return false
            if (entry.gen != gen) return false
            if (entry.waiters.any(isAlive)) return true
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

    private fun fetchAndDecode(url: String): Bitmap? {
        return try {
            val bytes = Http.getBytes(url, Http.QUICK_TIMEOUT_MS, MAX_IMAGE_BYTES)
            decodeSampled(bytes)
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
