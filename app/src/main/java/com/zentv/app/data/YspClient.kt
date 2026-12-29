package com.zentv.app.data

import android.os.SystemClock
import android.util.Log
import com.zentv.app.ckey.CKey
import org.json.JSONObject
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CancellationException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.ThreadLocalRandom
import java.util.concurrent.TimeUnit

/**
 * 直播取流（DLNA 通道）：请求 `liveinfo.ysp.cctv.cn`，
 * 拿一条普通 TS 的 m3u8，ExoPlayer 直接解。
 */
object YspClient {

    data class PlayInfo(
        val url: String,
        val defn: String,
        val definitions: List<Definition>,
        /** 这路地址的 vkey 续期间隔（秒）；0 = 服务端没给或不续期 */
        val renewIntervalSec: Long,
        /**
         * 服务端把这一路标成了 DRM 加密（liveinfo `encrypt != 0`）。
         * 回看时这类流要凭官方 KMS 许可解出来的内容密钥才能解，ZenTV 不支持；
         * 直播流目前都是 0。
         */
        val drmProtected: Boolean,
    )

    /**
     * 服务端下发的画质档位。
     *
     * @param fn 取流参数 defn 的取值
     * @param name 显示名，服务端下发的那句话
     * @param acode 音轨编码，16 是 AVS Audio Vivid 3A
     */
    data class Definition(
        val fn: String,
        val name: String,
        val acode: Int,
    )

    private const val TAG = "YspTv"
    private const val BASE = "https://liveinfo.ysp.cctv.cn/?"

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

    private const val EXPECTED_CKEY_LENGTH = 682
    private const val MIN_CKEY_LENGTH = 400
    private const val MIN_REVOI_LENGTH = 32
    private const val CALIBRATION_VALID_MS = 10 * 60_000L
    private const val CHECKTIME_BACKOFF_MS = 30_000L

    /**
     * liveinfo 没下发 vkey_renew_interval（或下发非正数）时的兜底续期间隔。
     * 和官方 TVK 播放器一致：`TVKLiveYSPVkeyRenewIntervalFeature` 默认解析成 0，
     * 续期定时器（`logic.d.b()`）遇到 <=0 就按 1800 秒算。
     */
    internal const val DEFAULT_VKEY_RENEW_SEC = 1800L
    internal const val MIN_VKEY_RENEW_SEC = 60L
    internal const val MAX_VKEY_RENEW_SEC = 24 * 3600L

    internal const val MIN_SERVER_TIME_SEC = 1_000_000_000L
    internal const val MAX_SERVER_TIME_SEC = 4_102_444_800L

    private class Calibration(val serverSec: Long, val elapsedMs: Long)

    @Volatile
    private var calibration: Calibration? = null

    @Volatile
    private var checktimeFailedAtMs: Long = -1L

    /** 同一时间只让一个线程去对时，别的线程先用现有校准，不在锁上等网络 */
    @Volatile
    private var calibrating = false

    /** 首次无基准时并发预热的等待栅栏：冷启动并行的 checktime 在途时，首次 resolve 只需等余下耗时 */
    @Volatile
    private var initialCalibrationLatch: CountDownLatch? = null

    internal var elapsedRealtimeMs: () -> Long = { SystemClock.elapsedRealtime() }
    internal var checktimeFetcher: () -> Long = ::fetchServerTimeHttp

