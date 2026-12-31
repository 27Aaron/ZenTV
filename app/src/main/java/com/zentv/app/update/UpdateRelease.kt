package com.zentv.app.update

import com.zentv.app.data.optNonNullString
import org.json.JSONObject

/** GitHub Release 里挑好的一个安装包 */
internal data class UpdateAsset(
    val name: String,
    val url: String,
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

    private const val SHA256_HEX_LEN = 64

    class ReleaseException(message: String) : Exception(message)

    fun parse(json: String, installedVersion: String, variant: String): UpdateRelease? {
        val root = runCatching { JSONObject(json) }
            .getOrElse { throw ReleaseException("更新信息格式异常") }
        if (root.optBoolean("draft") || root.optBoolean("prerelease")) return null
        val tag = root.optNonNullString("tag_name").trim()
        if (tag.isEmpty()) return null
        val version = tag.removePrefix("v")
        if (!SemVer.isNewer(version, installedVersion)) return null

        val assets = root.optJSONArray("assets") ?: throw ReleaseException("未找到安装包信息")
        val byName = HashMap<String, JSONObject>()
        var index = 0
        while (index < assets.length()) {
            assets.optJSONObject(index)?.let { byName[it.optNonNullString("name")] = it }
            index++
        }

        val apkJson = byName["ZenTV-$tag-$variant.apk"]
            ?: byName["ZenTV-$tag-${InstalledVariant.UNIVERSAL}.apk"]
            ?: throw ReleaseException("暂无适配本机的安装包")
        return UpdateRelease(
            version = version,
            apk = assetOf(apkJson),
            sums = byName["SHA256SUMS.txt"]?.let(::assetOf),
        )
    }

    /** 从 `sha256sum` 格式的清单里取某个文件名的哈希；没有或格式不对返回 null */
    fun digestFor(sums: String, assetName: String): String? {
        if (assetName.isEmpty()) return null
        for (rawLine in sums.lineSequence()) {
            val line = rawLine.trim()
            if (line.length <= SHA256_HEX_LEN || !line[SHA256_HEX_LEN].isWhitespace()) continue
            var nameStart = SHA256_HEX_LEN + 1
            while (nameStart < line.length && line[nameStart].isWhitespace()) nameStart++
            if (nameStart < line.length && line[nameStart] == '*') nameStart++
            if (line.length - nameStart != assetName.length ||
                !line.regionMatches(nameStart, assetName, 0, assetName.length)
            ) {
                continue
            }
            if (!isHex64(line)) return null
            return line.substring(0, SHA256_HEX_LEN).lowercase()
        }
        return null
    }

    private fun isHex64(s: String): Boolean {
        for (i in 0 until SHA256_HEX_LEN) {
            val c = s[i]
            val ok = c in '0'..'9' || c in 'a'..'f' || c in 'A'..'F'
            if (!ok) return false
        }
        return true
    }

    private fun assetOf(json: JSONObject): UpdateAsset {
        val name = json.optNonNullString("name")
        val url = json.optNonNullString("browser_download_url").trim()
        if (name.isEmpty() || !(url.startsWith("https://") || url.startsWith("http://"))) {
            throw ReleaseException("安装包地址无效")
        }
        return UpdateAsset(name, url)
    }
}
