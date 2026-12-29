package com.zentv.app.update

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import com.zentv.app.BuildConfig
import com.zentv.app.data.Http
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 应用内更新：查 GitHub 最新 release → 按本机装的 ABI 变体下载 → 校验 → 交系统安装器。
 *
 * 状态放在进程里（播放页会重建，下载线程和监听者不能跟着丢）；页面只在 [attach] 时接上回调。
 * 所有状态变化都回到主线程通知，界面那边不用自己切线程。
 *
 * 检查只在冷启动首帧后做一次、回前台时按 6 小时节流再做；手动检查不受节流。
 * 下载和安装都在后台线程，系统安装确认框由 Android 自己弹，应用没有静默安装的能力。
 */
internal object UpdateManager {

    private const val TAG = "YspUpdate"
    private const val PREFS = "ysp_prefs"
    private const val KEY_LAST_CHECK_MS = "update_last_check_ms"
    internal const val RESUME_CHECK_INTERVAL_MS = 6 * 60 * 60 * 1000L
    internal const val FAILED_CHECK_BACKOFF_MS = 10 * 60 * 1000L
    internal const val INVALID_SESSION_ID = -1
    private const val MAX_SUMS_BYTES = 64L * 1024
    private const val UPDATE_DIR = "update"

    /** 更新相关的界面状态 */
    sealed interface State {
        /** 还没查过，或上一次更新流程已经结束 */
        data object Idle : State

        data object Checking : State

        /** 服务端最新版不比当前新 */
        data object UpToDate : State

        data class Available(val version: String) : State

        data class Downloading(val percent: Int) : State

        /** 已经把 APK 交给系统安装器，等用户确认 */
        data class ReadyToInstall(val version: String) : State

        /** 系统里没允许本应用安装应用，需要用户去设置里打开 */
        data object PermissionRequired : State

        data class Failed(val message: String) : State
    }

    private val main = Handler(Looper.getMainLooper())

    @Volatile
    private var state: State = State.Idle

    val current: State get() = state

    /** 解析出来的最新版本；失败时保留上一次的结果，方便直接重试安装 */
    @Volatile
    private var release: UpdateRelease? = null

    /** 已经下载并通过校验、等着安装的 APK */
    @Volatile
    private var pendingApk: File? = null

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var listener: ((State) -> Unit)? = null

    private val checking = AtomicBoolean(false)
    private val downloading = AtomicBoolean(false)
    private val installing = AtomicBoolean(false)

    /** 上次检查失败的单调时钟读数：失败不写 6 小时持久化节流，仅在内存里短暂退避 */
    @Volatile
    private var lastCheckFailedAtMs: Long = -1L

    /** 当前等待系统安装器回调的会话 id，用于拦截旧会话迟到广播 */
    @Volatile
    private var activeSessionId: Int = INVALID_SESSION_ID

    // ---------- 页面接入 ----------

    fun attach(context: Context, onState: (State) -> Unit) {
        appContext = context.applicationContext
        listener = onState
        onState(state)
    }

    fun detach(onState: (State) -> Unit) {
        if (listener === onState) listener = null
    }

    // ---------- 检查 ----------

    /** 冷启动首帧出来后调用：不受 6 小时节流，每次开应用都看一眼 */
    fun checkOnStart() {
        if (isBusyWithInstall()) return
        check()
    }

    /** 回前台顺手看一眼；6 小时内成功查过或刚失败不久就跳过 */
    fun checkIfDue() {
        val context = appContext ?: return
        if (isBusyWithInstall()) return
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val last = prefs.getLong(KEY_LAST_CHECK_MS, 0L)
        if (shouldSkipDueCheck(
                lastSuccessWallMs = last,
                nowWallMs = System.currentTimeMillis(),
                lastFailedMonoMs = lastCheckFailedAtMs,
                nowMonoMs = SystemClock.elapsedRealtime(),
            )
        ) {
            return
        }
        check()
    }

