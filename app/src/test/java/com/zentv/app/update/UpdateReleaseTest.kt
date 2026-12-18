package com.zentv.app.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdateReleaseTest {

    private val releaseJson = """
        {
          "tag_name": "v0.6.4",
          "draft": false,
          "prerelease": false,
          "assets": [
            {
              "name": "SHA256SUMS.txt",
              "browser_download_url": "https://example.com/SHA256SUMS.txt",
              "size": 281
            },
            {
              "name": "ZenTV-v0.6.4-arm64-v8a.apk",
              "browser_download_url": "https://example.com/arm64.apk",
              "size": 1367818
            },
            {
              "name": "ZenTV-v0.6.4-armeabi-v7a.apk",
              "browser_download_url": "https://example.com/arm32.apk",
              "size": 1270237
            },
            {
              "name": "ZenTV-v0.6.4-universal.apk",
              "browser_download_url": "https://example.com/universal.apk",
              "size": 1841074
            }
          ]
        }
    """.trimIndent()

    @Test
    fun versionCompareIsNumericPerSegment() {
        assertTrue(SemVer.isNewer("0.10.0", "0.9.0"))
        assertTrue(SemVer.isNewer("v0.6.4", "0.6.3"))
        assertTrue(SemVer.isNewer("1.0", "0.9.9"))
        assertFalse(SemVer.isNewer("0.6.3", "0.6.3"))
        assertFalse(SemVer.isNewer("0.6.2", "0.6.3"))
        assertEquals(0, SemVer.compare("1.0", "1.0.0"))
    }

    @Test
    fun releaseAssetsMatchInstalledVariant() {
        val arm64 = UpdateReleaseParser.parse(releaseJson, "0.6.3", InstalledVariant.ARM64)
        assertEquals("0.6.4", arm64?.version)
        assertEquals("ZenTV-v0.6.4-arm64-v8a.apk", arm64?.apk?.name)
        assertEquals("https://example.com/arm64.apk", arm64?.apk?.url)
        assertEquals("SHA256SUMS.txt", arm64?.sums?.name)

        val arm32 = UpdateReleaseParser.parse(releaseJson, "0.6.3", InstalledVariant.ARM32)
        assertEquals("ZenTV-v0.6.4-armeabi-v7a.apk", arm32?.apk?.name)
    }

    @Test
    fun universalVariantDownloadsUniversalApk() {
        val universal = UpdateReleaseParser.parse(releaseJson, "0.6.3", InstalledVariant.UNIVERSAL)
        assertEquals("ZenTV-v0.6.4-universal.apk", universal?.apk?.name)
    }

    @Test
    fun missingVariantAssetFallsBackToUniversal() {
        val onlyUniversal = """
            {
              "tag_name": "v0.6.4",
              "assets": [
                {
                  "name": "ZenTV-v0.6.4-universal.apk",
                  "browser_download_url": "https://example.com/universal.apk",
                  "size": 1841074
                }
              ]
            }
        """.trimIndent()
        val release = UpdateReleaseParser.parse(onlyUniversal, "0.6.3", InstalledVariant.ARM64)
        assertEquals("ZenTV-v0.6.4-universal.apk", release?.apk?.name)
    }

    @Test
    fun releaseWithoutMatchingAssetThrows() {
        val missing = """{"tag_name":"v0.6.4","assets":[]}"""
        val error = runCatching {
            UpdateReleaseParser.parse(missing, "0.6.3", InstalledVariant.ARM64)
        }.exceptionOrNull()
        assertTrue(error is UpdateReleaseParser.ReleaseException)
    }

    @Test
    fun sameAndOlderVersionsAreNotUpdates() {
        assertNull(UpdateReleaseParser.parse(releaseJson, "0.6.4", InstalledVariant.ARM64))
        assertNull(UpdateReleaseParser.parse(releaseJson, "0.7.0", InstalledVariant.ARM64))
    }

    @Test
    fun prereleaseIsIgnored() {
        val prerelease = releaseJson.replace("\"prerelease\": false", "\"prerelease\": true")
        assertNull(UpdateReleaseParser.parse(prerelease, "0.6.3", InstalledVariant.ARM64))
    }

    @Test
    fun sha256SumsDigestByFileName() {
        val sums = """
            aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa  ZenTV-v0.6.4-arm64-v8a.apk
            bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb  ZenTV-v0.6.4-universal.apk
        """.trimIndent()
        assertEquals(
            "b".repeat(64),
            UpdateReleaseParser.digestFor(sums, "ZenTV-v0.6.4-universal.apk"),
        )
        assertNull(UpdateReleaseParser.digestFor(sums, "missing.apk"))
        assertNull(UpdateReleaseParser.digestFor("not a sums file", "x.apk"))
    }

    @Test
    fun libEntriesRevealInstalledVariant() {
        val arm64 = "lib/arm64-v8a/libckeygenerator.so"
        val arm32 = "lib/armeabi-v7a/libckeygenerator.so"
        val classes = "classes.dex"

        assertEquals(
            InstalledVariant.ARM64,
            InstalledVariant.fromLibEntries(listOf(classes, arm64)),
        )
        assertEquals(
            InstalledVariant.ARM32,
            InstalledVariant.fromLibEntries(listOf(classes, arm32)),
        )
        assertEquals(
            InstalledVariant.UNIVERSAL,
            InstalledVariant.fromLibEntries(listOf(classes, arm64, arm32)),
        )
    }

    @Test
    fun dueCheckRespectsSuccessThrottleFailureBackoffAndClockJump() {
        val sixHours = UpdateManager.RESUME_CHECK_INTERVAL_MS
        val tenMinutes = UpdateManager.FAILED_CHECK_BACKOFF_MS

        // 从未查过：立即放行
        assertFalse(UpdateManager.shouldSkipDueCheck(0L, 1_000_000L, -1L, 10_000L))
        // 成功检查 6 小时内跳过，满 6 小时放行
        assertTrue(UpdateManager.shouldSkipDueCheck(1_000_000L, 1_000_000L + sixHours - 1L, -1L, 10_000L))
        assertFalse(UpdateManager.shouldSkipDueCheck(1_000_000L, 1_000_000L + sixHours, -1L, 10_000L))
        // 系统时钟往回校准（NTP 修正未来 RTC）：不应永久卡死跳过
        assertFalse(UpdateManager.shouldSkipDueCheck(2_000_000L, 1_000_000L, -1L, 10_000L))
        // 失败只走 10 分钟单调退避，不憋 6 小时
        assertTrue(UpdateManager.shouldSkipDueCheck(0L, 1_000_000L, 50_000L, 50_000L + tenMinutes - 1L))
        assertFalse(UpdateManager.shouldSkipDueCheck(0L, 1_000_000L, 50_000L, 50_000L + tenMinutes))
    }
}
