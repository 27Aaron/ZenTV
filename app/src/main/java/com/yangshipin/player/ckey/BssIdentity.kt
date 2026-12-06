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
 * cKey 引擎的身份字段。
 *
 * 引擎在初始化时把身份写进自己的一块数据区，之后每次生成 cKey 都从那里取。
 * 服务端按 cKey 里的身份校验，对不上就拒（iretcode:32）。
 * 这里用 Unsafe 把那几个位置改成服务方登记的值，跟我们自己 APK 的签名无关。
 *
 * 只在初始化之后和每次生成 cKey 之前各对一遍（见 [CKey.init] 和 [CKey.generate]）：
 * 实测引擎初始化完之后就不再动这些位置，所以不用起线程一直盯着改。
 *
 * 位置跟 .so 的版本绑定，换版本要同步更新。
 */
object BssIdentity {

    private const val TAG = "BssIdentity"

    /** 身份字段所在数据区相对加载基址的偏移，32 位和 64 位各一套 */
    private const val BSS_OFFSET_ARM64 = 380288L
    private const val BSS_OFFSET_ARMV7 = 207984L

    private const val ORIG_H1 = "1341368F"
    private const val ORIG_H2 = "C0764B5A"
    private const val ORIG_FLAGS = "1011010"

    /** Application 类名，参与 cKey 构造 */
    private const val PKG_TV = "tencent.videolite.android.application.VideoLiteApplication"

    /** 包名（引擎里存的是去掉 "com." 前缀的写法） */
    private const val PKG_ORIG = "cctv.yangshipin.app.androidp"

    /** 身份尾串，32 位和 64 位各有一份 */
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

    /** 引擎的加载基址。库加载之后不会再挪，查一次就够 */
    @Volatile
    private var cachedModuleBase: Long? = null

    // Unsafe 和下面几个读写方法只在 apply() 的锁里面读写
    private var getByte: Method? = null
    private var putByte: Method? = null
    private var getInt: Method? = null
    private var putInt: Method? = null

    /** Unsafe 对象；还没拿到就是 null */
    private var unsafe: Any? = null

    /** 已经写过一次。之后还对不上，就不是初始化那一下造成的 */
    private var patched = false

    private fun is64BitProcess(): Boolean =
        if (Build.VERSION.SDK_INT >= 23) {
            Process.is64Bit()
        } else {
            (System.getProperty("os.arch") ?: "").contains("64")
        }

    private fun bssOffset(): Long = if (is64BitProcess()) BSS_OFFSET_ARM64 else BSS_OFFSET_ARMV7

    private fun slots(): List<Pair<Long, String>> = if (is64BitProcess()) SLOTS_ARM64 else SLOTS_ARMV7

    /** 拿到 Unsafe 和它的读写方法。返回 false 表示拿不到，下次 [apply] 会再试 */
    private fun initUnsafe(): Boolean {
        if (unsafe != null) return true
        return try {
            val cls = Class.forName("sun.misc.Unsafe")
            val field: Field = try {
                cls.getDeclaredField("theUnsafe")
            } catch (t: Throwable) {
                cls.getDeclaredField("theInstance")
            }
            field.isAccessible = true
            val instance = field.get(null)
            val gb = runCatching { cls.getMethod("getByte", Long::class.java) }.getOrNull()
            val pb = runCatching { cls.getMethod("putByte", Long::class.java, Byte::class.java) }.getOrNull()
            var gi: Method? = null
            var pi: Method? = null
            if (gb == null || pb == null) {
                // Android 5.x 上 Unsafe 没有 byte 版接口，退回 int 版
                gi = runCatching { cls.getMethod("getInt", Any::class.java, Long::class.java) }.getOrNull()
                pi = runCatching { cls.getMethod("putInt", Any::class.java, Long::class.java, Int::class.java) }.getOrNull()
                if (gi == null || pi == null) {
                    Log.e(TAG, "Unsafe 上没有可用的读写接口")
                    return false
                }
                Log.i(TAG, "Unsafe 没有 byte 接口，退回 int 版")
            }
            getByte = gb
            putByte = pb
            getInt = gi
            putInt = pi
            unsafe = instance
            true
        } catch (t: Throwable) {
            Log.e(TAG, "Unsafe 初始化失败", t)
            false
        }
    }

