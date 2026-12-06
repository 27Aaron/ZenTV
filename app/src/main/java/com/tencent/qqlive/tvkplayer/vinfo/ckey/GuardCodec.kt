package com.tencent.qqlive.tvkplayer.vinfo.ckey

import kotlin.random.Random

/**
 * guard 编码器（纯 Kotlin 实现，不依赖 .so）。
 *
 * 引擎里的 `sGuard` 要校验 APK 签名，用不了；这里按协议用 TEA 变体实现，
 * 输出同样格式的 16 进制串。全程用原语数组就地运算，零装箱分配。
 */
class GuardCodec {

    companion object {
        private val MASK = byteArrayOf(-77, -55, 83, -96, 105, 19, -83, 77)
        private const val HEX = "0123456789ABCDEF"

        private const val DELTA = -1640531527 // 0x9E3779B9
        private const val K0 = 286113473
        private const val K1 = 203679698
        private const val K2 = -446030675
        private const val K3 = 1762979611

        private fun beInt(b: ByteArray, off: Int): Int =
            ((b[off].toInt() and 0xFF) shl 24) or
                ((b[off + 1].toInt() and 0xFF) shl 16) or
                ((b[off + 2].toInt() and 0xFF) shl 8) or
                (b[off + 3].toInt() and 0xFF)

        private fun putBeInt(b: ByteArray, off: Int, v: Int) {
            b[off] = (v ushr 24).toByte()
            b[off + 1] = (v ushr 16).toByte()
            b[off + 2] = (v ushr 8).toByte()
            b[off + 3] = v.toByte()
        }

        private fun putBeU16(b: ByteArray, off: Int, v: Int) {
            require(v in 0..0xFFFF) { "u16 overflow: $v" }
            b[off] = (v ushr 8).toByte()
            b[off + 1] = v.toByte()
        }

        /** frame 的 131 滚动散列，截 31 位 */
        private fun hash131(data: ByteArray): Int {
            var h = 0
            for (b in data) {
                h = (b.toInt() and 0xFF) + 131 * h
            }
            return h and 0x7FFFFFFF
        }

        private fun tail5(s: String): ByteArray {
            val bytes = s.toByteArray(Charsets.UTF_8)
            return if (bytes.size <= 5) bytes else bytes.copyOfRange(bytes.size - 5, bytes.size)
        }

        internal fun buildFrame(
            ts: Long,
            androidId: String,
            key1: String,
            key2: String,
            challenge: String,
        ): ByteArray {
            val p0 = tail5(androidId)
            val p1 = tail5(key1)
            val p2 = tail5(key2)
            val p3 = challenge.toByteArray(Charsets.UTF_8)
            val innerSize = 4 + (2 + p0.size) + (2 + p1.size) + (2 + p2.size) + (2 + p3.size)
            val frame = ByteArray(2 + innerSize)
            putBeU16(frame, 0, innerSize)
            putBeInt(frame, 2, ts.toInt())
            var off = 6
            for (p in arrayOf(p0, p1, p2, p3)) {
                putBeU16(frame, off, p.size)
                System.arraycopy(p, 0, frame, off + 2, p.size)
                off += 2 + p.size
            }
            return frame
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
            rng.nextBytes(rnd)
            return encodeWith(frame, pad, rnd)
        }

        internal fun encodeWith(frame: ByteArray, pad: Int, rnd: ByteArray): String {
            require(pad in 0..7) { "pad out of range: $pad" }
            require(rnd.size == pad + 3) { "rnd size ${rnd.size} != ${pad + 3}" }

            val headSize = rnd.size + frame.size
            val tailZeros = 8 - (headSize % 8) // 1..8，与原协议一致
            val cipherLen = headSize + tailZeros
            // 一次性分配：密文区 + 4 字节 hash，原地加密 + 异或掩码
            val body = ByteArray(cipherLen + 4)
            body[0] = (pad or (rnd[0].toInt() and 0xF8)).toByte()
            System.arraycopy(rnd, 1, body, 1, rnd.size - 1)
            System.arraycopy(frame, 0, body, rnd.size, frame.size)

            var prevL = 0
            var prevR = 0
            var prevMixedL = 0
            var prevMixedR = 0
            var pos = 0
            while (pos < cipherLen) {
                val mixedL = beInt(body, pos) xor prevL
                val mixedR = beInt(body, pos + 4) xor prevR
                // TEA 变体：16 轮，32 位无符号等价原语运算
                var l = mixedL
                var r = mixedR
                var sum = DELTA
                repeat(16) {
                    l += (((r shl 4) + K0) xor (r + sum)) xor ((r ushr 5) + K1)
                    r += (((l shl 4) + K2) xor (sum + l)) xor ((l ushr 5) + K3)
                    sum += DELTA
                }
                val outL = l xor prevMixedL
                val outR = r xor prevMixedR
                putBeInt(body, pos, outL)
                putBeInt(body, pos + 4, outR)
                prevL = outL
                prevR = outR
                prevMixedL = mixedL
                prevMixedR = mixedR
                pos += 8
            }

            putBeInt(body, cipherLen, hash131(frame))

            val hex = CharArray(body.size * 2)
            for (i in body.indices) {
                val v = (body[i].toInt() xor MASK[i and 7].toInt()) and 0xFF
                hex[i * 2] = HEX[v ushr 4]
                hex[i * 2 + 1] = HEX[v and 15]
            }
            return String(hex)
        }
    }
}