    /**
     * 取流：确保 cKey 引擎就位 → 对时 → cKey → liveinfo → m3u8 地址。
     *
     * [playbacktime] 非空时表示回看（时移）：在原直播请求上追加 `playbacktime=<unix 秒>`，
     * 表达「从这个绝对时间点开始播」；为 null 就是普通直播。
     *
     * [isStale] 返回 true 说明这次取流已被更新的换台顶掉，
     * 每个耗步骤之前都及时停下，不再白占网络或 JNI。
     *
     * [timeoutMs] 给预取用：预取是尽力而为，超时短一点，卡住时不拖后面的换台。
     */
    fun resolve(
        channel: Channel,
        defn: String,
        playbacktime: Long? = null,
        timeoutMs: Int = Http.TIMEOUT_MS,
        isStale: () -> Boolean = { false },
    ): PlayInfo {
        if (isStale()) throw CancellationException("superseded")
        if (!CKey.ensureReady()) {
            throw IllegalStateException(CKey.unavailableReason() ?: "cKey 引擎未就绪")
        }
        if (isStale()) throw CancellationException("superseded")
        val ts = serverTime(isStale)
        if (isStale()) throw CancellationException("superseded")
        val normalized = normalizeDefn(defn)
        val ckey = CKey.generate(ts, channel.cnlid, isStale)
        if (isStale()) throw CancellationException("superseded")
        if (ckey.length < MIN_CKEY_LENGTH) {
            throw IllegalStateException("cKey 生成失败（长度 ${ckey.length}）")
        }
        if (ckey.length != EXPECTED_CKEY_LENGTH) {
            Log.w(TAG, "cKey length=${ckey.length}, expected $EXPECTED_CKEY_LENGTH")
        }

        val flowId = UUID.randomUUID().toString() + System.nanoTime() + "_" + CKey.PLATFORM
        val url = buildUrl(channel, normalized, ts, ckey, flowId, playbacktime = playbacktime)
        Log.d(
            TAG,
            "request ch=${channel.name} defn=$normalized cKey=${ckey.length}" +
                (playbacktime?.let { " playbacktime=$it" } ?: ""),
        )

        val obj = JSONObject(Http.get(url, timeoutMs))
        obj.optJSONObject("playback")?.let {
            Log.d(TAG, "playback window=$it")
        }
        val iretcode = obj.optInt("iretcode", -1)
        val errinfo = obj.optNonNullString("errinfo")
        var playurl = obj.optNonNullString("playurl").trim()
        val isHttpUrl = playurl.startsWith("http://") || playurl.startsWith("https://")
        if (iretcode != 0 || !isHttpUrl) {
            throw IllegalStateException("iretcode=$iretcode ${errinfo.ifBlank { "liveinfo 无播放地址" }}")
        }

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
        val actualDefn = normalizeDefn(obj.optNonNullString("defn"), normalized)
        val definitions = parseDefinitions(obj)
        val renewIntervalSec = sanitizeRenewIntervalSec(
            obj.optLong("vkey_renew_interval", 0L),
        )
        // 回看流可能被服务端标成 DRM 加密（CCTV15、CCTV16 这类频道）；密文直接交给解码器会花屏
        val encrypt = obj.optInt("encrypt", 0)
        Log.i(
            TAG,
            "resolve ch=${channel.name} defn=$actualDefn vkeyRenew=${renewIntervalSec}s encrypt=$encrypt " +
                "url=${playurl.substringBefore('?')} (${playurl.length} chars)",
        )
        return PlayInfo(playurl, actualDefn, definitions, renewIntervalSec, drmProtected = encrypt != 0)
    }

    /**
     * vkey 续期间隔的清洗：字段缺失或非正数和官方 TVK 一样按 [DEFAULT_VKEY_RENEW_SEC]（1800 秒）算，
     * 其余夹在 [MIN_VKEY_RENEW_SEC] ~ [MAX_VKEY_RENEW_SEC]，
     * 免得服务端一个异常的短/长间隔打乱续期时机。
     */
    internal fun sanitizeRenewIntervalSec(raw: Long): Long =
        if (raw <= 0L) {
            DEFAULT_VKEY_RENEW_SEC
        } else {
            raw.coerceIn(MIN_VKEY_RENEW_SEC, MAX_VKEY_RENEW_SEC)
        }

    internal fun isValidServerTime(t: Long): Boolean =
        t in MIN_SERVER_TIME_SEC..MAX_SERVER_TIME_SEC

