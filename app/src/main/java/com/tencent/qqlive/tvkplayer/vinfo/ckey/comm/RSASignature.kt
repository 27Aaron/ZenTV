package com.tencent.qqlive.tvkplayer.vinfo.ckey.comm

import android.util.Base64
import android.util.Log
import java.security.KeyFactory
import java.security.PrivateKey
import java.security.PublicKey
import java.security.Signature
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec

/**
 * 签名校验，供引擎按类名+方法名调用（`doCheck`）。
 * 类名和方法签名不能改。
 *
 * [doCheck] 是引擎直接调过来的：不管出什么错都回 false，不能把异常抛回 JNI
 * （JNI 层带着没处理的异常往下跑，整个进程会被 ART 直接 abort）。
 */
class RSASignature {

    companion object {
        private const val TAG = "RSASignature"
        const val SIGN_ALGORITHMS = "SHA1withRSA"

        @JvmStatic
        fun doCheck(str: String?, str2: String?, str3: String?, str4: String?): Boolean {
            if (str == null || str2 == null || str3 == null) return false
            return try {
                val publicKey: PublicKey =
                    KeyFactory.getInstance("RSA").generatePublic(X509EncodedKeySpec(Base64.decode(str3, 0)))
                val signature = Signature.getInstance("SHA256withRSA")
                signature.initVerify(publicKey)
                signature.update(str.toByteArray(Charsets.UTF_8))
                signature.verify(Base64.decode(str2, 0))
            } catch (t: Throwable) {
                Log.w(TAG, "doCheck failed", t)
                false
            }
        }

        @JvmStatic
        fun sign(str: String?, str2: String?, str3: String?): String? {
            if (str == null || str2 == null) return null
            return try {
                val privateKey: PrivateKey =
                    KeyFactory.getInstance("RSA").generatePrivate(PKCS8EncodedKeySpec(Base64.decode(str2, 0)))
                val signature = Signature.getInstance("SHA256withRSA")
                signature.initSign(privateKey)
                signature.update(str.toByteArray(Charsets.UTF_8))
                Base64.encodeToString(signature.sign(), 0)
            } catch (t: Throwable) {
                Log.w(TAG, "sign failed", t)
                null
            }
        }
    }
}
