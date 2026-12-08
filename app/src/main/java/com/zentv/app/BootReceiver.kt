package com.zentv.app

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.zentv.app.data.AutoStartMode
import com.zentv.app.data.PlaybackSettings

/**
 * 电视端开机自启广播接收器：仅在用户在设置里手动开启「开机自启」时拉起播放页。
 */
class BootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action !in BOOT_ACTIONS) return
        if (PlaybackSettings.autoStartMode(context) != AutoStartMode.ON) return
        val launch = Intent(context, PlayerActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        try {
            context.startActivity(launch)
        } catch (t: Throwable) {
            Log.w(TAG, "auto-start blocked by system: ${t.message}")
        }
    }

    private companion object {
        private const val TAG = "YspBoot"
        private val BOOT_ACTIONS = setOf(
            Intent.ACTION_BOOT_COMPLETED,
            "android.intent.action.QUICKBOOT_POWERON",
            "com.htc.intent.action.QUICKBOOT_POWERON",
        )
    }
}
