package com.yangshipin.player.data

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import java.util.UUID

/**
 * 节目单缓存：一次请求覆盖全部频道，服务端给的刷新间隔是 3 分钟。
 *
 * 节目单是锦上添花：取不到、过期都不影响播放，换台链路也不经过这里。
 */
object ProgramGuide {

    private const val TAG = "YspProgram"
    private const val PREFS = "ysp_prefs"
    private const val KEY_GUID = "epg_guid"

    /** 服务端下发的刷新间隔就是 3 分钟 */
    private const val TTL_SEC = 180L

    private val handler = Handler(Looper.getMainLooper())

    @Volatile
    private var programs: Map<String, List<Program>> = emptyMap()

    @Volatile
    private var fetchedAt = 0L

    @Volatile
    private var fetching = false

    /** 数据更新了，在主线程回调，界面自己刷新 */
    var onUpdated: (() -> Unit)? = null

    /** 服务器时间，和节目单里的时间戳同一套时钟 */
    fun nowSec(): Long = System.currentTimeMillis() / 1000 + YspClient.serverOffsetSec

    /** 正在播出的那档 */
    fun current(pid: String, nowSec: Long = nowSec()): Program? {
        val list = programs[pid].orEmpty()
        if (list.isEmpty()) return null
        return list.firstOrNull { nowSec >= it.startAt && nowSec < it.startAt + it.durationSec }
            ?: list.lastOrNull { it.startAt <= nowSec }
    }

    /** 下一档 */
    fun next(pid: String, nowSec: Long = nowSec()): Program? {
        val list = programs[pid].orEmpty()
        return list.firstOrNull { it.startAt > nowSec }
    }

    /** 缓存里还没有、或者已经过期，就重新取一份（后台线程，不阻塞界面） */
    fun refresh(context: Context, pids: List<String>) {
        if (pids.isEmpty()) return
        val now = System.currentTimeMillis() / 1000
        if (fetching) return
        if (fetchedAt > 0 && now - fetchedAt < TTL_SEC) return
        fetching = true
        val guid = guid(context)
        Thread({
            try {
                val result = ProgramClient(guid).fetch(pids)
                programs = result
                fetchedAt = System.currentTimeMillis() / 1000
                handler.post { onUpdated?.invoke() }
            } catch (t: Throwable) {
                Log.w(TAG, "节目单取不到", t)
            } finally {
                fetching = false
            }
        }, "ysp-epg").start()
    }

    /** 设备 id，服务端按它认这台机器 */
    private fun guid(context: Context): String {
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        prefs.getString(KEY_GUID, null)?.let { return it }
        val fresh = UUID.randomUUID().toString().replace("-", "")
        prefs.edit().putString(KEY_GUID, fresh).apply()
        return fresh
    }
}
