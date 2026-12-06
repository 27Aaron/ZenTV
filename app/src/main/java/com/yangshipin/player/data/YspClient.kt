package com.yangshipin.player.data

import android.os.SystemClock
import android.util.Log
import com.yangshipin.player.ckey.CKey
import org.json.JSONObject
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CancellationException

/**
 * 直播取流（DLNA 通道）：请求 `liveinfo.ysp.cctv.cn`，
 * 拿一条普通 TS 的 m3u8，ExoPlayer 直接解。
 */
class YspClient {

    data class PlayInfo(
        val url: String,
        val defn: String,
        val definitions: List<Definition>,
    )

    /**
     * 服务端下发的画质档位。
     *
     * @param fn 取流参数 defn 的取值
     * @param name 显示名，服务端下发的那句话
     * @param id 该档位的流 id
     * @param acode 音轨编码，16 是 AVS Audio Vivid 3A
     */
    data class Definition(
        val fn: String,
        val name: String,
        val id: Long,
        val acode: Int,
    )

    /**
     * 取流：对时 → cKey → liveinfo → m3u8 地址。
     *
     * [isStale] 返回 true 说明这次取流已经被更新的换台顶掉，
     * 在每个耗步骤之前都及时停下，不再白占网络或 JNI。
     */
    fun resolve(channel: Channel, defn: String, isStale: () -> Boolean = { false }): PlayInfo {
        if (isStale()) throw CancellationException("superseded")
        val ts = serverTime()
        if (isStale()) throw CancellationException("superseded")
        val normalized = normalizeDefn(defn)
        val ckey = CKey.generate(ts, channel.cnlid, CKey.DLNA_FLAGS)
        if (ckey.length < MIN_CKEY_LENGTH) {
            throw IllegalStateException("cKey 生成失败（长度 ${ckey.length}）")
        }
        if (ckey.length != EXPECTED_CKEY_LENGTH) {
            Log.w(TAG, "cKey length=${ckey.length}, expected $EXPECTED_CKEY_LENGTH")
        }
        if (isStale()) throw CancellationException("superseded")

        val flowId = UUID.randomUUID().toString() + System.nanoTime() + "_" + CKey.PLATFORM
        val url = buildUrl(channel, normalized, ts, ckey, flowId)
        Log.d(TAG, "request ch=${channel.name} defn=$normalized cKey=${ckey.length}")

        val obj = JSONObject(Http.get(url))
        val iretcode = obj.optInt("iretcode", -1)
        val errinfo = obj.optNonNullString("errinfo")
        var playurl = obj.optNonNullString("playurl").trim()
        val isHttpUrl = playurl.startsWith("http://") || playurl.startsWith("https://")
        if (iretcode != 0 || !isHttpUrl) {
            throw IllegalStateException("iretcode=$iretcode ${errinfo.ifBlank { "liveinfo 无播放地址" }}")
        }

        // 服务端在 chanll.code 里给一个挑战值，native 换算成 revoi；拿不到也不耽误播放
        val chanllRaw = obj.optNonNullString("chanll")
        val code = if (chanllRaw.isBlank()) {
            ""
        } else {
            runCatching { JSONObject(chanllRaw).optNonNullString("code") }.getOrDefault("")
        }
        if (code.isNotBlank()) {
            val revoi = CKey.revoi(code)
            Log.d(TAG, "revoi codeLen=${code.length} revoiLen=${revoi.length}")
            if (revoi.length >= MIN_REVOI_LENGTH) {
                playurl = appendRevoi(playurl, revoi)
            }
        }
        val actualDefn = obj.optNonNullString("defn").trim()
            .takeIf { DEFN_OK.matches(it.lowercase(Locale.US)) }
            ?.lowercase(Locale.US)
            ?: normalized
        val definitions = parseDefinitions(obj)
        // 地址的 query 里带着本次取流的凭证，日志只留域名和路径
        Log.d(
            TAG,
            "resolve ch=${channel.name} defn=$actualDefn " +
                "url=${playurl.substringBefore('?')} (${playurl.length} chars)",
        )
        return PlayInfo(playurl, actualDefn, definitions)
    }

