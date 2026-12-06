package com.yangshipin.player.ckey

import android.os.Build
import android.os.Process
import android.util.Log
import java.io.BufferedReader
import java.io.File
import java.io.FileInputStream
import java.io.InputStreamReader
import java.lang.reflect.Field
import java.lang.reflect.Method

/**
 * 保持 .bss 里的身份槽为服务方期望的值。
 *
 * `libckeygenerator.so` 加载时会把身份写进自己的 .bss，服务端按这个身份校验 cKey，
 * 对不上就返回 iretcode:32。这里用 Unsafe 把那几个槽改成固定值，跟我们的 APK 签名无关。
 *
 * 槽位偏移与 .so 版本绑定，换版本要同步更新。
 */
object BssIdentity {

    private const val TAG = "BssIdentity"

    private const val BSS_OFFSET_ARM64 = 380288L
    private const val BSS_OFFSET_ARMV7 = 207984L

    private const val ORIG_H1 = "1341368F"
    private const val ORIG_H2 = "C0764B5A"
    private const val ORIG_FLAGS = "1011010"

    /** Application 类名，native 会读它，参与 cKey 构造 */
    private const val PKG_TV = "tencent.videolite.android.application.VideoLiteApplication"

    /** 包名（native 里存的是去掉 "com." 前缀的写法） */
    private const val PKG_ORIG = "cctv.yangshipin.app.androidp"

    /** 身份尾串，32 位和 64 位 .so 各有一份 */
    private const val TAIL64 = "A7C9F7F11807FAC9FD0AB03599AF01B"
    private const val TAIL32 = "7A7C9F7F11807FAC9FD0AB03599AF01B"

    private val SLOTS_ARM64 = listOf(
        2304L to ORIG_H1,
        6400L to ORIG_H1,
        12040L to ORIG_H2,
        12296L to ORIG_H2,
        12808L to ORIG_FLAGS,
        12556L to PKG_TV,
        10756L to PKG_ORIG,
        14401L to TAIL64,
    )

    private val SLOTS_ARMV7 = listOf(
        2816L to ORIG_H1,
        6912L to ORIG_H1,
        12552L to ORIG_H2,
        12808L to ORIG_H2,
        13320L to ORIG_FLAGS,
        13068L to PKG_TV,
        11268L to PKG_ORIG,
        14372L to TAIL32,
    )

    @Volatile
    private var cachedModuleBase: Long? = null

    @Volatile
    private var getByte: Method? = null

    @Volatile
    private var putByte: Method? = null

    @Volatile
    private var getInt: Method? = null

    @Volatile
    private var putInt: Method? = null

    @Volatile
    private var ready = false

    @Volatile
    private var unsafe: Any? = null

    private var watchdog: Thread? = null

    private fun is64BitProcess(): Boolean =
        if (Build.VERSION.SDK_INT >= 23) {
            Process.is64Bit()
        } else {
            (System.getProperty("os.arch") ?: "").contains("64")
        }

    private fun bssOffset(): Long = if (is64BitProcess()) BSS_OFFSET_ARM64 else BSS_OFFSET_ARMV7

    private fun slots(): List<Pair<Long, String>> = if (is64BitProcess()) SLOTS_ARM64 else SLOTS_ARMV7

    private fun initUnsafe(): Boolean {
        if (ready) return unsafe != null
        ready = true
        return try {
            val cls = Class.forName("sun.misc.Unsafe")
            val field: Field = try {
                cls.getDeclaredField("theUnsafe")
            } catch (t: Throwable) {
                cls.getDeclaredField("theInstance")
            }
            field.isAccessible = true
            unsafe = field.get(null)
            putByte = runCatching { cls.getMethod("putByte", Long::class.java, Byte::class.java) }.getOrNull()
            getByte = runCatching { cls.getMethod("getByte", Long::class.java) }.getOrNull()
            if (putByte == null || getByte == null) {
                // Android 5.x 上 Unsafe 没有 byte 版接口，退回 int 版
                putInt = runCatching {
                    cls.getMethod("putInt", Any::class.java, Long::class.java, Int::class.java)
                }.getOrNull()
                getInt = runCatching { cls.getMethod("getInt", Any::class.java, Long::class.java) }.getOrNull()
                Log.i(TAG, "Android 5.x Unsafe int fallback enabled")
            }
            true
        } catch (t: Throwable) {
            Log.e(TAG, "Unsafe 初始化失败", t)
            false
        }
    }