    /** 服务器时间（秒），给节目单对齐用；没对过时就是本地时间。 */
    fun serverNowSec(): Long {
        val known = calibration
        return if (known == null) {
            System.currentTimeMillis() / 1000
        } else {
            known.serverSec + (elapsedRealtimeMs() - known.elapsedMs) / 1000
        }
    }

    /**
     * 冷启动并行预热服务器对时：在主线程 [PlayerActivity.onCreate] 与 [CKey.prewarmAsync] 同步发起，
     * 不依赖 `.so` 加载，让首次取流直接命中或只等余下的网络往返。
     */
    fun prewarmServerTimeAsync(executor: Executor = BgIo.epg) {
        val nowMs = elapsedRealtimeMs()
        if (calibration != null) return
        if (checktimeFailedAtMs >= 0L && nowMs - checktimeFailedAtMs < CHECKTIME_BACKOFF_MS) return
        val latch: CountDownLatch
        synchronized(this) {
            val now = elapsedRealtimeMs()
            if (calibration != null) return
            val failedAt = checktimeFailedAtMs
            if (failedAt >= 0L && now - failedAt < CHECKTIME_BACKOFF_MS) return
            if (calibrating) return
            calibrating = true
            latch = CountDownLatch(1)
            initialCalibrationLatch = latch
        }
        try {
            executor.execute { fetchServerTime(known = null, latch = latch) }
        } catch (t: Throwable) {
            finishCalibration(latch)
            Log.w(TAG, "prewarm checktime dispatch failed", t)
        }
    }

    /**
     * 校准服务器时间。
     * 首次尚无基准时同步等待（老盒子系统时钟常错，首路流必须先拿到正确服务器时间）；
     * 若冷启动已并行发起预热对时则直接汇合其结果，不重复发请求；
     * 一旦拿过基准，过期后直接用单调时钟外推并转到后台异步重校，不再每 10 分钟阻塞换台。
     */
    fun serverTime(isStale: () -> Boolean = { false }): Long {
        val nowMs = elapsedRealtimeMs()
        val known = calibration
        if (known != null && nowMs - known.elapsedMs < CALIBRATION_VALID_MS) {
            return serverNowSec()
        }
        if (checktimeFailedAtMs >= 0L && nowMs - checktimeFailedAtMs < CHECKTIME_BACKOFF_MS) {
            return serverNowSec()
        }
        val currentKnown: Calibration?
        var joinLatch: CountDownLatch? = null
        var ownLatch: CountDownLatch? = null
        synchronized(this) {
            val now = elapsedRealtimeMs()
            val current = calibration
            if (current != null && now - current.elapsedMs < CALIBRATION_VALID_MS) return serverNowSec()
            val failedAt = checktimeFailedAtMs
            if (failedAt >= 0L && now - failedAt < CHECKTIME_BACKOFF_MS) return serverNowSec()
            if (calibrating) {
                // 已有历史基准时直接沿用外推时间不阻塞；首次无基准时汇合在途预热对时，避免回落到可能错乱的本地时钟
                if (current != null) return serverNowSec()
                joinLatch = initialCalibrationLatch
                currentKnown = null
            } else {
                calibrating = true
                currentKnown = current
                if (current == null) {
                    ownLatch = CountDownLatch(1)
                    initialCalibrationLatch = ownLatch
                }
            }
        }
        joinLatch?.let { latch ->
            awaitInitialCalibration(latch, isStale)
            return serverNowSec()
        }
        if (currentKnown != null) {
            try {
                BgIo.epg.execute { fetchServerTime(currentKnown, latch = null) }
            } catch (t: Throwable) {
                finishCalibration(null)
                Log.w(TAG, "async checktime dispatch failed, use last calibration", t)
            }
            return serverNowSec()
        }
        return fetchServerTime(null, ownLatch)
    }

    private fun awaitInitialCalibration(latch: CountDownLatch, isStale: () -> Boolean) {
        val deadline = elapsedRealtimeMs() + Http.QUICK_TIMEOUT_MS
        while (!isStale()) {
            val left = deadline - elapsedRealtimeMs()
            if (left <= 0L) return
            try {
                if (latch.await(minOf(left, CHECKTIME_JOIN_POLL_MS), TimeUnit.MILLISECONDS)) return
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return
            }
        }
    }

