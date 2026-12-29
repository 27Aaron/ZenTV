package com.zentv.app.ckey

import android.content.Context
import android.os.Build
import android.os.SystemClock
import android.util.Log
import com.tencent.qqlive.tvkplayer.vinfo.ckey.CKeyFacade
import com.tencent.qqlive.tvkplayer.vinfo.ckey.CKeyGuard
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.GZIPOutputStream

/**
 * cKey 生成。取流要带上 cKey，服务端按里面的身份字段校验。
 *
 * - cKey 由 `libckeygenerator.so` 的 `GenCKey` 产出；
 * - guard 用纯 Kotlin 的 [GuardCodec] 算，引擎那条路要校验 APK 签名；
 * - 身份字段由 [BssIdentity] 保持成服务方登记的值。
 *
 * 偏移和 .so 版本绑定，换版本要同步改。
 *
 * 启动时主线程只调 [prepare] 记身份上下文，不碰磁盘和 JNI；
 * `.so` 加载与引擎初始化放在后台取流线程的 [ensureReady] 里，
 * 初始化完成后才拉起设备指纹注册，保证 `sGuardInit` 严格早于 `registerEstId`。
 */
object CKey {

    const val APP_VER = "V8.26.1034.0171"
    const val PLATFORM = 4330303
    const val SDTFROM = "v5028"

    private const val TAG = "CKey"
    private const val PREFS = "ysp_identity"
    private const val STA_GUID_KEY = "sta_guid"
    private const val DEVICE_GUID_KEY = "device_guid"

    private const val DEFAULT_STA_GUID = "c47863009da419d9a6ffe33fca9858b7"
    private const val DEFAULT_DEVICE_GUID = "9bf306ee-033e-4382-8d3e-d5211a579238"

    /** 服务方登记的固定 VSKEY */
    private const val VSKEY =
        "009DF0A7B3CAEF867BF84AC4FAF092CCA3D302A8467C451604C53A0691DA6CA9DFE6C44FB39195BDBC5484AB5CDA4AC0DB336340F3294F8A1FA1F1A688D99328C6D4FA7BAE387B575E76439B81B8AF364AD54F14"

    /** DLNA 通道的 flags，与普通网页通道不同（私有不可变，防止外部误改） */
    private val DLNA_FLAGS = intArrayOf(1, 0, 0)

    /** 仅回看探针用：非空时覆盖 cKey flags（debug 包里由 PlaybackProbe 设置） */
    @Volatile
    internal var probeFlags: IntArray? = null

    /** 引擎偶尔给出一个短串（内部状态没就绪），隔一会儿重试，最多这么多次 */
    private const val GENERATE_ATTEMPTS = 12
    private const val GENERATE_RETRY_MS = 250L
    private const val MIN_CKEY_LENGTH = 400

    /** 引擎写进 files/est 的文件名 */
    private const val EST_FILE = "est"

    /** 设备指纹注册失败后的退避时长，避免离线/弱网选台时反复起线程与 IPC */
    private const val EST_RETRY_BACKOFF_MS = 60_000L

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var staGuid = DEFAULT_STA_GUID

    @Volatile
    private var deviceGuid = DEFAULT_DEVICE_GUID

    @Volatile
    private var loaded = false

    @Volatile
    private var inited = false

    /** .so 加载不起来（依赖缺失或装坏），不会自己好，记下来免得每次都白试 */
    @Volatile
    private var loadError: String? = null

    @Volatile
    private var cachedVersionName: String? = null

    /** 注册成功的 estid，注册一次就不再变 */
    @Volatile
    private var cachedEstId: String? = null

    /** 注册失败后的下次允许重试时刻（elapsedRealtime 毫秒） */
    @Volatile
    private var estNextRetryAtMs = 0L

    /** 同一个进程里只让一个线程去注册，防止重复起线程 */
    private val estStarted = AtomicBoolean(false)
    private val prewarmStarted = AtomicBoolean(false)
    private val contextLock = Any()
    private val initLock = Any()
    private val genLock = Any()
    private val estLock = Any()

    /** revoi 走 libckguard.so，单独一把锁不挡住 cKey 生成 */
    private val revoiLock = Any()

    val guid: String get() = staGuid

    /** cKey 引擎用不了的原因；能用就是 null */
    fun unavailableReason(): String? = loadError

    /** 轻量登记身份上下文：独立小锁，主线程调用不会被后台 JNI 或重试休眠阻塞。 */
    fun prepare(context: Context) {
        if (appContext != null) return
        synchronized(contextLock) {
            if (appContext == null) {
                appContext = IdentityContext(context.applicationContext ?: context)
            }
        }
    }

    /** 冷启动并行预热：在后台提前加载 `.so` 并完成引擎初始化，与 UI 和 ExoPlayer 构建重叠。 */
    fun prewarmAsync() {
        if (inited || loadError != null) return
        if (!prewarmStarted.compareAndSet(false, true)) return
        try {
            Thread({
                ensureReady()
            }, "ysp-ckey-init").apply {
                isDaemon = true
                start()
            }
        } catch (t: Throwable) {
            prewarmStarted.set(false)
            Log.w(TAG, "start ysp-ckey-init failed", t)
        }
    }