    /** 从 /proc/self/maps 找引擎的加载基址 */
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

    /**
     * 把身份字段改成登记的值。返回 true 表示已全部就位。
     * 已经都对的时候只读不写，所以每次生成 cKey 之前调一遍也不费事。
     */
    @Synchronized
    fun apply(): Boolean {
        if (!initUnsafe()) return false
        val base = moduleBase() ?: return false
        val bss = base + bssOffset()
        return try {
            if (verify(bss)) return true
            // 刚初始化完那一次对不上是正常的：初始化按它自己读到的身份写过一遍。之后再对不上，说明引擎又动了这些位置
            if (patched) Log.w(TAG, "identity fields were rewritten by the engine, patching again")
            for ((offset, value) in slots()) {
                if (!slotMatches(bss, offset, value)) {
                    writeSlot(bss + offset, value)
                }
            }
            patched = true
            verify(bss)
        } catch (t: Throwable) {
            Log.e(TAG, "写身份字段失败", t)
            false
        }
    }

    private fun verify(bss: Long): Boolean = try {
        slots().all { (offset, value) -> slotMatches(bss, offset, value) }
    } catch (t: Throwable) {
        false
    }

    /** 这个位置上的字符串是不是已经是 [value]，并且后面跟着 NUL */
    private fun slotMatches(bss: Long, offset: Long, value: String): Boolean {
        val addr = bss + offset
        val gb = getByte
        if (gb != null) {
            for (i in value.indices) {
                val b = gb.invoke(unsafe, addr + i) as Byte
                if (b.toInt() != value[i].code) return false
            }
            // 末尾必须是 NUL，否则读到的字符串会带上后面的残留
            val term = gb.invoke(unsafe, addr + value.length) as Byte
            return term.toInt() == 0
        }
        val gi = getInt ?: return false
        for (start in 0 until value.length step 4) {
            val word = gi.invoke(unsafe, null, addr + start) as Int
            val n = minOf(4, value.length - start)
            for (i in 0 until n) {
                if (readByte(word, i) != value[start + i].code) return false
            }
            // 字符串在这一格里就结束了的话，NUL 就在它后面那个字节
            if (n < 4 && readByte(word, n) != 0) return false
        }
        // 字符串正好占满整数格：NUL 落在下一格的第一个字节
        return value.length % 4 != 0 || readByte(gi.invoke(unsafe, null, addr + value.length) as Int, 0) == 0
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
        val gi = getInt ?: throw IllegalStateException("Unsafe byte and int writers unavailable")
        // int 版一次只能动 4 个字节。只改字符串占的那几个字节和结尾的 NUL，
        // 同一格里剩下的字节保持原样：那一格多半还挨着别的字段，不能顺手清掉
        for (start in 0 until value.length step 4) {
            val n = minOf(4, value.length - start)
            var word = gi.invoke(unsafe, null, addr + start) as Int
            for (i in 0 until n) {
                word = writeByte(word, i, value[start + i].code)
            }
            if (n < 4) word = writeByte(word, n, 0)
            pi.invoke(unsafe, null, addr + start, word)
        }
        if (value.length % 4 == 0) {
            // 字符串正好占满整数格：NUL 落在下一格的第一个字节
            val word = gi.invoke(unsafe, null, addr + value.length) as Int
            pi.invoke(unsafe, null, addr + value.length, writeByte(word, 0, 0))
        }
    }

    /** 小端：一个 int 里第 [index] 个字节，index 从 0 数。ARM 设备都是小端 */
    private fun readByte(word: Int, index: Int): Int = (word ushr (8 * index)) and 0xFF

    /** 把 int 里第 [index] 个字节换成 [byte]，别的不动 */
    private fun writeByte(word: Int, index: Int, byte: Int): Int =
    (word and (0xFF shl (8 * index)).inv()) or ((byte and 0xFF) shl (8 * index))
}
