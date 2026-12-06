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

        @JvmStatic
        var key = "abcdefghijklmop"

        @JvmStatic
        fun de(str: String?): String? {
            if (str == null) return null
            return try {
                val decoded = Base64.decode(str, 0)
                if (decoded.size < 16) return null
                val ivSpec = IvParameterSpec(decoded, 0, 16)
                val digest = MessageDigest.getInstance("SHA-256").digest(key.toByteArray())
                val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
                cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(digest, 0, 16, "AES"), ivSpec)
                String(cipher.doFinal(decoded, 16, decoded.size - 16), Charsets.UTF_8)
            } catch (t: Throwable) {
                Log.w(TAG, "de failed", t)
                null
            }
        }

        @JvmStatic
        fun ed3(str: String?, str2: String?, str3: String?): ByteArray? {
            if (str == null || str2 == null || str3 == null) return null
            return try {
                val decoded = Base64.decode(str2, 0)
                if (decoded.size > 64) return null
                val iv = Base64.decode(str3, 0)
                val keyBuf = ByteArray(64)
                System.arraycopy(decoded, 0, keyBuf, 0, decoded.size)
                val cipher = Cipher.getInstance("DESede/CBC/PKCS5Padding")
                cipher.init(
                    Cipher.ENCRYPT_MODE,
                    SecretKeyFactory.getInstance("DESede").generateSecret(DESedeKeySpec(keyBuf)),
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
