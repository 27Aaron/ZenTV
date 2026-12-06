package com.yangshipin.player.ckey

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.provider.Settings
import android.util.Log
import com.tencent.qqlive.tvkplayer.vinfo.ckey.CKeyFacade
import com.tencent.qqlive.tvkplayer.vinfo.ckey.CKeyGuard
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.util.Locale
import java.util.UUID
import java.util.zip.GZIPOutputStream

/**
 * cKey 生成。取流要带上 cKey，服务端按里面的身份字段校验。
 *
 * - cKey 由 `libckeygenerator.so` 的 `GenCKey` 产出；
 * - guard 用纯 Kotlin 的 [GuardCodec] 算，native 那条路要校验 APK 签名；
 * - native 把身份写进自己 .bss，用 [BssIdentity] 保持成服务方期望的值。
 *
 * .so 与 .bss 偏移绑定，换版本要同步改偏移。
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

    @Volatile
    private var loadError: String? = null

    val guid: String get() = staGuid

    private fun ensureLoaded(): Boolean {
        if (loaded) return true
        return try {
            ensureLibStdCxx()
            System.loadLibrary("ckeygenerator")
            loaded = true
            true
        } catch (t: Throwable) {
            loadError = t.toString()
            Log.e(TAG, "load libckeygenerator failed", t)
            false
        }
    }

    /**
     * libckeygenerator.so 依赖 libstdc++.so，部分新系统不再自带，缺了会 load 失败。
     * 系统里有就用系统的；没有就从 assets 解一份，用绝对路径加载
     * （不进 nativeLibraryDir，免得顶掉系统的同名库）。
     */
    private fun ensureLibStdCxx() {
        if (File("/system/lib64/libstdc++.so").exists() || File("/system/lib/libstdc++.so").exists()) {
            return
        }
        val ctx = appContext ?: return
        try {
            val out = File(ctx.filesDir, "libstdc++.so")
            if (!out.exists()) {
                ctx.assets.open("libstdc++.so").use { input ->
                    out.outputStream().use { input.copyTo(it) }
                }
            }
            System.load(out.absolutePath)
            Log.i(TAG, "loaded bundled libstdc++.so")
        } catch (t: Throwable) {
            Log.w(TAG, "libstdc++.so 兜底失败", t)
        }
    }

    private fun ensureGuardLoaded(): Boolean {
        return try {
            System.loadLibrary("ckguard")
            true
        } catch (t: Throwable) {
            Log.e(TAG, "load libckguard failed", t)
            false
        }
    }

    fun init(context: Context) {
        // native 从 Context 读身份，包名要对上，否则服务端给的 CDN 链是死链
        val identity = IdentityContext(context)
        appContext = identity
        if (!ensureLoaded() || inited) return

        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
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

        if (ensureGuardLoaded()) {
            try {
                CKeyGuard.init(identity, versionName(identity))
            } catch (t: Throwable) {
                Log.e(TAG, "guard init failed", t)
            }
        }

        try {
            CKeyFacade().CkeyMoudleInit(staGuid, deviceGuid, VSKEY, identity)
            inited = true
            BssIdentity.startWatchdog()
            Log.i(TAG, "CkeyMoudleInit ok, version=" + CKeyFacade.getCKeyVersion())
        } catch (t: Throwable) {
            Log.e(TAG, "CkeyMoudleInit failed", t)
        }
    }

    /**
     * 生成 cKey。native 偶尔会返回短串（内部状态没就绪），重试几次。
     */
    @Synchronized
    fun generate(fntick: Long, vid: String, flags: IntArray = DLNA_FLAGS): String {
        if (!ensureLoaded()) return ""
        repeat(12) {
            val ckey = call(fntick, vid, flags)
            if (ckey.length >= 400) {
                Log.i(TAG, "GenCKey length=" + ckey.length)
                return ckey
            }
            Thread.sleep(250)
        }
        return ""
    }

    private fun call(fntick: Long, vid: String, flags: IntArray): String {
        return try {
            Log.i(TAG, "BssIdentity apply=" + BssIdentity.apply())
            CKeyFacade.getCKey(
                staGuid,
                fntick,
                vid,
                APP_VER,
                PLATFORM.toString(),
                SDTFROM,
                flags,
                flags.size,
                guard(),
            )
        } catch (t: Throwable) {
            Log.e(TAG, "getCKey failed", t)
            ""
        }
    }

    /** guard 用纯 Kotlin 重算，key 是服务方登记的包名，服务端才认 */
    private fun guard(): String {
        val context = appContext ?: return ""
        return CKeyGuard.genGuard(context, APP_VER, IdentityContext.SERVICE_PKG)
    }

    /** 注册设备指纹，拿到 estid。失败不影响播放，服务端有兜底值。 */
    fun registerEst(context: Context) {
        val ctx = appContext ?: context
        try {
            val file = File(context.filesDir, "est")
            if (file.exists()) return
            val info = deviceInfo(context).toByteArray(Charsets.UTF_8)
            val bos = ByteArrayOutputStream()
            GZIPOutputStream(bos).use { it.write(info) }
            val gz = bos.toByteArray()
            FileOutputStream(File(context.filesDir, "estInfoGzip")).use { it.write(gz) }
            val code = CKeyGuard.registerEst(ctx, versionName(ctx), gz, file.absolutePath)
            Log.i(TAG, "registerEstId code=$code est=${file.exists()} len=${file.length()}")
        } catch (t: Throwable) {
            Log.e(TAG, "registerEst failed", t)
        }
    }

    /** 已注册的 estid；没注册成功返回空串，调用方用兜底值 */
    fun currentEstId(): String {
        val context = appContext ?: return ""
        return try {
            val file = File(context.filesDir, "est")
            if (file.exists()) file.readText().trim().lineSequence().first() else ""
        } catch (t: Throwable) {
            ""
        }
    }

    /** 换台时服务端下发的 chanll.code，要过 native 换算成 revoi */
    fun revoi(code: String): String {
        val context = appContext ?: return ""
        if (code.isEmpty()) return "-100"
        return CKeyGuard.revoi(context, code)
    }

    private fun androidId(context: Context): String =
        Settings.Secure.getString(context.contentResolver, "android_id") ?: ""

    private fun versionName(context: Context): String = try {
        context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: ""
    } catch (t: Throwable) {
        ""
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
