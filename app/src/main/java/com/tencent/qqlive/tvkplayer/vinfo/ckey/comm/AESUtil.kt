package com.tencent.qqlive.tvkplayer.vinfo.ckey.comm

import android.util.Base64
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.DESedeKeySpec
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * JNI 按类名+方法名查找本类（`de` / `ed3`），类名和方法签名不能改。
 */
class AESUtil {

    companion object {
        @JvmStatic
        var key = "abcdefghijklmop"

        @JvmStatic
        fun en(str: String): String? = null

        @JvmStatic
        fun bytes2hex(bArr: ByteArray): String {
            val sb = StringBuilder()
            for (b in bArr) {
                var hex = Integer.toHexString(b.toInt() and 255)
                if (hex.length == 1) hex = "0$hex"
                sb.append(hex)
            }
            return sb.toString()
        }

        @JvmStatic
        fun de(str: String): String? {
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
                String(cipher.doFinal(body))
            } catch (e: Exception) {
                e.printStackTrace()
                null
            }
        }

        @JvmStatic
        @Synchronized
        fun ed3(str: String, str2: String, str3: String): ByteArray? {
            val decoded = Base64.decode(str2, 0)
            val iv = Base64.decode(str3, 0)
            val key = ByteArray(64)
            System.arraycopy(decoded, 0, key, 0, decoded.size)
            return try {
                val cipher = Cipher.getInstance("DESede/CBC/PKCS5Padding")
                cipher.init(
                    Cipher.ENCRYPT_MODE,
                    SecretKeyFactory.getInstance("DESede").generateSecret(DESedeKeySpec(key)),
                    IvParameterSpec(iv),
                )
                cipher.doFinal(str.toByteArray(Charsets.UTF_8))
            } catch (e: Exception) {
                e.printStackTrace()
                null
            }
        }
    }
}
