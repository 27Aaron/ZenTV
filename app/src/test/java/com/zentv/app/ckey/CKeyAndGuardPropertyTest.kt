package com.zentv.app.ckey

import android.content.Context
import com.tencent.qqlive.tvkplayer.vinfo.ckey.CKeyFacade
import com.tencent.qqlive.tvkplayer.vinfo.ckey.CKeyGuard
import com.tencent.qqlive.tvkplayer.vinfo.ckey.GuardCodec
import com.tencent.qqlive.tvkplayer.vinfo.ckey.comm.AESUtil
import com.tencent.qqlive.tvkplayer.vinfo.ckey.comm.ChallengeUtil
import com.tencent.qqlive.tvkplayer.vinfo.ckey.comm.VsReporter
import com.tencent.qqlive.tvkplayer.vinfo.ckey.comm.VsUtils
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.lang.reflect.Modifier
import java.util.Random
import java.util.zip.GZIPOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * cKey / 身份层的属性测试：
 * - GuardCodec 优化版与原始参考实现逐字节一致；
 * - BssIdentity 对齐写槽在任意对齐/非对齐偏移上绝不破坏相邻字节
 *   （修复 f34168d 与 ARM64 14401 非对齐问题）；
 * - BssIdentity /proc/self/maps 解析抗伪造路径与高位 64 位地址。
 */
class CKeyAndGuardPropertyTest {

    @Test
    fun guardCodecOptimizedMatchesReferenceByteForByte() {
        val rng = Random(0x60A2D001L)
        val hexRegex = Regex("[0-9A-F]+")
        repeat(300) {
            val ts = 1_700_000_000L + rng.nextInt(100_000_000)
            val androidId = randomAscii(rng, rng.nextInt(16))
            val key1 = randomAscii(rng, rng.nextInt(40))
            val key2 = randomAscii(rng, rng.nextInt(40))
            val challenge = randomAscii(rng, 1 + rng.nextInt(16))

            val frame = GuardCodec.buildFrame(ts, androidId, key1, key2, challenge)
            val pad = (8 - ((frame.size + 2) % 8)) % 8
            val rnd = ByteArray(pad + 3) { rng.nextInt(256).toByte() }

            val actual = GuardCodec.encodeWith(frame, pad, rnd)
            val expected = referenceEncodeWith(frame, pad, rnd)
            assertEquals(expected, actual)
            assertTrue(hexRegex.matches(actual))
            assertEquals(0, (actual.length / 2 - 4) % 8)
        }
    }

    @Test
    fun guardCodecRejectsInvalidPadAndRndSize() {
        val frame = GuardCodec.buildFrame(1_700_000_000L, "", "pkg", "pkg", "1100")
        try {
            GuardCodec.encodeWith(frame, 8, ByteArray(11))
            fail("pad=8 应被拒绝")
        } catch (_: IllegalArgumentException) {
        }
        try {
            GuardCodec.encodeWith(frame, 2, ByteArray(0))
            fail("空 rnd 应被拒绝")
        } catch (_: IllegalArgumentException) {
        }
    }

    @Test
    fun guardCodecMatchesKnownAnswersFromDeviceSamples() {
        // 两组固定向量来自同源工程的真机样本（原 App / TV App 各一组），
        // 由独立 Python 复刻产出。上面的对拍只能证明两份 Kotlin 实现一致，
        // 这里锁的是 guard 对外的字节格式本身；随机字节和样本一样全填 0xAA。
        assertEquals(
            "F64C071781E48063F936831BFF77B00F99BB0CEC1FAD31A81671BD2DAD1502D8A6CA9715646AE5C5901F1B03",
            encodeFixed(
                0x6ae18aa0L, "",
                "com.cctv.yangshipin.app.androidp", "com.cctv.yangshipin.app.androidp", "1100", 0xAA,
            ),
        )
        assertEquals(
            "22090DB4F6DDAB698AE4065111CB03DD53EDA068DAEFB5DE893F9DD8B7BC5019150AD32DE0164DCF6281FB9DEEFF1C26AD8F24AD",
            encodeFixed(
                0x6ae18a1dL, "5ab7f49ab4ca66fe",
                "com.ysp.tvangshipin.app.androidp", "com.ysp.tv", "1100", 0xAA,
            ),
        )
    }