    internal fun shouldSkipDueCheck(
        lastSuccessWallMs: Long,
        nowWallMs: Long,
        lastFailedMonoMs: Long,
        nowMonoMs: Long,
    ): Boolean {
        if (lastSuccessWallMs > 0L) {
            val wallElapsed = nowWallMs - lastSuccessWallMs
            if (wallElapsed in 0L until RESUME_CHECK_INTERVAL_MS) return true
        }
        if (lastFailedMonoMs >= 0L) {
            val failElapsed = nowMonoMs - lastFailedMonoMs
            if (failElapsed in 0L until FAILED_CHECK_BACKOFF_MS) return true
        }
        return false
    }

    private fun isBusyWithInstall(): Boolean =
        downloading.get() || installing.get() || state is State.ReadyToInstall || state == State.PermissionRequired

    /** 用户在设置页按了「检查更新」 */
    fun checkNow() {
        if (downloading.get() || installing.get()) return
        if (state is State.ReadyToInstall || state == State.PermissionRequired) {
            // 挂起态下系统可能已清理缓存包或吞掉确认页，手动检查时先解除陈旧挂起态
            takePendingApkOrClear()
            activeSessionId = INVALID_SESSION_ID
            state = State.Idle
        }
        check()
    }

    private fun check() {
        val context = appContext ?: return
        if (isBusyWithInstall()) return
        if (!checking.compareAndSet(false, true)) return
        postState(State.Checking)
        Thread({
            var nextState: State
            var found: UpdateRelease? = null
            try {
                val body = Http.get(
                    BuildConfig.UPDATE_LATEST_URL,
                    headers = mapOf(
                        "Accept" to "application/vnd.github+json",
                        "User-Agent" to userAgent(context),
                    ),
                )
                markChecked(context)
                lastCheckFailedAtMs = -1L
                val variant = InstalledVariant.detect(context)
                val installed = installedVersion(context)
                found = UpdateReleaseParser.parse(body, installed, variant)
                nextState = if (found == null) {
                    // 升级后自杀进程前可能来不及删旧包；确认已是最新版时顺手清掉更新缓存目录
                    cleanupOldFiles(File(context.cacheDir, UPDATE_DIR), keep = emptySet())
                    State.UpToDate
                } else {
                    State.Available(found.version)
                }
                Log.d(TAG, "check: variant=$variant installed=$installed latest=${found?.version ?: "same"}")
            } catch (t: Throwable) {
                Log.w(TAG, "check failed: ${t.message}")
                lastCheckFailedAtMs = SystemClock.elapsedRealtime()
                nextState = State.Failed("检查更新失败")
            } finally {
                checking.set(false)
            }
            main.post {
                if (isBusyWithInstall()) return@post
                if (nextState !is State.Failed) {
                    val prevVersion = release?.version
                    release = found
                    // 发现已是最新或换了新目标版本时，丢弃旧版本的待安装 APK，防止后续失败时误装旧包
                    if (found == null || found.version != prevVersion) {
                        pendingApk = null
                    }
                }
                setState(nextState)
            }
        }, "update-check").start()
    }

    // ---------- 下载与安装 ----------

    /**
     * 底部提示或设置页按确定时调这里：
     * 有可用版本就下载，权限没给就重试安装，上次卡在失败就重试，其余情况重新检查。
     */
    fun activate() {
        when (state) {
            is State.Available -> downloadAndInstall()
            State.PermissionRequired -> retryInstall()
            is State.ReadyToInstall, is State.Failed -> {
                if (takePendingApkOrClear() != null && release != null) retryInstall() else checkNow()
            }
            is State.Downloading, State.Checking -> Unit
            State.Idle, State.UpToDate -> checkNow()
        }
    }

