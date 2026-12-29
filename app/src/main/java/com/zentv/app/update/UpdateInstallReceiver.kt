package com.zentv.app.update

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import android.util.Log

/**
 * 系统安装器的结果回调。
 *
 * 和播放页放在同一个进程里（清单里指定了 `android:process`），这样 [UpdateManager] 的状态还能接上。
 * 系统需要用户点确认时会先回 [PackageInstaller.STATUS_PENDING_USER_ACTION]，
 * 附带一个确认界面的 Intent，必须由这里拉起来。
 */
class UpdateInstallReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_RESULT) return
        val sessionId = intent.getIntExtra(
            PackageInstaller.EXTRA_SESSION_ID,
            UpdateManager.INVALID_SESSION_ID,
        )
        if (!UpdateManager.isActiveSession(sessionId)) {
            Log.d(TAG, "ignore stale install result: session=$sessionId")
            return
        }
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            val confirm = confirmIntent(intent)
            if (confirm == null) {
                abandonSession(context, sessionId)
                UpdateManager.onInstallResult(sessionId, PackageInstaller.STATUS_FAILURE, null)
                return
            }
            confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            val started = runCatching { context.startActivity(confirm) }.isSuccess
            if (!started) {
                Log.w(TAG, "can't launch install confirm UI")
                abandonSession(context, sessionId)
                UpdateManager.onInstallResult(sessionId, PackageInstaller.STATUS_FAILURE, null)
            }
            return
        }
        UpdateManager.onInstallResult(
            sessionId,
            status,
            intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE),
        )
    }

    private fun abandonSession(context: Context, sessionId: Int) {
        runCatching { context.packageManager.packageInstaller.abandonSession(sessionId) }
    }

    private fun confirmIntent(intent: Intent): Intent? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(Intent.EXTRA_INTENT)
        }

    companion object {
        const val ACTION_RESULT = "com.zentv.app.action.UPDATE_INSTALL_RESULT"
        private const val TAG = "YspUpdate"
    }
}