    /** 固定随机字节的编码入口，和同源工程的 encodeFixed 同口径 */
    private fun encodeFixed(
        ts: Long,
        androidId: String,
        key1: String,
        key2: String,
        challenge: String,
        fill: Int,
    ): String {
        val frame = GuardCodec.buildFrame(ts, androidId, key1, key2, challenge)
        val pad = (8 - ((frame.size + 2) % 8)) % 8
        return GuardCodec.encodeWith(frame, pad, ByteArray(pad + 3) { fill.toByte() })
    }

    @Test
    fun bssIdentityAlignedWordReadWriteNeverCorruptsNeighbouringBytes() {
        // 形式不变量：无论偏移是否 4 字节对齐（如 ARM64 上的 14401），
        // writeSlotWords 只修改 [offset, offset + value.length] 共 len+1 字节（含 NUL），
        // 区域外的任意字节 100% 保持原值，且每次读写回调收到的地址严格 4 字节对齐。
        val rng = Random(0xB5500001L)
        repeat(500) {
            val mem = ByteArray(128) { (1 + rng.nextInt(254)).toByte() } // 非零哨兵填充
            val snapshot = mem.copyOf()
            val offset = rng.nextInt(64).toLong() // 覆盖 mod 4 == 0, 1, 2, 3
            val value = randomAscii(rng, rng.nextInt(40))

            fun readWord(alignedAddr: Long): Int {
                assertEquals("readWord 地址必须 4 字节对齐: $alignedAddr", 0L, alignedAddr and 3L)
                val i = alignedAddr.toInt()
                return (mem[i].toInt() and 0xFF) or
                    ((mem[i + 1].toInt() and 0xFF) shl 8) or
                    ((mem[i + 2].toInt() and 0xFF) shl 16) or
                    ((mem[i + 3].toInt() and 0xFF) shl 24)
            }

            fun writeWord(alignedAddr: Long, word: Int) {
                assertEquals("writeWord 地址必须 4 字节对齐: $alignedAddr", 0L, alignedAddr and 3L)
                val i = alignedAddr.toInt()
                mem[i] = (word and 0xFF).toByte()
                mem[i + 1] = ((word ushr 8) and 0xFF).toByte()
                mem[i + 2] = ((word ushr 16) and 0xFF).toByte()
                mem[i + 3] = ((word ushr 24) and 0xFF).toByte()
            }

            BssIdentity.writeSlotWords(offset, value, ::readWord, ::writeWord)
            assertTrue(BssIdentity.slotMatchesWords(offset, value, ::readWord))

            val start = offset.toInt()
            val endExclusive = start + value.length + 1
            // 验证写入内容 + NUL
            for (k in value.indices) {
                assertEquals(value[k].code, mem[start + k].toInt() and 0xFF)
            }
            assertEquals(0, mem[start + value.length].toInt() and 0xFF)
            // 验证前后全部相邻字节毫发无损
            assertArrayEquals(snapshot.copyOfRange(0, start), mem.copyOfRange(0, start))
            assertArrayEquals(snapshot.copyOfRange(endExclusive, mem.size), mem.copyOfRange(endExclusive, mem.size))

            // 改坏任意一个字符，slotMatchesWords 必须返回 false
            if (value.isNotEmpty()) {
                val flipAt = start + rng.nextInt(value.length)
                mem[flipAt] = (mem[flipAt].toInt() xor 0x01).toByte()
                assertFalse(BssIdentity.slotMatchesWords(offset, value, ::readWord))
            }
        }
    }

    @Test
    fun bssIdentityMapsParserRejectsLookalikesAndHandlesHighBitAddresses() {
        val lines = sequenceOf(
            "7a00000000-7a00010000 r--p 00000000 08:01 123 /data/local/tmp/libckeygenerator.so.bak",
            "7b00000000-7b00010000 r-xp 00010000 08:01 124 /data/app/lib/arm64/libckeygenerator.so",
            "f01234560000-f01234570000 r--p 00000000 08:01 124 /data/app/lib/arm64/libckeygenerator.so",
        )
        assertEquals(0xF01234560000L, BssIdentity.parseModuleBase(lines))
        assertNull(BssIdentity.parseModuleBase(sequenceOf("1234-5678 r--p 00000000 00:00 0 /data/libckeygenerator.so.tmp")))
    }

    @Test
    fun ckeyLoadsPrimaryDirectlyWithoutTouchingStdCxxStubWhenSystemHasIt() {
        val events = mutableListOf<String>()
        CKey.loadWithFallback(
            loadPrimary = { events += "primary" },
            loadFallback = {
                events += "stub"
                true
            },
        )
        assertEquals(listOf("primary"), events)
    }

