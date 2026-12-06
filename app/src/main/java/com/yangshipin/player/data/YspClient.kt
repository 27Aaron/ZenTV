package com.yangshipin.player.data

import android.util.Log
import com.yangshipin.player.ckey.CKey
import org.json.JSONObject
import java.io.BufferedReader
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID

/**
 * 直播取流（DLNA 通道）：请求 `liveinfo.ysp.cctv.cn`，
 * 拿一条普通 TS 的 m3u8，ExoPlayer 直接解。
 */
class YspClient {

    data class PlayInfo(
        val url: String,
        val defn: String,
        val code: Int,
        val msg: String,
        val definitions: List<Definition> = emptyList(),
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

    companion object {
        private const val TAG = "YspTv"
        private const val BASE = "https://liveinfo.ysp.cctv.cn/?"
        private const val CHECKTIME = "https://playvv.ysp.cctv.cn/checktime?otype=ojson&guid=%s&randnum=%s"
        private const val UA = "qqlive"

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
         * 服务器时间和本地时钟的差（秒）。
         * 取流时校准，节目单对齐服务器时间也用它。
         */
        @Volatile
        var serverOffsetSec: Long = 0L
            private set
    }

    /** 校准服务器时间。取流用的 fntick 必须跟服务器对齐。 */
    fun serverTime(): Long {
        val local = System.currentTimeMillis() / 1000
        return try {
            val body = get(CHECKTIME.format(CKey.guid, Math.random().toString()))
            val t = JSONObject(body).optLong("t", 0L)
            if (t > 0) {
                serverOffsetSec = t - local
                t
            } else {
                local + serverOffsetSec
            }
        } catch (t: Throwable) {
            Log.w(TAG, "serverTime failed, use local clock", t)
            local + serverOffsetSec
        }
    }

    /** 取流：cKey → liveinfo → m3u8 地址 */
    fun resolve(channel: Channel, defn: String): PlayInfo {
        val ts = serverTime()
        val normalized = normalizeDefn(defn)
        val ckey = CKey.generate(ts, channel.cnlid, CKey.DLNA_FLAGS)
        if (ckey.length < 400) {
            throw IllegalStateException("cKey 生成失败（长度 ${ckey.length}）")
        }
        val flowId = UUID.randomUUID().toString() + System.nanoTime() + "_4330303"
        val url = buildUrl(channel, normalized, ts, ckey, flowId)
        Log.i(TAG, "request ch=${channel.name} defn=$normalized cKey=${ckey.length}")

        val body = get(url)
        val obj = JSONObject(body)
        val iretcode = obj.optInt("iretcode", -1)
        val errinfo = obj.optString("errinfo")
        var playurl = obj.optString("playurl")
        if (iretcode != 0 || playurl.isBlank()) {
            throw IllegalStateException("iretcode=$iretcode ${errinfo.ifBlank { "liveinfo 无播放地址" }}")
        }

        // 服务端在 chanll.code 里给一个挑战值，native 换算成 revoi
        val chanll = obj.optString("chanll")
        val code = if (chanll.isBlank()) "" else JSONObject(chanll).optString("code")
        if (code.isNotBlank()) {
            val revoi = CKey.revoi(code)
            Log.i(TAG, "revoi codeLen=${code.length} revoiLen=${revoi.length} head=${revoi.take(12)}")
            if (revoi.length >= 32) playurl += "&revoi=$revoi&encrypt=0"
        }
        val actualDefn = obj.optString("defn").ifBlank { normalized }
        val definitions = parseDefinitions(obj)
        Log.i(TAG, "resolve ch=${channel.name} defn=$actualDefn url=$playurl")
        return PlayInfo(playurl, actualDefn, iretcode, errinfo, definitions)
    }

    /**
     * 解析服务端下发的画质清单。
     *
     * formats 里每条对应一路流，`fn` 就是取流参数 defn 的取值，`id` 是该路的流 id，
     * `fnname` 是服务端下发的显示名，直接拿来做界面文案。
     */
    private fun parseDefinitions(obj: JSONObject): List<Definition> {
        val arr = obj.optJSONArray("formats") ?: return emptyList()
        val result = ArrayList<Definition>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val fn = o.optString("fn")
            if (fn.isBlank()) continue
            val name = o.optString("fnname").trim().ifBlank { fn.uppercase(java.util.Locale.US) }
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

    private fun buildUrl(c: Channel, defn: String, ts: Long, ckey: String, flowId: String): String {
        val params = LinkedHashMap<String, String>()
        params["spacode"] = "23"
        params["app_version"] = DLNA_APP_VERSION
        params["randnum"] = String.format(java.util.Locale.US, "%.16f", Math.random())
        params["UPC"] = ""
        params["platform"] = CKey.PLATFORM.toString()
        params["sdtfrom"] = CKey.SDTFROM
        params["manufacturer"] = DLNA_MANUFACTURER
        params["cKey"] = ckey
        params["stream"] = "0"
        params["sphttps"] = "0"
        params["cnlid"] = c.cnlid
        params["spdynamicrange"] = "1"
        params["refer_pageId"] = DLNA_REFER_PAGE_ID
        params["wxopenid"] = ""
        params["UDN"] = DLNA_UDN
        params["spvcode"] = DLNA_SPVCODE
        params["spdemuxer"] = "3"
        params["qq"] = ""
        params["defnsrc"] = "3"
        params["livepid"] = c.pid
        params["estid"] = CKey.currentEstId().ifBlank { ESTID }
        params["appVer"] = CKey.APP_VER
        params["defn"] = defn
        params["encryptVer"] = "4.2"
        params["spdrm"] = "2"
        params["pageId"] = DLNA_PAGE_ID
        params["newnettype"] = "1"
        params["modelName"] = DLNA_MODEL_NAME
        params["adjust"] = "1"
        params["fntick"] = ts.toString()
        params["guid"] = CKey.guid
        params["vip_status"] = "0"
        params["modelNumber"] = DLNA_MODEL_NUMBER
        params["uhd_flag"] = "0"
        params["cmd"] = "2"
        params["otype"] = "json"
        params["flowid"] = flowId
        // 参数值原样拼进 query，不做 URL 编码。
        // spvcode / estid 里本身带 %3D%0A 和 + = ，编码一次服务端会解成字面量，
        // 拿到的就是一条 CDN 认不出来的死链（403）。
        return BASE + params.entries.joinToString("&") { "${it.key}=${it.value}" }
    }

    private fun normalizeDefn(defn: String): String = defn.lowercase(java.util.Locale.US)

    private fun get(url: String): String {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = 8000
        conn.readTimeout = 8000
        conn.requestMethod = "GET"
        conn.setRequestProperty("User-Agent", UA)
        try {
            val code = conn.responseCode
            if (code !in 200..299) {
                val err = conn.errorStream?.bufferedReader()?.use { it.readText() }.orEmpty()
                throw IllegalStateException("HTTP $code $err")
            }
            return conn.inputStream.bufferedReader().use(BufferedReader::readText)
        } finally {
            conn.disconnect()
        }
    }
}
