package com.zentv.app.update

import org.json.JSONObject

/** GitHub Release 里挑好的一个安装包 */
internal data class UpdateAsset(
    val name: String,
    val url: String,
    val size: Long,
)

/** 解析后的最新版本：版本号、适合本机的安装包，以及可选的 SHA256SUMS 校验文件 */
internal data class UpdateRelease(
    val version: String,
    val apk: UpdateAsset,
    val sums: UpdateAsset?,
)

/**
 * GitHub `/releases/latest` 响应的解析和资产选择。
 *
 * 资产命名由 `.github/workflows/release.yml` 决定：
 * `ZenTV-<tag>-<abi>.apk`、`ZenTV-<tag>-universal.apk`，另有一份 `SHA256SUMS.txt`。
 * 版本不比当前新（包括同版本）返回 null，调用方据此显示「已是最新版本」。
 */
internal object UpdateReleaseParser {

    class ReleaseException(message: String) : Exception(message)

    fun parse(json: String, installedVersion: String, variant: String): UpdateRelease? {
        val root = runCatching { JSONObject(json) }
            .getOrElse { throw ReleaseException("更新信息格式不对") }
        if (root.optBoolean("draft") || root.optBoolean("prerelease")) return null
        val tag = root.optString("tag_name").trim()
        if (tag.isEmpty()) return null
        val version = tag.removePrefix("v")
        if (!SemVer.isNewer(version, installedVersion)) return null

        val assets = root.optJSONArray("assets") ?: throw ReleaseException("更新信息里没有安装包")
        val byName = HashMap<String, JSONObject>()
        var index = 0
        while (index < assets.length()) {
            assets.optJSONObject(index)?.let { byName[it.optString("name")] = it }
            index++
        }

        val apkJson = byName["ZenTV-$tag-$variant.apk"]
            ?: byName["ZenTV-$tag-${InstalledVariant.UNIVERSAL}.apk"]
            ?: throw ReleaseException("新版本没有适合本机的安装包")
        return UpdateRelease(
            version = version,
            apk = assetOf(apkJson),
            sums = byName["SHA256SUMS.txt"]?.let(::assetOf),
        )
    }

    /** 从 `sha256sum` 格式的清单里取某个文件名的哈希；没有或格式不对返回 null */
    fun digestFor(sums: String, assetName: String): String? =
        sums.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .map { it.split(WHITESPACE, limit = 2) }
            .firstOrNull { parts ->
                parts.size == 2 && parts[1].trim().removePrefix("*") == assetName
            }
            ?.firstOrNull()
            ?.lowercase()
            ?.takeIf { it.matches(SHA256_HEX) }

    private fun assetOf(json: JSONObject): UpdateAsset {
        val name = json.optString("name")
        val url = json.optString("browser_download_url").trim()
        if (name.isEmpty() || !(url.startsWith("https://") || url.startsWith("http://"))) {
            throw ReleaseException("安装包地址不对")
        }
        return UpdateAsset(name, url, json.optLong("size", 0L))
    }

    private val WHITESPACE = Regex("\\s+")
    private val SHA256_HEX = Regex("[0-9a-f]{64}")
}
