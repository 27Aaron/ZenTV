package com.yangshipin.player.data

import android.content.Context
import android.util.Log
import org.json.JSONArray

data class Channel(
    val name: String,
    val pid: String,
    val cnlid: String,
    val group: String,
) {
    /** 旧数据里的字段名，是同一个值 */
    val streamId: String get() = cnlid
}

/**
 * 频道仓库：从 assets/channels.json 加载全部免费频道（缓存一次），
 * 并记住上次观看的频道，打开 App 直达直播。
 */
object Channels {

    private const val TAG = "YspChannels"
    private const val ASSET_FILE = "channels.json"
    private const val PREFS_NAME = "ysp_prefs"
    private const val KEY_LAST_PID = "last_pid"

    private val FALLBACK = listOf(
        Channel("CCTV1", "600001859", "2024078201", "央视"),
    )

    @Volatile
    private var cached: List<Channel>? = null

    fun all(context: Context): List<Channel> {
        cached?.let { return it }
        val loaded = orderByGroup(loadFromAssets(context.applicationContext))
        cached = loaded
        return loaded
    }

    /**
     * 按分组归拢：同一组的频道排在一起，组之间按在清单里首次出现的顺序排。
     *
     * 上下键换台按这个列表走，分组不连续会让人从卫视跳回央视。
     * 组内顺序保持清单原样。
     */
    private fun orderByGroup(list: List<Channel>): List<Channel> {
        val grouped = list.groupBy { it.group }
        val result = ArrayList<Channel>(list.size)
        grouped.keys.forEach { group ->
            result.addAll(grouped[group].orEmpty())
        }
        return result
    }

    fun groups(channels: List<Channel>): List<String> =
        channels.map { it.group }.distinct()

    fun indexOfPid(channels: List<Channel>, pid: String): Int =
        channels.indexOfFirst { it.pid == pid }

    fun lastPid(context: Context): String? =
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_LAST_PID, null)

    fun saveLastPid(context: Context, pid: String) {
        if (pid.isEmpty()) return
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_LAST_PID, pid)
            .apply()
    }

    fun findLastOrDefault(context: Context): Channel {
        val list = all(context)
        val pid = lastPid(context)
        return list.firstOrNull { it.pid == pid } ?: list.first()
    }

    private fun loadFromAssets(context: Context): List<Channel> {
        return try {
            val raw = context.assets.open(ASSET_FILE).bufferedReader().use { it.readText() }
            val array = JSONArray(raw)
            val result = ArrayList<Channel>(array.length())
            for (i in 0 until array.length()) {
                val item = array.getJSONObject(i)
                result.add(
                    Channel(
                        name = item.getString("name"),
                        pid = item.getString("pid"),
                        cnlid = item.optString("cnlid").ifBlank { item.getString("streamId") },
                        group = item.optString("group", "其他"),
                    ),
                )
            }
            if (result.isEmpty()) FALLBACK else result
        } catch (e: Exception) {
            Log.e(TAG, "failed to load $ASSET_FILE", e)
            FALLBACK
        }
    }
}