    companion object {
        private const val TAG = "YspTv"
        private const val BASE = "https://liveinfo.ysp.cctv.cn/?"
        private const val CHECKTIME = "https://playvv.ysp.cctv.cn/checktime?otype=ojson&guid=%s&randnum=%s"

        /** 默认画质：1080P（蓝光），画质清单里最好的一档 */
        const val DEFAULT_DEFN = "fhd"

        private const val DLNA_APP_VERSION = "305080"
        private const val DLNA_MANUFACTURER = "Phicomm"
        private const val DLNA_MODEL_NAME = "p230"
        private const val DLNA_MODEL_NUMBER = "v1"
        private const val DLNA_PAGE_ID = "page_tv_500102"
        private const val DLNA_REFER_PAGE_ID = "page_tv_channels"
        private const val DLNA_SPVCODE =
            "MSgzMDoyMTYwLDYwOjIxNjAsOTA6MjE2MCwxMjA6MjE2MHwzMDoyMTYwLDYwOjIxNjAsOTA6MjE2MCwxMjA6MjE2MCk%3D%0A"
        private const val DLNA_UDN = "uuid:d6a99ccb-d6dd-8e1d-0000-000049ba23c5_cctv"

        /** estid 注册失败时的兜底值 */
        private const val ESTID =
            "zg+Ym3rNTnD6DWvhotvhotA5HWm3HtShIhHiHWHhDVeVyxYbTsD6Htm5Itmeot1iHai="

        /**
         * 正常的 cKey 长度，服务端按这个长度判断身份对不对得上。
         * 长度不对说明引擎拿到的身份字段有问题，服务端多半会拒（CDN 403），所以先告个警。
         */
        private const val EXPECTED_CKEY_LENGTH = 682

        /** 短到这个程度以下，引擎就没有生成出能用的 cKey */
        private const val MIN_CKEY_LENGTH = 400

        /** 换台请求里的 revoi 至少要有这么长才值得带上 */
        private const val MIN_REVOI_LENGTH = 32

        /** 一次对时管多久；期间靠单调时钟外推，不用每次换台都请求 checktime */
        private const val CALIBRATION_VALID_MS = 10 * 60_000L

        /** 对时失败后的退避，避免 checktime 不可达时每次换台都卡在锁上干等 5 秒 */
        private const val CHECKTIME_BACKOFF_MS = 30_000L

        /** 合理的秒级时间戳区间（2001 ~ 2100），拦住误发成毫秒或 0 的异常值 */
        internal const val MIN_SERVER_TIME_SEC = 1_000_000_000L
        internal const val MAX_SERVER_TIME_SEC = 4_102_444_800L

        /** defn 只认小写字母、数字、下划线 */
        private val DEFN_OK = Regex("[a-z0-9_]{1,16}")

        /** estid 由引擎写进文件，拼进 query 之前确认里面没有能截断地址的字符 */
        private val ESTID_OK = Regex("[A-Za-z0-9+=/%]{1,512}")

        /** 最近一次对时：那一刻的服务器时间，和同一时刻的单调时钟读数 */
        private class Calibration(val serverSec: Long, val elapsedMs: Long)

        @Volatile
        private var calibration: Calibration? = null

        private var checktimeFailedAtMs: Long = -1L

        internal fun isValidServerTime(t: Long): Boolean =
            t in MIN_SERVER_TIME_SEC..MAX_SERVER_TIME_SEC

        /**
         * 服务器时间（秒），给节目单对齐用；没对过时就是本地时间。
         *
         * 用单调时钟外推而不是「本地时间 + 偏移」：老盒子开机时系统时间常是错的，
         * 等校时服务把它校正之后，偏移就全错了，单调时钟不受影响。
         */
        fun serverNowSec(): Long {
            val known = calibration
            return if (known == null) {
                System.currentTimeMillis() / 1000
            } else {
                known.serverSec + (SystemClock.elapsedRealtime() - known.elapsedMs) / 1000
            }
        }

        /**
         * 校准服务器时间。取流用的 fntick 必须跟服务器对齐。
         * 最近对过就直接外推，不重复请求；取不到就沿用上一次的结果并短暂退避。
         */
        @Synchronized
        fun serverTime(): Long {
            val nowMs = SystemClock.elapsedRealtime()
            val known = calibration
            if (known != null && nowMs - known.elapsedMs < CALIBRATION_VALID_MS) {
                return serverNowSec()
            }
            if (checktimeFailedAtMs >= 0L && nowMs - checktimeFailedAtMs < CHECKTIME_BACKOFF_MS) {
                return serverNowSec()
            }
            return try {
                val body = Http.get(
                    CHECKTIME.format(CKey.guid, Math.random().toString()),
                    Http.QUICK_TIMEOUT_MS,
                )
                val t = JSONObject(body).optLong("t", 0L)
                if (isValidServerTime(t)) {
                    calibration = Calibration(t, SystemClock.elapsedRealtime())
                    checktimeFailedAtMs = -1L
                    t
                } else {
                    checktimeFailedAtMs = SystemClock.elapsedRealtime()
                    Log.w(TAG, "checktime returned t=$t, " + fallbackSource(known))
                    serverNowSec()
                }
            } catch (e: Exception) {
                checktimeFailedAtMs = SystemClock.elapsedRealtime()
                Log.w(TAG, "checktime failed, " + fallbackSource(known), e)
                serverNowSec()
            }
        }

        private fun fallbackSource(known: Calibration?): String =
            if (known != null) "use last calibration" else "use local clock"

        /**
         * Activity 是 exported 的，这个值谁都能通过 Intent 传进来，
         * 带上 `&` `#` 之类的字符会把取流地址拼坏，所以只放行干净的取值，其余回落到默认档。
         */
        internal fun normalizeDefn(defn: String): String =
            defn.trim().lowercase(Locale.US).takeIf { DEFN_OK.matches(it) } ?: DEFAULT_DEFN

        internal fun appendRevoi(playurl: String, revoi: String): String {
            val hashIdx = playurl.indexOf('#')
            val base = if (hashIdx >= 0) playurl.substring(0, hashIdx) else playurl
            val fragment = if (hashIdx >= 0) playurl.substring(hashIdx) else ""
            val sep = if (base.contains('?')) '&' else '?'
            return "$base${sep}revoi=$revoi&encrypt=0$fragment"
        }

        /**
         * 解析服务端下发的画质清单。
         *
         * formats 里每条对应一路流，`fn` 就是取流参数 defn 的取值，`id` 是该路的流 id，
         * `fnname` 是服务端下发的显示名，直接拿来做界面文案。
         */
        internal fun parseDefinitions(obj: JSONObject): List<Definition> {
            val arr = obj.optJSONArray("formats") ?: return emptyList()
            val result = ArrayList<Definition>(arr.length())
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val fn = o.optNonNullString("fn").trim()
                if (fn.isEmpty()) continue
                val name = o.optNonNullString("fnname").trim().ifBlank { fn.uppercase(Locale.US) }
                result.add(
                    Definition(
                        fn = fn,
                        name = name,
                        id = o.optLong("id"),
                        acode = o.optInt("acode"),
                    )
                )
            }
            return result
        }