    fun downloadAndInstall() {
        val context = appContext ?: return
        if (state is State.PermissionRequired && takePendingApkOrClear() != null) {
            retryInstallIfPossible()
            return
        }
        val target = release ?: return
        if (checking.get() || installing.get()) return
        if (!downloading.compareAndSet(false, true)) return
        postState(State.Downloading(0))
        Thread({
            val dir = File(context.cacheDir, UPDATE_DIR).apply { mkdirs() }
            val part = File(dir, "ZenTV-${target.version}.apk.part")
            val apk = File(dir, "ZenTV-${target.version}.apk")
            var failure: String? = null
            var lastPercent = -1
            try {
                cleanupOldFiles(dir, keep = setOf(part.name, apk.name))
                Http.download(
                    url = target.apk.url,
                    dest = part,
                    headers = mapOf("User-Agent" to userAgent(context)),
                    requireHttps = !BuildConfig.DEBUG,
                    onProgress = { done, total ->
                        if (total > 0) {
                            val percent = ((done * 100) / total).toInt().coerceIn(0, 100)
                            if (percent != lastPercent) {
                                lastPercent = percent
                                postState(State.Downloading(percent))
                            }
                        }
                        true
                    },
                )
                verifyDigest(context, part, target)
                ApkVerifier.verify(context, part, target.version)
                if (apk.exists()) apk.delete()
                if (!part.renameTo(apk)) {
                    part.copyTo(apk, overwrite = true)
                    part.delete()
                }
                pendingApk = apk
            } catch (t: Throwable) {
                part.delete()
                Log.w(TAG, "download failed: ${t.message}")
                failure = when (t) {
                    is ApkVerifier.VerificationException -> t.message ?: "更新包校验不通过"
                    is UpdateReleaseParser.ReleaseException -> t.message ?: "更新包校验不通过"
                    else -> "更新下载失败"
                }
            } finally {
                downloading.set(false)
            }
            val message = failure
            main.post {
                if (message != null) {
                    setState(State.Failed(message))
                } else {
                    install(context, apk)
                }
            }
        }, "update-download").start()
    }

    /** 从系统设置授权页回来时调用：权限给上了就接着装；缓存包被清理则自动重下 */
    fun retryInstallIfPossible() {
        val context = appContext ?: return
        if (state != State.PermissionRequired) return
        if (!canInstall(context)) return
        retryOrRedownload(context)
    }

    private fun retryInstall() {
        val context = appContext ?: return
        if (!canInstall(context)) {
            postState(State.PermissionRequired)
            return
        }
        retryOrRedownload(context)
    }

    private fun retryOrRedownload(context: Context) {
        val apk = takePendingApkOrClear()
        if (apk == null) {
            if (release != null) downloadAndInstall() else checkNow()
            return
        }
        install(context, apk)
    }

    internal fun takePendingApkOrClear(): File? {
        val apk = pendingApk
        if (apk != null && apk.isFile) return apk
        pendingApk = null
        return null
    }

