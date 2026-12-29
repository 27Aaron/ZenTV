package com.zentv.app.data

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject

data class Channel(
    val name: String,
    val pid: String,
    val cnlid: String,
    val group: String,
)

/** Android 的 org.json.JSONObject.optString 遇到 JSON null 会返回字面量 "null"，这里统一转成空串。 */
internal fun JSONObject.optNonNullString(key: String): String =
    if (isNull(key)) "" else optString(key)

/** 同上，避免 JSONArray.optString(index) 把 JSON null 变成字面量 "null"。 */
internal fun JSONArray.optNonNullString(index: Int): String =
    if (isNull(index)) "" else optString(index)

/** 共用的应用偏好文件，供频道、播放设置与节目单 guid 统一读写 */
internal fun appPrefs(context: Context): SharedPreferences =
    context.applicationContext.getSharedPreferences(Channels.PREFS_NAME, Context.MODE_PRIVATE)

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
    private const val KEY_TOUCH_GUIDE_SHOWN = "touch_guide_shown"
    private const val KEY_FAVORITE_PIDS = "favorite_pids"

    /** 清单里没写分组时归到这一组 */
    internal const val DEFAULT_GROUP = "其他"

    internal val FALLBACK = listOf(
        Channel("CCTV1", "600001859", "2024078201", "央视"),
    )

    @Volatile
    private var cached: List<Channel>? = null

    @Volatile
    private var cachedFavorites: List<String>? = null

    fun all(context: Context): List<Channel> {
        cached?.let { return it }
        synchronized(this) {
            cached?.let { return it }
            return orderByGroup(loadFromAssets(context.applicationContext)).also { cached = it }
        }
    }

    /**
     * 按分组归拢：同一组的频道排在一起，组之间按在清单里首次出现的顺序排。
     *
     * 上下键换台按这个列表走，分组不连续会让人从卫视跳回央视。
     * 组内顺序保持清单原样。
     */
    internal fun orderByGroup(list: List<Channel>): List<Channel> =
        // 同一个 pid 出现两次，选台列表里会有两行、换台却只落到第一行，只留第一条
        list.distinctBy { it.pid }.groupBy { it.group }.values.flatten()

    fun groups(channels: List<Channel>): List<String> =
        channels.map { it.group }.distinct()

    fun indexOfPid(channels: List<Channel>, pid: String): Int =
        channels.indexOfFirst { it.pid == pid }

    fun lastPid(context: Context): String? =
        appPrefs(context).getString(KEY_LAST_PID, null)

    fun saveLastPid(context: Context, pid: String) {
        if (pid.isEmpty()) return
        val prefs = appPrefs(context)
        if (pid == prefs.getString(KEY_LAST_PID, null)) return
        prefs.edit().putString(KEY_LAST_PID, pid).apply()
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
        appPrefs(context)
            .getString(KEY_LAST_DEFN, null)
            ?.let { YspClient.normalizeDefn(it) }
            ?: YspClient.DEFAULT_DEFN

    fun saveLastDefn(context: Context, fn: String) {
        val normalized = YspClient.normalizeDefn(fn)
        val prefs = appPrefs(context)
        val current = prefs.getString(KEY_LAST_DEFN, null)?.let { YspClient.normalizeDefn(it) }
            ?: YspClient.DEFAULT_DEFN
        if (normalized == current) return
        prefs.edit().putString(KEY_LAST_DEFN, normalized).apply()
    }

    /** 手机端第一次的操作提示显示过没有；电视不需要，不会去写这个标记 */
    fun touchGuideShown(context: Context): Boolean =
        appPrefs(context).getBoolean(KEY_TOUCH_GUIDE_SHOWN, false)

    fun markTouchGuideShown(context: Context) {
        appPrefs(context).edit().putBoolean(KEY_TOUCH_GUIDE_SHOWN, true).apply()
    }

    /** 已收藏频道 pid 列表（按收藏先后顺序，去重；内存缓存免每次开抽屉切串分配） */
    fun favoritePids(context: Context): List<String> {
        cachedFavorites?.let { return it }
        synchronized(this) {
            cachedFavorites?.let { return it }
            val raw = appPrefs(context).getString(KEY_FAVORITE_PIDS, null).orEmpty()
            val parsed = if (raw.isEmpty()) emptyList() else raw.split(',').filter { it.isNotEmpty() }.distinct()
            cachedFavorites = parsed
            return parsed
        }
    }

    /** 切换频道收藏状态，返回切换后是否已收藏 */
    fun toggleFavorite(context: Context, pid: String): Boolean {
        if (pid.isEmpty()) return false
        val added: Boolean
        val updated: List<String>
        synchronized(this) {
            val list = favoritePids(context).toMutableList()
            added = if (list.remove(pid)) {
                false
            } else {
                list.add(pid)
                true
            }
            updated = list
            cachedFavorites = updated
        }
        appPrefs(context).edit().putString(KEY_FAVORITE_PIDS, updated.joinToString(",")).apply()
        return added
    }

    private fun loadFromAssets(context: Context): List<Channel> {
        return try {
            val raw = context.assets.open(ASSET_FILE).bufferedReader().use { it.readText() }
            parseChannelsJson(raw)
        } catch (e: Exception) {
            Log.e(TAG, "failed to load $ASSET_FILE", e)
            FALLBACK
        }
    }

    /**
     * 解析分组紧凑格式的频道清单：`{"央视":[["CCTV1","600001859","2024078201"],...],"卫视":[...]}`。
     * 一条坏数据只丢这一条，不能让整份清单退回只剩 CCTV1。
     */
    internal fun parseChannelsJson(raw: String): List<Channel> {
        return try {
            val root = JSONObject(raw)
            val result = ArrayList<Channel>(64)
            val keys = root.keys()
            while (keys.hasNext()) {
                val rawGroup = keys.next()
                val group = rawGroup.trim().ifBlank { DEFAULT_GROUP }
                val list = root.optJSONArray(rawGroup) ?: continue
                for (i in 0 until list.length()) {
                    val tuple = list.optJSONArray(i) ?: continue
                    val channel = parseChannelTuple(tuple, group)
                    if (channel == null) {
                        Log.e(TAG, "bad channel $group#$i in $ASSET_FILE, skipped")
                    } else {
                        result.add(channel)
                    }
                }
            }
            result.ifEmpty { FALLBACK }
        } catch (e: Exception) {
            Log.e(TAG, "failed to parse $ASSET_FILE", e)
            FALLBACK
        }
    }

    /**
     * pid 和 cnlid 会原样拼进取流地址（不做 URL 编码），所以只认纯数字；
     * 名字、分组只是显示用，去掉首尾空白即可。
     */
    internal fun parseChannelTuple(item: JSONArray, group: String): Channel? {
        if (item.length() < 3) return null
        val name = item.optNonNullString(0).trim()
        val pid = item.optNonNullString(1).trim()
        val cnlid = item.optNonNullString(2).trim()
        if (name.isEmpty() || !isDigits(pid) || !isDigits(cnlid)) return null
        return Channel(name, pid, cnlid, group)
    }

    private fun isDigits(s: String): Boolean = s.isNotEmpty() && s.all { it in '0'..'9' }
}
