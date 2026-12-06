package com.yangshipin.player.data

import android.content.Context
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject

data class Channel(
    val name: String,
    val pid: String,
    val cnlid: String,
    val group: String,
)

/**
 * 频道仓库：从 assets/channels.json 加载全部免费频道（缓存一次），
 * 并记住上次观看的频道和上次选的画质，打开 App 直达直播。
 */
object Channels {

    private const val TAG = "YspChannels"
    private const val ASSET_FILE = "channels.json"

    /** 应用自己的偏好文件，节目单的 guid 也存在这里 */
    internal const val PREFS_NAME = "ysp_prefs"

    private const val KEY_LAST_PID = "last_pid"
    private const val KEY_LAST_DEFN = "last_defn"

    /** 清单里没写分组时归到这一组 */
    private const val DEFAULT_GROUP = "其他"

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
        // 同一个 pid 出现两次的话，选台列表里会有两行、换台却只会落到第一行，只留第一条
        val grouped = list.distinctBy { it.pid }.groupBy { it.group }
        val result = ArrayList<Channel>(list.size)
        for (groupChannels in grouped.values) {
            result.addAll(groupChannels)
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
        if (pid.isEmpty() || pid == lastPid(context)) return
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

    /**
     * 上次选的画质档位，没选过就是默认档。
     *
     * 画质清单是服务端按频道下发的，这里存的档位别的频道不一定有；
     * 请求一个没有的档位，服务端不报错，会自己回退到有的档位。
     */
    fun lastDefn(context: Context): String =
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_LAST_DEFN, null)
            ?: YspClient.DEFAULT_DEFN

    fun saveLastDefn(context: Context, fn: String) {
        if (fn.isEmpty() || fn == lastDefn(context)) return
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_LAST_DEFN, fn)
            .apply()
    }

    private fun loadFromAssets(context: Context): List<Channel> {
        return try {
            val raw = context.assets.open(ASSET_FILE).bufferedReader().use { it.readText() }
            val array = JSONArray(raw)
            val result = ArrayList<Channel>(array.length())
            for (i in 0 until array.length()) {
                val item = array.optJSONObject(i) ?: continue
                // 一条坏数据只丢这一条，不能让整份清单退回只剩 CCTV1
                val channel = parseChannel(item)
                if (channel == null) {
                    Log.e(TAG, "bad channel #$i in $ASSET_FILE, skipped")
                } else {
                    result.add(channel)
                }
            }
            if (result.isEmpty()) FALLBACK else result
        } catch (e: Exception) {
            Log.e(TAG, "failed to load $ASSET_FILE", e)
            FALLBACK
        }
    }

    /**
     * pid 和 cnlid 会原样拼进取流地址（不做 URL 编码），所以只认纯数字；
     * 名字、分组只是显示用，去掉首尾空白即可。
     */
    private fun parseChannel(item: JSONObject): Channel? {
        val name = item.optString("name").trim()
        val pid = item.optString("pid").trim()
        // 旧数据里的字段名，是同一个值
        val cnlid = item.optString("cnlid").trim().ifBlank { item.optString("streamId").trim() }
        val group = item.optString("group").trim().ifBlank { DEFAULT_GROUP }
        val idsAreNumeric = (pid + cnlid).all { it in '0'..'9' }
        return if (name.isEmpty() || pid.isEmpty() || cnlid.isEmpty() || !idsAreNumeric) {
            null
        } else {
            Channel(name, pid, cnlid, group)
        }
    }
}