    @Test
    fun ckeyLoadsStdCxxStubAndRetriesOnlyAfterPrimaryUnsatisfiedLinkError() {
        val events = mutableListOf<String>()
        var attempts = 0
        CKey.loadWithFallback(
            loadPrimary = {
                attempts++
                events += "primary#$attempts"
                if (attempts == 1) throw UnsatisfiedLinkError("libstdc++.so not found")
            },
            loadFallback = {
                events += "stub"
                true
            },
        )
        assertEquals(listOf("primary#1", "stub", "primary#2"), events)
    }

    @Test
    fun ckeyRethrowsOriginalErrorWhenStdCxxStubUnavailable() {
        val original = UnsatisfiedLinkError("libstdc++.so not found")
        try {
            CKey.loadWithFallback(
                loadPrimary = { throw original },
                loadFallback = { false },
            )
            fail("应抛出原始 UnsatisfiedLinkError")
        } catch (e: UnsatisfiedLinkError) {
            assertEquals(original, e)
        }
    }

    @Test
    fun vsUtilsUnzipDatasHandlesGzipZipAndRejectsMultiEntryZipBomb() {
        val payload = "hello-zentv-ckey".toByteArray(Charsets.UTF_8)
        assertNull(VsUtils.unzipDatas(null, 2))
        assertArrayEquals(payload, VsUtils.unzipDatas(payload, -1))
        assertNull(VsUtils.unzipDatas(payload, 99))

        val gzipped = ByteArrayOutputStream().apply {
            GZIPOutputStream(this).use { it.write(payload) }
        }.toByteArray()
        assertArrayEquals(payload, VsUtils.unzipDatas(gzipped, 2))

        val multiEntryOk = zipEntries("first" to ByteArray(512) { 1 }, "second" to payload)
        assertArrayEquals(payload, VsUtils.unzipDatas(multiEntryOk, 1))

        // 单条目均小于 2 MB，但多条目累计超出 2 MB：必须拦截返回 null，防 Zip 炸弹
        val chunk = ByteArray(1_200_000)
        val bomb = zipEntries("a" to chunk, "b" to chunk)
        assertNull(VsUtils.unzipDatas(bomb, 1))
    }

    @Test
    fun jniBridgesPreserveRequiredMethodModifiersAndDropCompanionClasses() {
        val initMethod = CKeyFacade::class.java.getDeclaredMethod(
            "CkeyMoudleInit",
            String::class.java,
            String::class.java,
            String::class.java,
            Context::class.java,
        )
        assertTrue(Modifier.isNative(initMethod.modifiers))
        assertFalse("CkeyMoudleInit 必须保持实例方法", Modifier.isStatic(initMethod.modifiers))

        val genCKey = CKeyFacade::class.java.getDeclaredMethod(
            "GenCKey",
            Long::class.java,
            Int::class.java,
            String::class.java,
            String::class.java,
            String::class.java,
            String::class.java,
            String::class.java,
            String::class.java,
            IntArray::class.java,
            Int::class.java,
            String::class.java,
            String::class.java,
        )
        assertTrue(Modifier.isNative(genCKey.modifiers) && Modifier.isStatic(genCKey.modifiers))

        val getVersion = CKeyFacade::class.java.getDeclaredMethod("getCKeyVersion")
        assertTrue(Modifier.isNative(getVersion.modifiers) && Modifier.isStatic(getVersion.modifiers))

        for ((name, params) in listOf(
            "sGuardInit" to arrayOf<Class<*>>(Context::class.java, String::class.java, String::class.java),
            "sRevoi" to arrayOf<Class<*>>(Context::class.java, String::class.java),
            "sVersion" to emptyArray(),
            "registerEstId" to arrayOf<Class<*>>(String::class.java, String::class.java, ByteArray::class.java, String::class.java),
        )) {
            val m = CKeyGuard::class.java.getDeclaredMethod(name, *params)
            assertTrue(Modifier.isNative(m.modifiers))
            assertFalse("$name 必须保持实例方法", Modifier.isStatic(m.modifiers))
        }

        assertTrue(Modifier.isStatic(AESUtil::class.java.getDeclaredMethod("de", String::class.java).modifiers))
        assertTrue(
            Modifier.isStatic(
                AESUtil::class.java.getDeclaredMethod("ed3", String::class.java, String::class.java, String::class.java).modifiers,
            ),
        )
        assertTrue(
            Modifier.isStatic(
                ChallengeUtil::class.java.getDeclaredMethod("VerifySign", String::class.java, String::class.java).modifiers,
            ),
        )
        assertTrue(
            Modifier.isStatic(
                VsUtils::class.java.getDeclaredMethod("unzipDatas", ByteArray::class.java, Int::class.java).modifiers,
            ),
        )
        for (methodName in listOf("reportChallenge", "reportRevoi")) {
            val m = VsReporter::class.java.getDeclaredMethod(
                methodName,
                Context::class.java,
                String::class.java,
                String::class.java,
                String::class.java,
                String::class.java,
                String::class.java,
            )
            assertTrue(Modifier.isStatic(m.modifiers))
        }

        for (cls in listOf(
            CKeyFacade::class.java,
            CKeyGuard::class.java,
            AESUtil::class.java,
            ChallengeUtil::class.java,
            VsReporter::class.java,
            VsUtils::class.java,
        )) {
            assertTrue(runCatching { Class.forName(cls.name + $$"$Companion") }.isFailure)
        }
    }