    private fun install(context: Context, apk: File) {
        if (!canInstall(context)) {
            postState(State.PermissionRequired)
            return
        }
        if (!installing.compareAndSet(false, true)) return
        Thread({
            val installer = context.packageManager.packageInstaller
            var sessionId = INVALID_SESSION_ID
            var committed = false
            try {
                activeSessionId = INVALID_SESSION_ID
                abandonMySessions(installer)
                val apkSize = apk.length()
                val params = PackageInstaller.SessionParams(
                    PackageInstaller.SessionParams.MODE_FULL_INSTALL,
                ).apply {
                    setAppPackageName(context.packageName)
                    if (apkSize > 0L) setSize(apkSize)
                }
                sessionId = installer.createSession(params)
                installer.openSession(sessionId).use { session ->
                    session.openWrite("base.apk", 0, apkSize).use { out ->
                        apk.inputStream().use { input -> input.copyTo(out) }
                        session.fsync(out)
                    }
                    val result = Intent(context, UpdateInstallReceiver::class.java)
                        .setAction(UpdateInstallReceiver.ACTION_RESULT)
                        .putExtra(PackageInstaller.EXTRA_SESSION_ID, sessionId)
                    val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                        // PackageInstaller 要靠这个 PendingIntent 回传状态，Android 12 起
                        // 必须显式声明可变，否则 commit() 直接报「should come from a mutable PendingIntent」
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                            PendingIntent.FLAG_MUTABLE
                        } else {
                            0
                        }
                    val pending = PendingIntent.getBroadcast(context, sessionId, result, flags)
                    activeSessionId = sessionId
                    session.commit(pending.intentSender)
                    committed = true
                }
                val committedSessionId = sessionId
                val targetVersion = release?.version.orEmpty()
                main.post {
                    if (activeSessionId == committedSessionId) {
                        setState(State.ReadyToInstall(targetVersion))
                    }
                }
            } catch (t: Throwable) {
                if (activeSessionId == sessionId) {
                    activeSessionId = INVALID_SESSION_ID
                }
                if (sessionId != INVALID_SESSION_ID && !committed) {
                    runCatching { installer.abandonSession(sessionId) }
                }
                Log.w(TAG, "install failed: ${t.message}")
                postState(State.Failed("安装没能开始"))
            } finally {
                installing.set(false)
            }
        }, "update-install").start()
    }

    private fun abandonMySessions(installer: PackageInstaller) {
        val sessions = runCatching { installer.mySessions }.getOrNull() ?: return
        for (session in sessions) {
            runCatching { installer.abandonSession(session.sessionId) }
        }
    }

    internal fun isActiveSession(sessionId: Int): Boolean =
        sessionId != INVALID_SESSION_ID && sessionId == activeSessionId

    /** 安装器回调（[UpdateInstallReceiver] 与本对象在同一个进程里） */
    fun onInstallResult(sessionId: Int, status: Int, message: String?) {
        if (!isActiveSession(sessionId)) {
            Log.d(TAG, "ignore stale install result: session=$sessionId status=$status")
            return
        }
        activeSessionId = INVALID_SESSION_ID
        Log.d(TAG, "install result: session=$sessionId status=$status ${message.orEmpty()}")
        when (status) {
            PackageInstaller.STATUS_SUCCESS -> {
                pendingApk?.delete()
                pendingApk = null
                release = null
                postState(State.Idle)
            }
            PackageInstaller.STATUS_FAILURE_ABORTED -> postState(State.Failed("已取消更新"))
            else -> postState(State.Failed("安装失败，请稍后再试"))
        }
    }

    // ---------- 杂项 ----------

    private fun canInstall(context: Context): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.O ||
            context.packageManager.canRequestPackageInstalls()

    private fun postState(next: State) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            setState(next)
        } else {
            main.post { setState(next) }
        }
    }

    private fun setState(next: State) {
        state = next
        Log.d(TAG, "state -> $next")
        listener?.invoke(next)
    }

    private fun markChecked(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putLong(KEY_LAST_CHECK_MS, System.currentTimeMillis())
            .apply()
    }

    private fun installedVersion(context: Context): String =
        runCatching {
            context.packageManager.getPackageInfo(context.packageName, 0).versionName
        }.getOrNull().orEmpty()

    private fun userAgent(context: Context): String = "ZenTV/${installedVersion(context)}"

    private fun verifyDigest(context: Context, apk: File, target: UpdateRelease) {
        val sums = target.sums ?: return
        val requireHttps = !BuildConfig.DEBUG
        if (requireHttps && !sums.url.startsWith("https://", ignoreCase = true)) {
            Log.w(TAG, "sums skipped: non-HTTPS url")
            return
        }
        val sumsFile = File(apk.parentFile ?: File(context.cacheDir, UPDATE_DIR), "SHA256SUMS.txt.tmp")
        val body = try {
            // 复用 Http.download 校验 302 跳转后的最终协议，正式包拒绝降级到明文 HTTP
            Http.download(
                url = sums.url,
                dest = sumsFile,
                headers = mapOf("User-Agent" to userAgent(context)),
                timeoutMs = Http.TIMEOUT_MS,
                maxBytes = MAX_SUMS_BYTES,
                requireHttps = requireHttps,
            )
            sumsFile.readText()
        } catch (t: Throwable) {
            // 校验清单拿不到不拦着安装：签名核验还在，清单只防传输损坏
            Log.w(TAG, "sums unavailable: ${t.message}")
            return
        } finally {
            sumsFile.delete()
        }
        val expected = UpdateReleaseParser.digestFor(body, target.apk.name) ?: return
        if (ApkVerifier.sha256(apk) != expected) {
            throw ApkVerifier.VerificationException("安装包校验不通过")
        }
    }

    /** 旧版本的下载文件不留在缓存里，占地方 */
    private fun cleanupOldFiles(dir: File, keep: Set<String>) {
        dir.listFiles()?.forEach { file ->
            if (file.name !in keep) file.delete()
        }
    }
}
