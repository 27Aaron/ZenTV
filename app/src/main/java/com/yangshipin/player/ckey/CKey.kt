package com.yangshipin.player.ckey

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.util.Log
import com.tencent.qqlive.tvkplayer.vinfo.ckey.CKeyFacade
import com.tencent.qqlive.tvkplayer.vinfo.ckey.CKeyGuard
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Locale
import java.util.UUID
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
 * 这个类的公开方法可能在主线程（[init]）和取流线程（[generate]）上同时被调，取流还可能并发，
 * 所以对引擎的调用都串起来；唯独 [registerEst] 要联网，单独一把锁，不能挡住取流。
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

    /** DLNA 通道的 flags，与普通网页通道不同 */
    val DLNA_FLAGS = intArrayOf(1, 0, 0)

    /** 引擎偶尔给出一个短串（内部状态没就绪），隔一会儿重试，最多这么多次 */
    private const val GENERATE_ATTEMPTS = 12
    private const val GENERATE_RETRY_MS = 250L
    private const val MIN_CKEY_LENGTH = 400

    /** 引擎写进 files/est 的文件名 */
    private const val EST_FILE = "est"

    /**
     * 传给引擎的 Context，报的是登记的身份。除了 [init] 之外都只读它，
     * 不另外收着 Context，免得把页面攥住不放。
     */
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

    /** .so 加载不起来（依赖缺失、装坏了）。这种错不会自己好，记下来省得每次都白试 */
    @Volatile
    private var loadError: String? = null

    @Volatile
    private var cachedVersionName: String? = null

    /** 注册成功的 estid，注册一次就不再变 */
    @Volatile
    private var cachedEstId: String? = null

    /** 同一个进程里只让一个线程去注册 */
    private val estLock = Any()

    val guid: String get() = staGuid

    /** cKey 引擎用不了的原因；能用就是 null */
    fun unavailableReason(): String? = loadError

    /**
     * 初始化 cKey 引擎，必须在第一次 [generate] 之前调。
     * 传进来的 Context 不会被攥住：引擎只用得到 Application 那一层的信息。
     *
     * 碰上一时的问题（内存不够之类）没初始化成的话，[generate] 会自己再试一次；
     * 彻底起不来了看 [unavailableReason]。
     */
    @Synchronized
    fun init(context: Context) {
        if (inited || loadError != null) return
        // 引擎从 Context 读身份，包名要对上，否则服务端给的 CDN 链是死链
        appContext = IdentityContext(context.applicationContext ?: context)
        initEngine()
    }

    /** 引擎就位了没有：加载 .so、填参数、初始化。没成的话下次再调还会再试 */
    @Synchronized
    private fun initEngine(): Boolean {
        if (inited) return true
        val identity = appContext ?: return false
        try {
            if (!ensureLoaded()) return false

            val prefs = identity.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            staGuid = prefs.getString(STA_GUID_KEY, null)?.takeIf { it.isNotBlank() }
                ?: UUID.randomUUID().toString().replace("-", "").also {
                    prefs.edit().putString(STA_GUID_KEY, it).apply()
                }
            deviceGuid = prefs.getString(DEVICE_GUID_KEY, null)?.takeIf { it.isNotBlank() }
                ?: UUID.randomUUID().toString().also {
                    prefs.edit().putString(DEVICE_GUID_KEY, it).apply()
                }

            CKeyFacade.mBsGuid = staGuid
            CKeyFacade.mGuid = deviceGuid
            CKeyFacade.mVsKey = VSKEY
            CKeyFacade.mPlatform = PLATFORM.toString()
            CKeyFacade.mSdtfrom = SDTFROM
            CKeyFacade.mPkgName = IdentityContext.SERVICE_PKG
            CKeyFacade.mBeaconID = staGuid
            CKeyFacade.mContext = identity

            // 引擎那条 guard 路要校验 APK 签名，用不上；初始化它只是让各个出口都就位
            CKeyGuard.init(identity, versionName())

            CKeyFacade().CkeyMoudleInit(staGuid, deviceGuid, VSKEY, identity)
            inited = true
            // 初始化会把身份字段写成它自己读到的值，这里扳回来一次；之后每次生成前还会再对一遍
            if (!BssIdentity.apply()) Log.w(TAG, "identity fields not in place after init")
            Log.i(TAG, "CkeyMoudleInit ok, version=" + CKeyFacade.getCKeyVersion())
            return true
        } catch (t: Throwable) {
            // 引擎没初始化成功，之后不能再往里调：记下来，界面上直接说明原因，不白白重试
            loadError = t.toString()
            Log.e(TAG, "CkeyMoudleInit failed", t)
            return false
        }
    }

    @Synchronized
    private fun ensureLoaded(): Boolean {
        if (loaded) return true
        if (loadError != null) return false
        return try {
            ensureLibStdCxx()
            System.loadLibrary("ckeygenerator")
            loaded = true
            true
        } catch (t: LinkageError) {
            loadError = t.toString()
            Log.e(TAG, "load libckeygenerator failed", t)
            false
        } catch (t: Throwable) {
            // 多半是内存不够之类的一时半会儿的问题，下次再试
            Log.e(TAG, "load libckeygenerator failed, will retry", t)
            false
        }
    }

    /**
     * libckeygenerator.so 依赖 libstdc++.so，新一点的系统不再自带，缺了它加载不起来。
     *
     * 包里带了一个桩 libstdcxxstub.so（见 tools/libstdcxx-stub/），它的 soname 就是 libstdc++.so。
     * 先把桩加载进来：链接器解析依赖是按 soname 找已经加载的库，libckeygenerator.so 的依赖就落在桩上，
     * 系统里有没有自带的都一样。桩不起别的名字直接叫 libstdc++.so 也行，但那样会顶掉系统那份，
     * 对以后可能加进来的别的 .so 不友好。
     */
    private fun ensureLibStdCxx() {
        try {
            System.loadLibrary("stdcxxstub")
        } catch (t: Throwable) {
            // 加载不上就靠系统自带的；系统也没有的话，下一步加载 libckeygenerator 时会报出来
            Log.w(TAG, "libstdc++ stub unavailable, relying on the system one", t)
        }
    }

    /**
     * 生成 cKey。
     *
     * @param fntick 服务器时间（秒），取流参数 fntick 用的是同一个值
     * @param vid 频道的 cnlid
     */
    @Synchronized
    fun generate(fntick: Long, vid: String, flags: IntArray = DLNA_FLAGS): String {
        // 没初始化过不能往引擎里调：初始化那一下没成（见 init），这里补上
        if (!initEngine()) return ""
        repeat(GENERATE_ATTEMPTS) { attempt ->
            val ckey = call(fntick, vid, flags)
            if (ckey.length >= MIN_CKEY_LENGTH) {
                Log.i(TAG, "GenCKey length=" + ckey.length)
                return ckey
            }
            if (attempt == GENERATE_ATTEMPTS - 1) return ""
            try {
                Thread.sleep(GENERATE_RETRY_MS)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                return ""
            }
        }
        return ""
    }

    private fun call(fntick: Long, vid: String, flags: IntArray): String {
        // 生成之前把身份字段对一遍：cKey 里带的是那一刻的值
        if (!BssIdentity.apply()) Log.w(TAG, "identity fields not in place, the cKey may be rejected")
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

    /**
     * guard 用纯 Kotlin 重算，key 是服务方登记的包名，服务端才认。
     * 时间戳跟 cKey 用同一个服务器时间：老盒子开机后系统时间常常是错的，拿本地时间算出来的 guard 会被当成过期的。
     */
    private fun guard(ts: Long): String {
        val context = appContext ?: return ""
        return CKeyGuard.genGuard(ts, APP_VER, IdentityContext.SERVICE_PKG)
    }

    /**
     * 注册设备指纹，拿到 estid。失败不影响播放，取流参数里有兜底值。
     *
     * 引擎是在调用线程上直接连服务器的（连接本身没有超时），所以放到后台线程上跑，见 [registerEstAsync]。
     */
    fun registerEst(context: Context) {
        val ctx = appContext ?: context
        try {
            synchronized(estLock) {
                val file = File(ctx.filesDir, EST_FILE)
                if (file.exists()) return
                val info = deviceInfo(ctx).toByteArray(Charsets.UTF_8)
                val bos = ByteArrayOutputStream()
                GZIPOutputStream(bos).use { it.write(info) }
                // 引擎是先把文件清空再往里写的。取流线程随时可能来读 estid，
                // 所以让它写到临时文件，写完整了再一步换过去，读的一方不会读到半截
                val tmp = File(ctx.filesDir, "$EST_FILE.tmp")
                val code = CKeyGuard.registerEst(ctx, versionName(), bos.toByteArray(), tmp.absolutePath)
                val done = tmp.length() > 0 && tmp.renameTo(file)
                if (!done) tmp.delete()
                Log.i(TAG, "registerEstId code=$code est=$done")
            }
        } catch (t: Throwable) {
            Log.w(TAG, "registerEst failed", t)
        }
    }

    /** 在后台线程上注册设备指纹，只跑这一次，跑完线程就退出 */
    fun registerEstAsync(context: Context) {
        Thread({ registerEst(context) }, "ysp-est").apply {
            isDaemon = true
            start()
        }
    }

    /** 已注册的 estid；没注册成功返回空串，调用方用兜底值 */
    fun currentEstId(): String {
        cachedEstId?.let { return it }
        val context = appContext ?: return ""
        val id = try {
            val file = File(context.filesDir, EST_FILE)
            if (file.exists()) file.readText().trim().lineSequence().first() else ""
        } catch (t: Throwable) {
            ""
        }
        if (id.isNotEmpty()) cachedEstId = id
        return id
    }

    /** 换台时服务端下发的 chanll.code，要过引擎换算成 revoi；拿不到返回空串，不影响播放 */
    @Synchronized
    fun revoi(code: String): String {
        val context = appContext ?: return ""
        if (code.isEmpty()) return "-100"
        return CKeyGuard.revoi(context, code)
    }

    /** 本应用的版本名。两次初始化各要一次，查过就记下来 */
    private fun versionName(): String {
        cachedVersionName?.let { return it }
        val context = appContext ?: return ""
        // 这里拿到的是 IdentityContext，它的 PackageManager 只实现了这一个旧签名的查法
        @Suppress("DEPRECATION")
        val name = try {
            context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: ""
        } catch (t: Throwable) {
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
        } catch (t: Throwable) {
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
