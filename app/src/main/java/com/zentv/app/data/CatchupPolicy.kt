package com.zentv.app.data

import java.util.concurrent.ConcurrentHashMap

/**
 * 频道级回看可用性。2026-12-09 全 53 个频道实测（playbacktime = now - 1h）：
 *
 * - [Status.DRM]：liveinfo `encrypt=2`、m3u8 带 `EXT-X-KEY`（CCTV 的 ChinaDRM），
 *   ZenTV 没有许可，回看流解不了；
 * - [Status.UNAVAILABLE]：liveinfo `iretcode=12`，服务端应版权方要求暂停直播信号，
 *   直播和回看都取不到；
 * - 其余频道：[Status.CLEAR]，明文回看正常。
 *
 * 名单是实测快照，版权会变。运行中看到 `encrypt=2`（[markDrm]）或 `iretcode=12`
 * （[markUnavailable]）也会更新，之后这个频道的节目单入口和进度条拖动都会关掉，
 * 避免用户点进去才失败、或者把 DRM 密文交给解码器花屏。
 */
object CatchupPolicy {

    enum class Status { CLEAR, DRM, UNAVAILABLE }

    private val statusByPid = ConcurrentHashMap<String, Status>(24).apply {
        // CCTV11/12/14/15/16/17、CCTV4K、CCTV16(4K)
        putAll(
            Status.DRM,
            "600001806", // CCTV11
            "600001807", // CCTV12
            "600001809", // CCTV14
            "600001815", // CCTV15
            "600098637", // CCTV16
            "600001810", // CCTV17
            "600002264", // CCTV4K
            "600099502", // CCTV16(4K)
        )
        // CCTV13、CGTN、CGTN 法语/俄语/阿拉伯语/西班牙语/外语纪录
        putAll(
            Status.UNAVAILABLE,
            "600001811", // CCTV13
            "600014550", // CGTN
            "600084704", // CGTN 法语频道
            "600084758", // CGTN 俄语频道
            "600084782", // CGTN 阿拉伯语频道
            "600084744", // CGTN 西班牙语频道
            "600084781", // CGTN 外语纪录频道
        )
    }

    private fun MutableMap<String, Status>.putAll(status: Status, vararg pids: String) {
        for (pid in pids) put(pid, status)
    }

    fun status(pid: String): Status = statusByPid[pid] ?: Status.CLEAR

    /** 这个频道能不能进「节目单」/开始回看：只有明文频道可以 */
    fun canCatchup(pid: String): Boolean = status(pid) == Status.CLEAR

    /** 这个频道的进度条能不能拖动、左右键能不能回看 */
    fun canSeek(pid: String): Boolean = canCatchup(pid)

    /** 回看入口被关掉时给用户的一句话；频道名由调用方拼在前面 */
    fun blockedMessage(pid: String): String = when (status(pid)) {
        Status.DRM, Status.UNAVAILABLE -> "该频道暂不支持回看"
        Status.CLEAR -> ""
    }

    fun markDrm(pid: String) {
        if (pid.isNotEmpty()) statusByPid[pid] = Status.DRM
    }

    fun markUnavailable(pid: String) {
        if (pid.isNotEmpty()) statusByPid[pid] = Status.UNAVAILABLE
    }

    fun markClear(pid: String) {
        if (pid.isNotEmpty()) statusByPid[pid] = Status.CLEAR
    }
}
