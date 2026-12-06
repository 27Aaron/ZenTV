package com.tencent.qqlive.tvkplayer.vinfo.ckey.comm

import android.util.Base64
import java.security.KeyFactory
import java.security.PrivateKey
import java.security.PublicKey
import java.security.Signature
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec

/**
 * JNI 按类名+方法名查找本类（`doCheck`），类名和方法签名不能改。
 */
class RSASignature {

    companion object {
        const val SIGN_ALGORITHMS = "SHA1withRSA"

        @JvmStatic
        fun doCheck(str: String, str2: String, str3: String, str4: String): Boolean {
            return try {
                val publicKey: PublicKey =
                    KeyFactory.getInstance("RSA").generatePublic(X509EncodedKeySpec(Base64.decode(str3, 0)))
                val signature = Signature.getInstance("SHA256withRSA")
                signature.initVerify(publicKey)
                signature.update(str.toByteArray(Charsets.UTF_8))
                signature.verify(Base64.decode(str2, 0))
            } catch (e: Exception) {
                e.printStackTrace()
                false
            }
        }

        @JvmStatic
        fun sign(str: String, str2: String, str3: String): String? {
            return try {
                val privateKey: PrivateKey =
                    KeyFactory.getInstance("RSA").generatePrivate(PKCS8EncodedKeySpec(Base64.decode(str2, 0)))
                val signature = Signature.getInstance("SHA256withRSA")
                signature.initSign(privateKey)
                signature.update(str.toByteArray(Charsets.UTF_8))
                Base64.encodeToString(signature.sign(), 0)
            } catch (e: Exception) {
                e.printStackTrace()
                null
            }
        }
    }
}