    private fun zipEntries(vararg entries: Pair<String, ByteArray>): ByteArray =
        ByteArrayOutputStream().apply {
            ZipOutputStream(this).use { zos ->
                for ((name, bytes) in entries) {
                    zos.putNextEntry(ZipEntry(name))
                    zos.write(bytes)
                    zos.closeEntry()
                }
            }
        }.toByteArray()

    // ---- 原始 GuardCodec 参考实现（用于逐字节等价验证） ----

    private fun referenceEncodeWith(frame: ByteArray, pad: Int, rnd: ByteArray): String {
        val mask = byteArrayOf(-77, -55, 83, -96, 105, 19, -83, 77)
        val hexChars = "0123456789ABCDEF"
        fun u32(v: Long) = v and 0xFFFFFFFFL
        fun beU32(b: ByteArray, off: Int): Long =
            ((b[off + 3].toLong() and 255) or
                ((b[off].toLong() and 255) shl 24) or
                ((b[off + 1].toLong() and 255) shl 16) or
                ((b[off + 2].toLong() and 255) shl 8))
        fun putBeU32(b: ByteArray, off: Int, v: Long) {
            b[off] = ((v shr 24) and 255).toByte()
            b[off + 1] = ((v shr 16) and 255).toByte()
            b[off + 2] = ((v shr 8) and 255).toByte()
            b[off + 3] = (v and 255).toByte()
        }
        fun enc(block: ByteArray): ByteArray {
            var l = u32(beU32(block, 0))
            var r = u32(beU32(block, 4))
            var sum = u32(-1640531527L)
            repeat(16) {
                l = u32(l + ((u32(16L * r + 286113473) xor u32(r + sum)) xor u32((r shr 5) + 203679698)))
                r = u32(r + ((u32(16L * l - 446030675) xor u32(sum + l)) xor u32((l shr 5) + 1762979611)))
                sum = u32(sum - 1640531527L)
            }
            return ByteArray(8).also { putBeU32(it, 0, l); putBeU32(it, 4, r) }
        }

        val head = ByteArrayOutputStream().apply {
            write((pad or (rnd[0].toInt() and 248)) and 255)
            for (i in 1 until rnd.size) write(rnd[i].toInt() and 255)
            write(frame)
        }.toByteArray()
        val padded = if (head.size % 8 == 0) head + ByteArray(8) else head + ByteArray(8 - (head.size % 8))
        var prev = ByteArray(8)
        var prev2 = ByteArray(8)
        val cipher = ByteArrayOutputStream()
        var i = 0
        while (i < padded.size) {
            val block = padded.copyOfRange(i, i + 8)
            val mixed = ByteArray(8) { k -> (block[k].toInt() xor prev[k].toInt()).toByte() }
            val e = enc(mixed)
            val out = ByteArray(8) { k -> (e[k].toInt() xor prev2[k].toInt()).toByte() }
            cipher.write(out)
            prev = out
            prev2 = mixed
            i += 8
        }
        var h = 0L
        for (b in frame) h = u32((b.toLong() and 255) + 131L * h)
        val hash = ByteArray(4).also { putBeU32(it, 0, h and 0x7FFFFFFFL) }
        val body = cipher.toByteArray() + hash
        val hex = CharArray(body.size * 2)
        for (k in body.indices) {
            val v = (body[k].toInt() xor mask[k and 7].toInt()) and 255
            hex[k * 2] = hexChars[v ushr 4]
            hex[k * 2 + 1] = hexChars[v and 15]
        }
        return String(hex)
    }

    private fun randomAscii(rng: Random, len: Int): String =
        buildString(len) { repeat(len) { append((33 + rng.nextInt(90)).toChar()) } }
}
