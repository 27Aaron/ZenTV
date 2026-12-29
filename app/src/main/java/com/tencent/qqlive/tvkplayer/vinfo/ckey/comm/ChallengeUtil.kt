package com.tencent.qqlive.tvkplayer.vinfo.ckey.comm

import android.util.Base64
import android.util.Log
import java.security.KeyFactory
import java.security.Signature
import java.security.spec.X509EncodedKeySpec

/**
 * 挑战值校验，供引擎按类名+方法名调用（`VerifySign`）。类名和方法签名不能改。
 *
 * 不管出什么错都回 false，不能把异常抛回 JNI，否则 ART 会直接 abort。
 */
object ChallengeUtil {

    private const val TAG = "ChallengeUtil"

    private const val PUB_KEY =
        "MIIBIjANBgkqhkiG9w0BAQEFAAOCAQ8AMIIBCgKCAQEAk/Zho/8IYbmExWCk/0PZbKMAgUd6eLwYMlNfEd8HJZQc6+mNZ9bccm1D8I5wsWK3ffsH5w7fGM1juST55RRfa5ALwnBI/C0YR8D11dxZoVyMNmewc/f+FJH8S4OXeU6cUBiG2avLOl1tNQgFPoV5eNMkagVNxDlCCujXZVM9ju0sCrlxcdQEM+j9Sh/e2RhK3wnYyd5RQsz0nCCrR9PrxiElOmkc7rF2MyHuCFxI41R2vncBlo/y08Czcp2xxiHeNQGuLrwVNS26PINR/JBYqInvceOhdVZ56igR4j7j/m76WcBSbNUdx+ZXtZ2yPiRPnbaGCdOdZoLUGaciV0vASQIDAQAB"

    @JvmStatic
    @Suppress("FunctionName")
    fun VerifySign(str: String?, str2: String?): Boolean {
        if (str == null || str2 == null) return false
        return try {
            val publicKey = KeyFactory.getInstance("RSA")
                .generatePublic(X509EncodedKeySpec(Base64.decode(PUB_KEY, 0)))
            val signature = Signature.getInstance("SHA256withRSA")
            signature.initVerify(publicKey)
            signature.update(str.toByteArray(Charsets.UTF_8))
            signature.verify(Base64.decode(str2, 0))
        } catch (t: Throwable) {
            Log.w(TAG, "VerifySign failed", t)
            false
        }
    }
}
