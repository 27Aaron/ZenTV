package com.tencent.qqlive.tvkplayer.vinfo.ckey.comm

import android.util.Base64
import android.util.Log
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.DESedeKeySpec
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * 加解密工具，供引擎按类名+方法名调用（`de` / `ed3`）。
 * 类名和方法签名不能改。
 *
 * 引擎可能传空指针过来，这时不能抛异常
 * （JNI 层带着没处理的异常往下跑，整个进程会被 ART 直接 abort），所以参数按可空处理，出错一律回 null。
 */
class AESUtil {

    companion object {
        private const val TAG = "AESUtil"
        private const val HEX = "0123456789abcdef"

        @JvmStatic
        var key = "abcdefghijklmop"

        @JvmStatic
        fun en(str: String): String? = null

        @JvmStatic
        fun bytes2hex(bArr: ByteArray?): String {
            if (bArr == null) return ""
            val sb = StringBuilder(bArr.size * 2)
            for (b in bArr) {
                val v = b.toInt() and 255
                sb.append(HEX[v ushr 4]).append(HEX[v and 15])
            }
            return sb.toString()
        }

        @JvmStatic
        fun de(str: String?): String? {
            if (str == null) return null
            return try {
                val decoded = Base64.decode(str, 0)
                val iv = ByteArray(16)
                System.arraycopy(decoded, 0, iv, 0, 16)
                val ivSpec = IvParameterSpec(iv)
                val len = decoded.size - 16
                val body = ByteArray(len)
                System.arraycopy(decoded, 16, body, 0, len)
                val keyBytes = ByteArray(16)
                val digest = MessageDigest.getInstance("SHA-256")
                digest.update(key.toByteArray())
                System.arraycopy(digest.digest(), 0, keyBytes, 0, 16)
                val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
                cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(keyBytes, "AES"), ivSpec)
                String(cipher.doFinal(body), Charsets.UTF_8)
            } catch (t: Throwable) {
                Log.w(TAG, "de failed", t)
                null
            }
        }

        @JvmStatic
        @Synchronized
        fun ed3(str: String?, str2: String?, str3: String?): ByteArray? {
            if (str == null || str2 == null || str3 == null) return null
            return try {
                val decoded = Base64.decode(str2, 0)
                val iv = Base64.decode(str3, 0)
                val key = ByteArray(64)
                System.arraycopy(decoded, 0, key, 0, decoded.size)
                val cipher = Cipher.getInstance("DESede/CBC/PKCS5Padding")
                cipher.init(
                    Cipher.ENCRYPT_MODE,
                    SecretKeyFactory.getInstance("DESede").generateSecret(DESedeKeySpec(key)),
                    IvParameterSpec(iv),
                )
                cipher.doFinal(str.toByteArray(Charsets.UTF_8))
            } catch (t: Throwable) {
                Log.w(TAG, "ed3 failed", t)
                null
            }
        }
    }
}