    /** 确保引擎已初始化就位（含 guid 读取、.so 加载、BssIdentity 修正）；应在后台线程调用。 */
    fun ensureReady(): Boolean {
        if (inited) {
            // 首次注册可能因为开机没网失败（estStarted 已经复位）。退避期满后再补一次；
            // 先查 estStarted 和退避计时，避免注册中或退避期内无意义 stat 磁盘。
            if (cachedEstId == null &&
                !estStarted.get() &&
                SystemClock.elapsedRealtime() >= estNextRetryAtMs &&
                currentEstId().isEmpty()
            ) {
                appContext?.let { registerEstAsync(it) }
            }
            return true
        }
        if (loadError != null) return false
        synchronized(initLock) {
            if (inited) return true
            if (loadError != null) return false
            val identity = appContext ?: return false
            try {
                if (!ensureLoaded()) return false

                val prefs = identity.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                val savedSta = prefs.getString(STA_GUID_KEY, null)?.takeIf { it.isNotBlank() }
                val savedDevice = prefs.getString(DEVICE_GUID_KEY, null)?.takeIf { it.isNotBlank() }
                staGuid = savedSta ?: UUID.randomUUID().toString().replace("-", "")
                deviceGuid = savedDevice ?: UUID.randomUUID().toString()
                if (savedSta == null || savedDevice == null) {
                    val editor = prefs.edit()
                    if (savedSta == null) editor.putString(STA_GUID_KEY, staGuid)
                    if (savedDevice == null) editor.putString(DEVICE_GUID_KEY, deviceGuid)
                    editor.apply()
                }

                CKeyFacade.mBsGuid = staGuid
                CKeyFacade.mGuid = deviceGuid
                CKeyFacade.mVsKey = VSKEY
                CKeyFacade.mPlatform = PLATFORM.toString()
                CKeyFacade.mSdtfrom = SDTFROM
                CKeyFacade.mPkgName = IdentityContext.SERVICE_PKG
                CKeyFacade.mBeaconID = staGuid
                CKeyFacade.mContext = identity

                CKeyGuard.init(identity, versionName())
                CKeyFacade().CkeyMoudleInit(staGuid, deviceGuid, VSKEY, identity)
                if (!BssIdentity.apply()) Log.w(TAG, "identity fields not in place after init")
                val version = runCatching { CKeyFacade.getCKeyVersion() }.getOrNull() ?: ""
                inited = true
                Log.i(TAG, "CkeyMoudleInit ok, version=$version")
                // sGuardInit 已完成，再拉起后台设备指纹注册，保证严格时序且不阻塞首帧
                registerEstAsync(identity)
                return true
            } catch (t: Throwable) {
                loadError = t.toString()
                Log.e(TAG, "CkeyMoudleInit failed", t)
                return false
            }
        }
    }

    private fun ensureLoaded(): Boolean {
        if (loaded) return true
        if (loadError != null) return false
        return try {
            loadCKeyGenerator()
            loaded = true
            true
        } catch (t: LinkageError) {
            loadError = t.toString()
            Log.e(TAG, "load libckeygenerator failed", t)
            false
        } catch (t: Throwable) {
            Log.e(TAG, "load libckeygenerator failed, will retry", t)
            false
        }
    }

    /**
     * 先直接加载引擎，优先走系统自带的 libstdc++.so；只有加载报缺库（新系统不再自带）时才加载空桩兜底。
     * Android 6 及以前所有库共享同一个全局链接器命名空间：先加载空桩会顶掉系统的 libstdc++.so，
     * 导致进程内后续加载的厂商解码库（如 Amlogic 的 libOmxCore.so）调到空桩里的 operator new 直接 SIGSEGV。
     */
    private fun loadCKeyGenerator() {
        loadWithFallback(
            loadPrimary = { System.loadLibrary("ckeygenerator") },
            loadFallback = ::ensureLibStdCxx,
        )
    }

    internal fun loadWithFallback(loadPrimary: () -> Unit, loadFallback: () -> Boolean) {
        try {
            loadPrimary()
        } catch (first: UnsatisfiedLinkError) {
            if (loadFallback()) {
                loadPrimary()
            } else {
                throw first
            }
        }
    }

    private fun ensureLibStdCxx(): Boolean {
        return try {
            System.loadLibrary("stdcxxstub")
            true
        } catch (t: Throwable) {
            Log.w(TAG, "libstdc++ stub unavailable", t)
            false
        }
    }