    private fun fetchServerTime(known: Calibration?, latch: CountDownLatch?): Long = try {
        val t = checktimeFetcher()
        if (isValidServerTime(t)) {
            calibration = Calibration(t, elapsedRealtimeMs())
            checktimeFailedAtMs = -1L
            t
        } else {
            checktimeFailedAtMs = elapsedRealtimeMs()
            Log.w(TAG, "checktime returned t=$t, " + fallbackSource(known))
            serverNowSec()
        }
    } catch (e: Exception) {
        checktimeFailedAtMs = elapsedRealtimeMs()
        Log.w(TAG, "checktime failed, " + fallbackSource(known), e)
        serverNowSec()
    } finally {
        finishCalibration(latch)
    }

    private fun finishCalibration(latch: CountDownLatch?) {
        synchronized(this) {
            if (latch != null && initialCalibrationLatch === latch) {
                initialCalibrationLatch = null
            }
            calibrating = false
        }
        latch?.countDown()
    }

    private fun fetchServerTimeHttp(): Long {
        val rand = ThreadLocalRandom.current().nextDouble()
        val body = Http.get(
            "https://playvv.ysp.cctv.cn/checktime?otype=ojson&guid=${CKey.guid}&randnum=$rand",
            Http.QUICK_TIMEOUT_MS,
        )
        return JSONObject(body).optLong("t", 0L)
    }

    internal fun resetCalibrationForTest() {
        val pending: CountDownLatch?
        synchronized(this) {
            calibration = null
            checktimeFailedAtMs = -1L
            calibrating = false
            pending = initialCalibrationLatch
            initialCalibrationLatch = null
        }
        pending?.countDown()
        elapsedRealtimeMs = { SystemClock.elapsedRealtime() }
        checktimeFetcher = ::fetchServerTimeHttp
    }

    private const val CHECKTIME_JOIN_POLL_MS = 100L

    private fun fallbackSource(known: Calibration?): String =
        if (known != null) "use last calibration" else "use local clock"

    internal fun normalizeDefn(defn: String, fallback: String = DEFAULT_DEFN): String =
        defn.trim().lowercase(Locale.US).takeIf(::isValidDefn) ?: fallback

    private fun isValidDefn(s: String): Boolean =
        s.length in 1..16 && s.all { it in 'a'..'z' || it in '0'..'9' || it == '_' }

    private fun isValidEstId(s: String): Boolean =
        s.length in 1..512 && s.all {
            it in 'A'..'Z' || it in 'a'..'z' || it in '0'..'9' ||
                it == '+' || it == '=' || it == '/' || it == '%'
        }

    internal fun appendRevoi(playurl: String, revoi: String): String {
        val hashIdx = playurl.indexOf('#')
        val base = if (hashIdx >= 0) playurl.substring(0, hashIdx) else playurl
        val fragment = if (hashIdx >= 0) playurl.substring(hashIdx) else ""
        val sep = if (base.contains('?')) '&' else '?'
        return "$base${sep}revoi=$revoi&encrypt=0$fragment"
    }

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
                    acode = o.optInt("acode"),
                )
            )
        }
        return result
    }

    /** 拼装 37 个取流参数：参数值原样拼进 query，不做 URL 编码（spvcode/estid 自带转义）。 */
    internal fun buildUrl(
        c: Channel,
        defn: String,
        ts: Long,
        ckey: String,
        flowId: String,
        estId: String = CKey.currentEstId(),
        guid: String = CKey.guid,
        randNum: Double = ThreadLocalRandom.current().nextDouble(),
        playbacktime: Long? = null,
    ): String {
        val safeEstId = estId.takeIf(::isValidEstId) ?: ESTID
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
        if (playbacktime != null) {
            sb.append("&playbacktime=").append(playbacktime)
        }
        return sb.toString()
    }
}