    /** 从 /proc/self/maps 找 libckeygenerator.so 的加载基址 */
    private fun moduleBase(): Long? {
        cachedModuleBase?.let { return it }
        return try {
            BufferedReader(InputStreamReader(FileInputStream(File("/proc/self/maps")))).use { reader ->
                var line: String? = null
                while (reader.readLine().also { line = it } != null) {
                    val l = line!!
                    if (l.contains("libckeygenerator.so") && l.contains(" 00000000 ")) break
                }
                val base = line?.substringBefore('-')?.toLongOrNull(16)
                if (base != null) cachedModuleBase = base
                base
            }
        } catch (t: Throwable) {
            Log.e(TAG, "读 /proc/self/maps 失败", t)
            null
        }
    }

    /** 把身份槽改成固定值；返回 true 表示已全部就位 */
    @Synchronized
    fun apply(): Boolean {
        if (unsafe == null && !initUnsafe()) return false
        val base = moduleBase() ?: return false
        val bss = base + bssOffset()
        return try {
            if (verify(bss)) return true
            for ((offset, value) in slots()) {
                if (!slotMatches(bss, offset, value)) {
                    writeSlot(bss + offset, value)
                }
            }
            verify(bss)
        } catch (t: Throwable) {
            Log.e(TAG, "写 .bss 身份槽失败", t)
            false
        }
    }

    private fun verify(bss: Long): Boolean = try {
        slots().all { (offset, value) -> slotMatches(bss, offset, value) }
    } catch (t: Throwable) {
        false
    }

    private fun slotMatches(bss: Long, offset: Long, value: String): Boolean {
        val addr = bss + offset
        val gb = getByte
        if (gb != null) {
            for (i in value.indices) {
                val b = gb.invoke(unsafe, addr + i) as Byte
                if (b.toInt() != value[i].code) return false
            }
            // 槽尾必须是 NUL，否则 native 读到的字符串会带上后面的残留
            val term = gb.invoke(unsafe, addr + value.length) as Byte
            return term.toInt() == 0
        }
        val gi = getInt ?: return false
        for (start in chunkStarts(value)) {
            val v = gi.invoke(unsafe, null, addr + start) as Int
            if (v != packChunk(value, start)) return false
        }
        return true
    }

    private fun writeSlot(addr: Long, value: String) {
        val pb = putByte
        if (pb != null) {
            for (i in value.indices) {
                pb.invoke(unsafe, addr + i, value[i].code.toByte())
            }
            pb.invoke(unsafe, addr + value.length, 0.toByte())
            return
        }
        val pi = putInt ?: throw IllegalStateException("Unsafe byte and int writers unavailable")
        for (start in chunkStarts(value)) {
            pi.invoke(unsafe, null, addr + start, packChunk(value, start))
        }
    }

    private fun chunkStarts(value: String): List<Int> {
        val starts = (value.indices step 4).toMutableList()
        if (value.length % 4 == 0) starts.add(value.length)
        return starts
    }

    private fun packChunk(value: String, start: Int): Int {
        var packed = 0
        if (java.nio.ByteOrder.nativeOrder() == java.nio.ByteOrder.LITTLE_ENDIAN) {
            for (i in 0 until 4) {
                val c = value.getOrNull(start + i)?.code ?: 0
                packed = packed or (c shl (i * 8))
            }
        } else {
            for (i in 0 until 4) {
                val c = value.getOrNull(start + i)?.code ?: 0
                packed = (packed shl 8) or c
            }
        }
        return packed
    }

    /**
     * .so 运行中会写回自己的身份值，所以要持续打补丁。
     */
    @Synchronized
    fun startWatchdog() {
        if (watchdog != null) return
        val thread = Thread({
            while (!Thread.currentThread().isInterrupted) {
                try {
                    apply()
                } catch (t: Throwable) {
                    // 忽略，轮询而已
                }
                try {
                    Thread.sleep(60)
                } catch (e: InterruptedException) {
                    return@Thread
                }
            }
        }, "bss-identity-watchdog")
        thread.isDaemon = true
        thread.start()
        watchdog = thread
    }
}