    /** 生成 cKey。仅 JNI 调用本身加锁，重试休眠在锁外执行，避免预取重试卡住前台换台。 */
    fun generate(fntick: Long, vid: String, isStale: () -> Boolean = { false }): String {
        if (!ensureReady()) return ""
        repeat(GENERATE_ATTEMPTS) { attempt ->
            if (isStale()) return ""
            val ckey = synchronized(genLock) { call(fntick, vid) }
            if (ckey.length >= MIN_CKEY_LENGTH) {
                Log.i(TAG, "GenCKey length=" + ckey.length)
                return ckey
            }
            if (attempt == GENERATE_ATTEMPTS - 1 || isStale()) return ""
            try {
                Thread.sleep(GENERATE_RETRY_MS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return ""
            }
        }
        return ""
    }

    private fun call(fntick: Long, vid: String): String {
        if (!BssIdentity.apply()) Log.w(TAG, "identity fields not in place, the cKey may be rejected")
        val flags = probeFlags ?: DLNA_FLAGS
        return try {
            CKeyFacade.getCKey(
                staGuid,
                fntick,
                vid,
                APP_VER,
                PLATFORM.toString(),
                SDTFROM,
                flags.copyOf(),
                flags.size,
                guard(fntick),
            )
        } catch (t: Throwable) {
            Log.e(TAG, "getCKey failed", t)
            ""
        }
    }

    private fun guard(ts: Long): String {
        if (appContext == null) return ""
        return CKeyGuard.genGuard(ts, IdentityContext.SERVICE_PKG)
    }

    private fun registerEst(ctx: Context) {
        try {
            synchronized(estLock) {
                val file = File(ctx.filesDir, EST_FILE)
                if (file.exists()) return
                val info = deviceInfo(ctx).toByteArray(Charsets.UTF_8)
                val bos = ByteArrayOutputStream()
                GZIPOutputStream(bos).use { it.write(info) }
                val tmp = File(ctx.filesDir, "$EST_FILE.tmp")
                val code = CKeyGuard.registerEst(versionName(), bos.toByteArray(), tmp.absolutePath)
                val done = tmp.length() > 0 && tmp.renameTo(file)
                if (!done) tmp.delete()
                Log.i(TAG, "registerEstId code=$code est=$done")
            }
        } catch (t: Throwable) {
            Log.w(TAG, "registerEst failed", t)
        }
    }

    private fun registerEstAsync(ctx: Context) {
        if (!estStarted.compareAndSet(false, true)) return
        if (SystemClock.elapsedRealtime() < estNextRetryAtMs) {
            estStarted.set(false)
            return
        }
        try {
            Thread({
                try {
                    registerEst(ctx)
                } finally {
                    if (!File(ctx.filesDir, EST_FILE).exists()) {
                        estNextRetryAtMs = SystemClock.elapsedRealtime() + EST_RETRY_BACKOFF_MS
                        estStarted.set(false)
                    }
                }
            }, "ysp-est").apply {
                isDaemon = true
                start()
            }
        } catch (t: Throwable) {
            estNextRetryAtMs = SystemClock.elapsedRealtime() + EST_RETRY_BACKOFF_MS
            estStarted.set(false)
            Log.w(TAG, "start ysp-est failed", t)
        }
    }

    /** 已注册的 estid；没注册成功返回空串，调用方用兜底值 */
    fun currentEstId(): String {
        cachedEstId?.let { return it }
        val context = appContext ?: return ""
        val id = try {
            val file = File(context.filesDir, EST_FILE)
            if (file.exists()) file.readText().trim().lineSequence().first() else ""
        } catch (_: Throwable) {
            ""
        }
        if (id.isNotEmpty()) cachedEstId = id
        return id
    }

    /** 换台时服务端下发的 chanll.code，要过引擎换算成 revoi；拿不到返回空串，不影响播放 */
    fun revoi(code: String): String {
        val context = appContext ?: return ""
        if (code.isEmpty()) return ""
        return synchronized(revoiLock) {
            CKeyGuard.revoi(context, code)
        }
    }

    private fun versionName(): String {
        cachedVersionName?.let { return it }
        val context = appContext ?: return ""
        @Suppress("DEPRECATION")
        val name = try {
            context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: ""
        } catch (_: Throwable) {
            ""
        }
        cachedVersionName = name
        return name
    }

    private fun deviceInfo(context: Context): String {
        val mem = try {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager
            val mi = android.app.ActivityManager.MemoryInfo()
            am.getMemoryInfo(mi)
            String.format(Locale.US, "%.2f GB", mi.totalMem / 1.073741824E9)
        } catch (_: Throwable) {
            ""
        }
        val dm = context.resources.displayMetrics
        val json = org.json.JSONObject()
        json.put("k71", "[" + java.util.TimeZone.getDefault().id + "]")
        json.put("k70", System.getProperty("http.agent") ?: "")
        json.put("k73", Build.VERSION.SDK_INT.toString())
        json.put("k72", "[${dm.density},${dm.widthPixels},${dm.heightPixels}]")
        json.put("k31", "a=-1&b=-1&c=0&s=0")
        json.put("k75", System.currentTimeMillis().toString())
        json.put("k30", "0")
        json.put("k74", "48")
        json.put("k33", "B14=17506&q=610532474")
        json.put("k77", mem)
        json.put(
            "k32",
            "d=1&e=1&f=1567542329&g=ABSENT,ABSENT&h=&i=&r=&j=&k=&t=wlan0&l=0&m=" +
                (System.currentTimeMillis() / 1000) + "&n=0&u=13&v=",
        )
        return json.toString()
    }
}
