package com.zentv.app.debug

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.zentv.app.ckey.CKey
import com.zentv.app.data.CatchupClient
import com.zentv.app.data.Channel
import com.zentv.app.data.YspClient

/**
 * 回看实测探针。只在 debug 包里存在。
 *
 * adb 触发（注意：API 26+ 不投递隐式广播，必须显式组件）：
 * ```
 * adb shell am broadcast -n com.zentv.app/.debug.PlaybackProbe \
 *     -a com.zentv.app.PROBE_PLAYBACK --el back_sec 7200
 * ```
 * 可选 extras：`--es pid 600001859`、`--es cnlid 2024078201`。logcat 过滤 `YspProbe`。
 *
 * 依次实测：
 * 1. dlna+pt   —— 现行 DLNA flags(1,0,0) + playbacktime（回看取流）
 * 2. online+pt —— 原版回看通道 flags(0,0,0) + playbacktime
 * 3. dlna-live —— flags(1,0,0) 不带 playbacktime（对照组）
 * 4. catchup   —— 回看节目单（cmdId 24897），并用「回看点所在那档节目」的开始时间再取一次流
 */
class PlaybackProbe : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val pending = goAsync()
        Thread {
            try {
                run(context, intent)
            } catch (t: Throwable) {
                Log.e(TAG, "probe crashed", t)
            } finally {
                CKey.probeFlags = null
                pending.finish()
            }
        }.start()
    }

    private fun run(context: Context, intent: Intent) {
        CKey.prepare(context)
        if (!CKey.ensureReady()) {
            Log.w(TAG, "cKey unavailable: " + (CKey.unavailableReason() ?: "?"))
            return
        }
        val channel = Channel(
            name = "Probe",
            pid = intent.getStringExtra("pid") ?: DEFAULT_PID,
            cnlid = intent.getStringExtra("cnlid") ?: DEFAULT_CNLID,
            group = "probe",
        )
        val backSec = intent.getLongExtra("back_sec", DEFAULT_BACK_SEC)
        val playbacktime = YspClient.serverTime() - backSec
        Log.i(
            TAG,
            "=== probe pid=${channel.pid} cnlid=${channel.cnlid} " +
                "playbacktime=$playbacktime (now-${backSec}s) ===",
        )

        probe("dlna+pt", intArrayOf(1, 0, 0), channel, playbacktime)
        probe("online+pt", intArrayOf(0, 0, 0), channel, playbacktime)
        probe("dlna-live", intArrayOf(1, 0, 0), channel, null)
        probeCatchup(channel, playbacktime)
        Log.i(TAG, "=== probe done ===")
    }

    private fun probe(label: String, flags: IntArray, channel: Channel, playbacktime: Long?) {
        try {
            CKey.probeFlags = flags
            val info = YspClient.resolve(channel, "fhd", playbacktime)
            Log.i(TAG, "[$label] OK defn=${info.defn} url=${info.url}")
        } catch (t: Throwable) {
            Log.w(TAG, "[$label] FAIL ${t.message}")
        }
    }

    /** 回看节目单：解析整张单子，再拿「回看点所在那档节目」的开始时间实测取流。 */
    private fun probeCatchup(channel: Channel, playbacktime: Long) {
        try {
            val guide = CatchupClient(CKey.guid).load(channel.pid, forceRefresh = true)
            Log.i(
                TAG,
                "[catchup] OK pid=${guide.pid} channelFlag=${guide.channelPlayable} " +
                    "server=${guide.serverTimeSec} programs=${guide.programs.size}",
            )
            Log.i(TAG, "[catchup] head=" + guide.programs.take(4).joinToString(" | ") { it.title })
            val covering = guide.programs.lastOrNull { it.covers(playbacktime) }
            if (covering == null) {
                Log.i(TAG, "[catchup] 回看点 $playbacktime 不在任何一档里")
            } else {
                Log.i(TAG, "[catchup] 回看点在「${covering.title}」（${covering.startAt} 起）")
                probe("dlna+prog", intArrayOf(1, 0, 0), channel, covering.startAt)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "[catchup] FAIL ${t.message}")
        }
    }

    companion object {
        private const val TAG = "YspProbe"
        private const val DEFAULT_PID = "600001859"
        private const val DEFAULT_CNLID = "2024078201"
        private const val DEFAULT_BACK_SEC = 7200L
    }
}
