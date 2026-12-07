package com.zentv.app.data

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.util.LruCache
import android.widget.ImageView
import java.lang.ref.WeakReference
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * 选台侧边栏节目快照的轻量加载器（零三方依赖，专为老旧电视盒子控内存）：
 * - 固定上限的内存 LRU（按解码后的字节数算，最多 3 MB；RGB_565 + 降采样到 320×180 内）；
 * - 实时截图 URL 不变但内容会随播出更新：命中缓存立即展示不闪烁，超过 60 秒后台静默刷新；
 * - 相同 URL 并发去重，ImageView 复用时通过 tag 比对丢弃迟到回调。
 */
object SnapshotLoader {

    private const val TAG = "YspSnapshot"
    private const val MAX_CACHE_KB = 3 * 1024
    private const val CACHE_TTL_MS = 60_000L
    private const val MAX_IMAGE_BYTES = 512 * 1024
    private const val MAX_DECODE_WIDTH = 320
    private const val MAX_DECODE_HEIGHT = 180

    private class CachedBitmap(val bitmap: Bitmap, val fetchedAtMs: Long)

    private val mainHandler = Handler(Looper.getMainLooper())

    private val cache = object : LruCache<String, CachedBitmap>(MAX_CACHE_KB) {
        override fun sizeOf(key: String, value: CachedBitmap): Int =
            (value.bitmap.allocationByteCount / 1024).coerceAtLeast(1)
    }

    /** 正在拉取中的 URL 与代次（弱引用等待者，避免持有已销毁页面，也防止旧代次完成时误删新代次） */
    private val inFlight = InFlightTracker<WeakReference<ImageView>>()

    private val executor = ThreadPoolExecutor(
        2,
        2,
        15L,
        TimeUnit.SECONDS,
        LinkedBlockingQueue(),
    ) { r ->
        Thread(r, "ysp-thumb").apply { isDaemon = true }
    }.apply { allowCoreThreadTimeOut(true) }

    /**
     * 退到后台或者系统内存吃紧时把缓存和排队任务一起放掉。
     * 正在跑的最多两个任务会在完成时发现代次变了，不再误删新一代在途记录，也不再回填缓存。
     * 只能在主线程调用（会清 ImageView 之外的状态，本身线程安全）。
     */
    fun trim() {
        inFlight.reset()
        executor.queue.clear()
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
            target.setImageDrawable(null)
            return
        }
        val prevTag = target.tag as? String
        target.tag = url

        val cached = synchronized(cache) { cache.get(url) }
        val now = SystemClock.elapsedRealtime()
        if (cached != null) {
            target.setImageBitmap(cached.bitmap)
            if (now - cached.fetchedAtMs < CACHE_TTL_MS) return
            // 缓存已过期：先留着旧图不闪烁，后台静默拉一张新的
            enqueue(url, target)
            return
        }

        if (prevTag != url) {
            target.setImageDrawable(null)
        }
        enqueue(url, target)
    }

    /** 释放引用、避免复用池里的视图再被迟到回调改图 */
    fun clearTarget(target: ImageView) {
        target.tag = null
        target.setImageDrawable(null)
    }

    private fun enqueue(url: String, target: ImageView) {
        val gen = inFlight.enqueue(url, WeakReference(target)) ?: return

        executor.execute {
            if (gen != inFlight.generation) return@execute
            // 排队期间用户可能已经划走：真正发请求前再确认一次，没有活着的等待者就直接放弃，
            // 免得快速连划几十个台时把早已离屏的缩略图全部下载、解码一遍再丢掉。
            if (!inFlight.claim(url, gen) { it.get()?.tag == url }) return@execute
            val bitmap = fetchAndDecode(url)
            val waiters = inFlight.complete(url, gen)
            if (bitmap == null || gen != inFlight.generation || waiters.isEmpty()) return@execute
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
                        view.setImageBitmap(bitmap)
                    }
                }
            }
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
        fun enqueue(url: String, waiter: T): Int? {
            val gen = generation
            val existing = entries[url]
            if (existing != null && existing.gen == gen) {
                existing.waiters.add(waiter)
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
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        val opts = BitmapFactory.Options().apply {
            inSampleSize = computeSampleSize(bounds.outWidth, bounds.outHeight, MAX_DECODE_WIDTH, MAX_DECODE_HEIGHT)
            inPreferredConfig = Bitmap.Config.RGB_565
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
