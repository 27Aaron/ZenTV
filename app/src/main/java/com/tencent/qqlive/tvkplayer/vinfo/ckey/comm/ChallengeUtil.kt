package com.tencent.qqlive.tvkplayer.vinfo.ckey.comm

/**
 * 挑战值校验，供引擎按类名+方法名调用（`VerifySign`）。
 * 类名和方法签名不能改。
 */
class ChallengeUtil {

    companion object {
        @Suppress("ConstPropertyName")
        const val strPubKey =
            "MIIBIjANBgkqhkiG9w0BAQEFAAOCAQ8AMIIBCgKCAQEAk/Zho/8IYbmExWCk/0PZbKMAgUd6eLwYMlNfEd8HJZQc6+mNZ9bccm1D8I5wsWK3ffsH5w7fGM1juST55RRfa5ALwnBI/C0YR8D11dxZoVyMNmewc/f+FJH8S4OXeU6cUBiG2avLOl1tNQgFPoV5eNMkagVNxDlCCujXZVM9ju0sCrlxcdQEM+j9Sh/e2RhK3wnYyd5RQsz0nCCrR9PrxiElOmkc7rF2MyHuCFxI41R2vncBlo/y08Czcp2xxiHeNQGuLrwVNS26PINR/JBYqInvceOhdVZ56igR4j7j/m76WcBSbNUdx+ZXtZ2yPiRPnbaGCdOdZoLUGaciV0vASQIDAQAB"

        @JvmStatic
        @Suppress("FunctionName")
        fun VerifySign(str: String?, str2: String?): Boolean =
            RSASignature.doCheck(str, str2, strPubKey, "UTF-8")
    }
}
