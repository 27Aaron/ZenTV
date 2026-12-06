package com.tencent.qqlive.tvkplayer.vinfo.ckey

import java.io.ByteArrayOutputStream
import kotlin.random.Random

/**
 * guard 编码器（纯 Kotlin 实现，不依赖 .so）。
 *
 * 引擎里的 `sGuard` 要校验 APK 签名，用不了；这里按协议用 TEA 变体实现，
 * 输出同样格式的 16 进制串。
 */
class GuardCodec {

    companion object {
        private val MASK = byteArrayOf(-77, -55, 83, -96, 105, 19, -83, 77)

        private const val HEX = "0123456789ABCDEF"

        private fun u32(v: Long): Long = v and 0xFFFFFFFFL

        /** TEA 变体：16 轮，delta = -1640531527 */
        private fun encryptWords(l0: Long, r0: Long): Pair<Long, Long> {
            var l = u32(l0)
            var r = u32(r0)
            var sum = u32(-1640531527L)
            for (i in 0 until 16) {
                val j = 16L
                l = u32(
                    l + ((u32(j * r + 286113473) xor u32(r + sum)) xor u32((r shr 5) + 203679698)),
                )
                r = u32(
                    r + ((u32(j * l - 446030675) xor u32(sum + l)) xor u32((l shr 5) + 1762979611)),
                )
                sum = u32(sum - 1640531527L)
            }
            return l to r
        }

        private fun beU32(b: ByteArray, off: Int): Long =
            ((b[off + 3].toLong() and 255) or
                ((b[off].toLong() and 255) shl 24) or
                ((b[off + 1].toLong() and 255) shl 16) or
                ((b[off + 2].toLong() and 255) shl 8))

        private fun putBeU32(b: ByteArray, off: Int, v: Long) {
            b[off] = ((v shr 24) and 255).toByte()
            b[off + 1] = ((v shr 16) and 255).toByte()
            b[off + 2] = ((v shr 8) and 255).toByte()
            b[off + 3] = (v and 255).toByte()
        }

        private fun encryptBlock(block: ByteArray): ByteArray {
            val (l, r) = encryptWords(beU32(block, 0), beU32(block, 4))
            val out = ByteArray(8)
            putBeU32(out, 0, l)
            putBeU32(out, 4, r)
            return out
        }

        /** frame 的 131 滚动散列，截 31 位 */
        private fun hash131(data: ByteArray): Long {
            var h = 0L
            for (b in data) {
                h = u32((b.toLong() and 255) + 131L * h)
            }
            return h and 0x7FFFFFFFL
        }

        private fun tail5(s: String): ByteArray {
            val bytes = s.toByteArray(Charsets.UTF_8)
            return if (bytes.size <= 5) bytes else bytes.copyOfRange(bytes.size - 5, bytes.size)
        }

        private fun buildFrame(ts: Long, androidId: String, key1: String, key2: String, challenge: String): ByteArray {
            val parts = listOf(
                tail5(androidId),
                tail5(key1),
                tail5(key2),
                challenge.toByteArray(Charsets.UTF_8),
            )
            val inner = ByteArrayOutputStreamBE().apply {
                u32(ts)
                for (p in parts) {
                    u16(p.size)
                    bytes(p)
                }
            }.toByteArray()
            return ByteArrayOutputStreamBE().apply {
                u16(inner.size)
                bytes(inner)
            }.toByteArray()
        }

        fun encode(
            ts: Long,
            androidId: String,
            key1: String,
            key2: String,
            challenge: String,
            rng: Random = Random.Default,
        ): String {
            val frame = buildFrame(ts, androidId, key1, key2, challenge)
            val pad = (8 - ((frame.size + 2) % 8)) % 8
            val rnd = ByteArray(pad + 3)
            for (i in rnd.indices) rnd[i] = rng.nextInt(256).toByte()
            return encodeWith(frame, pad, rnd)
        }

        fun encodeFixed(
            ts: Long,
            androidId: String,
            key1: String,
            key2: String,
            challenge: String,
            fill: Int,
        ): String {
            val frame = buildFrame(ts, androidId, key1, key2, challenge)
            val pad = (8 - ((frame.size + 2) % 8)) % 8
            val rnd = ByteArray(pad + 3)
            for (i in rnd.indices) rnd[i] = (fill and 255).toByte()
            return encodeWith(frame, pad, rnd)
        }

        fun encodeWith(frame: ByteArray, pad: Int, rnd: ByteArray): String {
            val head = ByteArrayOutputStreamBE().apply {
                this.byte(pad or (rnd[0].toInt() and 248))
                for (i in 1 until rnd.size) this.byte(rnd[i].toInt())
                bytes(frame)
            }.toByteArray()

            val padded = if (head.size % 8 == 0) head + ByteArray(8) else head + ByteArray(8 - (head.size % 8))

            var prev = ByteArray(8)
            var prev2 = ByteArray(8)
            val cipher = ByteArrayOutputStreamBE()
            var i = 0
            while (i < padded.size) {
                val block = padded.copyOfRange(i, i + 8)
                val mixed = ByteArray(8) { k -> (block[k].toInt() xor prev[k].toInt()).toByte() }
                val enc = encryptBlock(mixed)
                val out = ByteArray(8) { k -> (enc[k].toInt() xor prev2[k].toInt()).toByte() }
                cipher.bytes(out)
                prev = out
                prev2 = mixed
                i += 8
            }

            val hash = ByteArray(4)
            putBeU32(hash, 0, hash131(frame))
            val body = cipher.toByteArray() + hash

            val masked = ByteArray(body.size) { i -> (body[i].toInt() xor MASK[i and 7].toInt()).toByte() }
            val hex = CharArray(masked.size * 2)
            for (i in masked.indices) {
                val v = masked[i].toInt() and 255
                hex[i * 2] = HEX[v ushr 4]
                hex[i * 2 + 1] = HEX[v and 15]
            }
            return String(hex)
        }
    }

    /** 大端字节流 */
    private class ByteArrayOutputStreamBE {
        private val buf = ByteArrayOutputStream()

        fun byte(v: Int) {
            buf.write(v and 255)
        }

        fun u16(v: Int) {
            buf.write((v shr 8) and 255)
            buf.write(v and 255)
        }

        fun u32(v: Long) {
            buf.write(((v shr 24) and 255).toInt())
            buf.write(((v shr 16) and 255).toInt())
            buf.write(((v shr 8) and 255).toInt())
            buf.write((v and 255).toInt())
        }

        fun bytes(b: ByteArray) {
            buf.write(b)
        }

        fun toByteArray(): ByteArray = buf.toByteArray()
    }
}
