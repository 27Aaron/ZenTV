package com.yangshipin.player

data class Channel(
    val name: String,
    val pid: String,
    val streamId: String,
)

/**
 * 频道数据暂时硬编码，后续从 docs/央视频频道地址.md 导入到 assets。
 */
object Channels {
    val ALL = listOf(
        Channel("CCTV1", "600001859", "2024078201"),
        Channel("CCTV2", "600001800", "2024075401"),
        Channel("CCTV13", "600001811", "2029797201"),
        Channel("湖南卫视", "600002475", "2024054803"),
        Channel("东方卫视", "600002483", "2024054503"),
        Channel("北京卫视", "600002309", "2024052703"),
        Channel("浙江卫视", "600002520", "2024054703"),
        Channel("江苏卫视", "600002521", "2024171103"),
    )

    fun indexOfPid(pid: String): Int = ALL.indexOfFirst { it.pid == pid }
}
