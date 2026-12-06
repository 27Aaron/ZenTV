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
    private var getLong: Method? = null
    private var getInt: Method? = null
    private var putInt: Method? = null
    private var is64Bit: Boolean = false

    /** Unsafe 对象；还没拿到就是 null */
    private var unsafe: Any? = null

    /** 已经写过一次。之后还对不上，就不是初始化那一下造成的 */
    private var patched = false

    private fun detect64Bit(cls: Class<*>, instance: Any): Boolean {
        if (Build.VERSION.SDK_INT >= 23) return Process.is64Bit()
        // Android 5.x 上 System.getProperty("os.arch") 反映的是内核架构，32 位进程跑在 64 位内核上会误报 64 位导致 SIGSEGV；
        // 用 Unsafe.addressSize()（直接看本进程指针宽度）最可靠
        val addrSize = runCatching { cls.getMethod("addressSize").invoke(instance) as Int }.getOrNull()
        if (addrSize == 8 || addrSize == 4) return addrSize == 8
        return (System.getProperty("os.arch") ?: "").contains("64")
    }

    private fun bssOffset(): Long = if (is64Bit) BSS_OFFSET_ARM64 else BSS_OFFSET_ARMV7

    private fun slots(): List<Pair<Long, String>> = if (is64Bit) SLOTS_ARM64 else SLOTS_ARMV7

    /** 拿到 Unsafe 和它的读写方法。返回 false 表示拿不到，下次 [apply] 会再试 */
    private fun initUnsafe(): Boolean {
        if (unsafe != null) return true
        return try {
            val cls = Class.forName("sun.misc.Unsafe")
            val field: Field = try {
                cls.getDeclaredField("theUnsafe")
            } catch (_: Throwable) {
                cls.getDeclaredField("theInstance")
            }
            field.isAccessible = true
            val instance = field.get(null) ?: return false
            val gb = runCatching { cls.getMethod("getByte", Long::class.java) }.getOrNull()
            val pb = runCatching { cls.getMethod("putByte", Long::class.java, Byte::class.java) }.getOrNull()
            val gl = runCatching { cls.getMethod("getLong", Long::class.java) }.getOrNull()
            var gi: Method? = null
            var pi: Method? = null
            if (gb == null || pb == null) {
                // Android 5.x 上 Unsafe 没有 byte 版接口，退回对齐后的 int 版
                gi = runCatching { cls.getMethod("getInt", Any::class.java, Long::class.java) }.getOrNull()
                pi = runCatching { cls.getMethod("putInt", Any::class.java, Long::class.java, Int::class.java) }.getOrNull()
                if (gi == null || pi == null) {
                    Log.e(TAG, "Unsafe 上没有可用的读写接口")
                    return false
                }
                Log.i(TAG, "Unsafe 没有 byte 接口，退回 int 版")
            }
            is64Bit = detect64Bit(cls, instance)
            getByte = gb
            putByte = pb
            getLong = gl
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
                val base = parseModuleBase(reader.lineSequence())
                if (base != null) cachedModuleBase = base
                base
            }
        } catch (t: Throwable) {
            Log.e(TAG, "读 /proc/self/maps 失败", t)
            null
        }
    }

    internal fun parseModuleBase(lines: Sequence<String>): Long? {
        for (line in lines) {
            if (line.endsWith("/libckeygenerator.so") && line.contains(" 00000000 ")) {
                return line.substringBefore('-').toULongOrNull(16)?.toLong()
            }
        }
        return null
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
            var anyPatched = false
            for ((offset, value) in slots()) {
                if (!slotMatches(bss, offset, value)) {
                    if (patched && !anyPatched) {
                        Log.w(TAG, "identity fields were rewritten by the engine, patching again")
                    }
                    writeSlot(bss + offset, value)
                    anyPatched = true
                }
            }
            if (!anyPatched) return true
            patched = true
            verify(bss)
        } catch (t: Throwable) {
            Log.e(TAG, "写身份字段失败", t)
            false
        }
    }

    private fun verify(bss: Long): Boolean = try {
        slots().all { (offset, value) -> slotMatches(bss, offset, value) }
    } catch (_: Throwable) {
        false
    }

    /** 这个位置上的字符串是不是已经是 [value]，并且后面跟着 NUL */
    private fun slotMatches(bss: Long, offset: Long, value: String): Boolean {
        val addr = bss + offset
        val gb = getByte
        if (gb != null) {
            val total = value.length + 1
            var i = 0
            val gl = getLong
            // 用 getLong 一次校验 8 字节，把每次生成 cKey 的反射调用次数从 162 次降到 ~24 次
            if (gl != null) {
                while (i + 8 <= total) {
                    val word = gl.invoke(unsafe, addr + i) as Long
                    for (k in 0 until 8) {
                        val expected = if (i + k < value.length) value[i + k].code else 0
                        if (((word ushr (k * 8)) and 0xFFL).toInt() != expected) return false
                    }
                    i += 8
                }
            }
            while (i < total) {
                val b = (gb.invoke(unsafe, addr + i) as Byte).toInt() and 0xFF
                val expected = if (i < value.length) value[i].code else 0
                if (b != expected) return false
                i++
            }
            return true
        }
        val gi = getInt ?: return false
        return slotMatchesWords(addr, value) { alignedAddr -> gi.invoke(unsafe, null, alignedAddr) as Int }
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
        writeSlotWords(
            addr = addr,
            value = value,
            readWord = { alignedAddr -> gi.invoke(unsafe, null, alignedAddr) as Int },
            writeWord = { alignedAddr, word -> pi.invoke(unsafe, null, alignedAddr, word) },
        )
    }

    /**
     * 4 字节对齐的 int 版读取校验：支持任意非对齐偏移（例如 ARM64 上的 14401），
     * 每次只访问 4 字节对齐地址，逐字节比对字符串和结尾 NUL。
     */
    internal fun slotMatchesWords(
        addr: Long,
        value: String,
        readWord: (Long) -> Int,
    ): Boolean {
        val total = value.length + 1
        var cur = addr
        var i = 0
        while (i < total) {
            val aligned = cur and -4L
            val startInWord = (cur and 3L).toInt()
            val word = readWord(aligned)
            val take = minOf(4 - startInWord, total - i)
            for (k in 0 until take) {
                val expected = if (i + k < value.length) value[i + k].code else 0
                if (readByte(word, startInWord + k) != expected) return false
            }
            cur += take
            i += take
        }
        return true
    }

    /**
     * 4 字节对齐的 int 版写槽：只改字符串和结尾 NUL 占的字节，同一 4 字节字里其余相邻字节原样保留。
     */
    internal fun writeSlotWords(
        addr: Long,
        value: String,
        readWord: (Long) -> Int,
        writeWord: (Long, Int) -> Unit,
    ) {
        val total = value.length + 1
        var cur = addr
        var i = 0
        while (i < total) {
            val aligned = cur and -4L
            val startInWord = (cur and 3L).toInt()
            var word = readWord(aligned)
            val take = minOf(4 - startInWord, total - i)
            for (k in 0 until take) {
                val b = if (i + k < value.length) value[i + k].code else 0
                word = writeByte(word, startInWord + k, b)
            }
            writeWord(aligned, word)
            cur += take
            i += take
        }
    }

    /** 小端：一个 int 里第 [index] 个字节，index 从 0 数。ARM 设备都是小端 */
    private fun readByte(word: Int, index: Int): Int = (word ushr (8 * index)) and 0xFF

    /** 把 int 里第 [index] 个字节换成 [byte]，别的不动 */
    private fun writeByte(word: Int, index: Int, byte: Int): Int =
        (word and (0xFF shl (8 * index)).inv()) or ((byte and 0xFF) shl (8 * index))
}