        /**
         * 拼装 37 个取流参数：参数值原样拼进 query，不做 URL 编码。
         * spvcode / estid 里本身带 %3D%0A 和 + = ，编码一次服务端会解成字面量，
         * 拿到的就是一条 CDN 认不出来的死链（403）。
         */
        internal fun buildUrl(
            c: Channel,
            defn: String,
            ts: Long,
            ckey: String,
            flowId: String,
            estId: String = CKey.currentEstId(),
            guid: String = CKey.guid,
            randNum: Double = Math.random(),
        ): String {
            val safeEstId = estId.takeIf { ESTID_OK.matches(it) } ?: ESTID
            val safeDefn = normalizeDefn(defn)
            val sb = StringBuilder(1280)
            sb.append(BASE)
                .append("spacode=23")
                .append("&app_version=").append(DLNA_APP_VERSION)
                .append("&randnum=").append(String.format(Locale.US, "%.16f", randNum))
                .append("&UPC=")
                .append("&platform=").append(CKey.PLATFORM)
                .append("&sdtfrom=").append(CKey.SDTFROM)
                .append("&manufacturer=").append(DLNA_MANUFACTURER)
                .append("&cKey=").append(ckey)
                .append("&stream=0")
                .append("&sphttps=0")
                .append("&cnlid=").append(c.cnlid)
                .append("&spdynamicrange=1")
                .append("&refer_pageId=").append(DLNA_REFER_PAGE_ID)
                .append("&wxopenid=")
                .append("&UDN=").append(DLNA_UDN)
                .append("&spvcode=").append(DLNA_SPVCODE)
                .append("&spdemuxer=3")
                .append("&qq=")
                .append("&defnsrc=3")
                .append("&livepid=").append(c.pid)
                .append("&estid=").append(safeEstId)
                .append("&appVer=").append(CKey.APP_VER)
                .append("&defn=").append(safeDefn)
                .append("&encryptVer=4.2")
                .append("&spdrm=2")
                .append("&pageId=").append(DLNA_PAGE_ID)
                .append("&newnettype=1")
                .append("&modelName=").append(DLNA_MODEL_NAME)
                .append("&adjust=1")
                .append("&fntick=").append(ts)
                .append("&guid=").append(guid)
                .append("&vip_status=0")
                .append("&modelNumber=").append(DLNA_MODEL_NUMBER)
                .append("&uhd_flag=0")
                .append("&cmd=2")
                .append("&otype=json")
                .append("&flowid=").append(flowId)
            return sb.toString()
        }
    }
}
