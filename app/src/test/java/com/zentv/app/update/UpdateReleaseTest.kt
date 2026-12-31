package com.zentv.app.update

import android.content.pm.PackageInstaller
import com.sun.net.httpserver.HttpServer
import com.zentv.app.data.Http
import java.io.File
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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
        assertNull(UpdateReleaseParser.digestFor(sums, ""))

        // 二进制模式 * 前缀、大写十六进制、Tab 分隔、非法长度/非 hex 字符
        val variants = """
            ${"A".repeat(64)} *ZenTV-v0.6.4-universal.apk
            ${"c".repeat(64)}	ZenTV-v0.6.4-arm64-v8a.apk  
            ${"g".repeat(64)}  bad-hex.apk
            ${"a".repeat(63)}  short-hex.apk
            ${"a".repeat(65)}  long-hex.apk
        """.trimIndent()
        assertEquals("a".repeat(64), UpdateReleaseParser.digestFor(variants, "ZenTV-v0.6.4-universal.apk"))
        assertEquals("c".repeat(64), UpdateReleaseParser.digestFor(variants, "ZenTV-v0.6.4-arm64-v8a.apk"))
        assertNull(UpdateReleaseParser.digestFor(variants, "bad-hex.apk"))
        assertNull(UpdateReleaseParser.digestFor(variants, "short-hex.apk"))
        assertNull(UpdateReleaseParser.digestFor(variants, "long-hex.apk"))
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

        // 流式遍历找齐两个架构后立即短路，不继续扫描后续条目
        val lazyEntries = sequence {
            yield(classes)
            yield(arm64)
            yield(arm32)
            error("should short-circuit once both ABIs are found")
        }.asIterable()
        assertEquals(InstalledVariant.UNIVERSAL, InstalledVariant.fromLibEntries(lazyEntries))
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

    @Test
    fun semVerOrdersStableAbovePrereleaseAndIgnoresBuildMetadata() {
        assertTrue(SemVer.isNewer("0.6.4", "0.6.4-beta"))
        assertFalse(SemVer.isNewer("0.6.4-beta", "0.6.4"))
        assertTrue(SemVer.compare("0.6.4-tampered", "0.6.4") < 0)
        assertTrue(SemVer.compare("0.6.4-", "0.6.4") < 0)
        assertEquals(0, SemVer.compare("0.6.4+2026-12-29", "0.6.4"))
        assertEquals(0, SemVer.compare("  V0.6.4  ", "v0.6.4"))
        assertTrue(SemVer.compare("0.6.4-alpha", "0.6.4-beta") < 0)
        assertTrue(SemVer.compare("0.6.4-beta.2", "0.6.4-beta.10") < 0)
        assertTrue(SemVer.compare("0.6.4-1", "0.6.4-alpha") < 0)
        assertTrue(SemVer.compare("0.6.4-beta", "0.6.4-beta.1") < 0)
        assertEquals(0, SemVer.compare("0.6.4-beta", "0.6.4-beta"))
        assertNotNull(UpdateReleaseParser.parse(releaseJson, "0.6.4-beta", InstalledVariant.ARM64))
    }

    @Test
    fun apkVerifierMatchesSingleMultiAndRotatedSigners() {
        assertTrue(ApkVerifier.signersMatch(setOf("A"), setOf("A")))
        assertFalse(ApkVerifier.signersMatch(setOf("B"), setOf("A")))
        assertFalse(ApkVerifier.signersMatch(emptySet<String>(), setOf("A")))
        assertFalse(ApkVerifier.signersMatch(setOf("A"), emptySet()))

        // 多签必须证书集合完全相等，仅部分交集或单/多签混用都必须拒收
        assertTrue(ApkVerifier.signersMatch(setOf("A", "B"), setOf("A", "B")))
        assertFalse(ApkVerifier.signersMatch(setOf("A", "C"), setOf("A", "B")))
        assertFalse(ApkVerifier.signersMatch(setOf("A"), setOf("A", "B")))
        assertFalse(ApkVerifier.signersMatch(setOf("A", "B"), setOf("A")))

        // 单签证书轮换（以及 API 28 archive 退回旧证书对上已装轮换历史）
        assertTrue(
            ApkVerifier.signersMatch(
                archiveSigners = setOf("B"),
                installedSigners = setOf("A"),
                archiveHistory = setOf("A", "B"),
                installedHistory = setOf("A"),
            ),
        )
        assertTrue(
            ApkVerifier.signersMatch(
                archiveSigners = setOf("A"),
                installedSigners = setOf("B"),
                archiveHistory = setOf("A"),
                installedHistory = setOf("A", "B"),
            ),
        )
        assertFalse(
            ApkVerifier.signersMatch(
                archiveSigners = setOf("C"),
                installedSigners = setOf("B"),
                archiveHistory = setOf("C"),
                installedHistory = setOf("A", "B"),
            ),
        )
    }

    @Test
    fun apkVerifierSha256ProducesLowercaseHex() {
        val emptyFile = File.createTempFile("zentv-sha-empty", ".tmp")
        val abcFile = File.createTempFile("zentv-sha-abc", ".tmp")
        try {
            abcFile.writeText("abc")
            assertEquals(
                "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
                ApkVerifier.sha256(emptyFile),
            )
            assertEquals(
                "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
                ApkVerifier.sha256(abcFile),
            )
        } finally {
            emptyFile.delete()
            abcFile.delete()
        }
    }

    @Test
    fun checkNowClearsStalePendingStateWhenCacheEvicted() {
        val missingApk = File(System.getProperty("java.io.tmpdir"), "zentv-missing-${System.nanoTime()}.apk")
        try {
            setUpdateField("state", UpdateManager.State.ReadyToInstall("0.7.4"))
            setUpdateField("pendingApk", missingApk)
            setUpdateField("activeSessionId", 42)
            atomicFlag("downloading").set(false)
            atomicFlag("installing").set(false)

            // 缓存包被回收后按确定进入 checkNow：必须解除 ReadyToInstall 死锁并清空陈旧引用
            UpdateManager.activate()
            assertEquals(UpdateManager.State.Idle, UpdateManager.current)
            assertNull(getUpdateField("pendingApk"))
            assertFalse(UpdateManager.isActiveSession(42))

            // PermissionRequired 下同样允许手动 checkNow 解除挂起态
            setUpdateField("state", UpdateManager.State.PermissionRequired)
            setUpdateField("pendingApk", missingApk)
            setUpdateField("activeSessionId", 43)
            UpdateManager.checkNow()
            assertEquals(UpdateManager.State.Idle, UpdateManager.current)
            assertNull(getUpdateField("pendingApk"))
            assertFalse(UpdateManager.isActiveSession(43))

            // 真正正在下载或提交安装会话期间，checkNow 绝不破坏状态
            setUpdateField("state", UpdateManager.State.ReadyToInstall("0.7.4"))
            setUpdateField("activeSessionId", 44)
            atomicFlag("installing").set(true)
            UpdateManager.checkNow()
            assertEquals(UpdateManager.State.ReadyToInstall("0.7.4"), UpdateManager.current)
            assertTrue(UpdateManager.isActiveSession(44))
        } finally {
            resetUpdateManager()
        }
    }

    @Test
    fun takePendingApkOrClearDropsEvictedFileAndKeepsExistingFile() {
        val realApk = File.createTempFile("zentv-pending", ".apk")
        val missingApk = File(System.getProperty("java.io.tmpdir"), "zentv-evicted-${System.nanoTime()}.apk")
        try {
            setUpdateField("pendingApk", realApk)
            assertEquals(realApk, UpdateManager.takePendingApkOrClear())

            setUpdateField("pendingApk", missingApk)
            assertNull(UpdateManager.takePendingApkOrClear())
            assertNull(getUpdateField("pendingApk"))
        } finally {
            realApk.delete()
            resetUpdateManager()
        }
    }

    @Test
    fun installResultIgnoresStaleAndDuplicateSessionIds() {
        try {
            setUpdateField("state", UpdateManager.State.ReadyToInstall("0.7.4"))
            setUpdateField("activeSessionId", 100)

            // 旧会话或非法 id 的迟到广播不能冲掉当前安装状态
            UpdateManager.onInstallResult(99, PackageInstaller.STATUS_FAILURE_ABORTED, "old")
            UpdateManager.onInstallResult(UpdateManager.INVALID_SESSION_ID, PackageInstaller.STATUS_FAILURE, null)
            assertEquals(UpdateManager.State.ReadyToInstall("0.7.4"), UpdateManager.current)
            assertTrue(UpdateManager.isActiveSession(100))

            // 匹配当前会话 id 才更新状态并清掉 activeSessionId
            UpdateManager.onInstallResult(100, PackageInstaller.STATUS_FAILURE_ABORTED, null)
            assertEquals(UpdateManager.State.Failed("已取消更新"), UpdateManager.current)
            assertFalse(UpdateManager.isActiveSession(100))

            // 同一会话重复广播不再覆盖后续状态
            setUpdateField("state", UpdateManager.State.Idle)
            UpdateManager.onInstallResult(100, PackageInstaller.STATUS_FAILURE, null)
            assertEquals(UpdateManager.State.Idle, UpdateManager.current)
        } finally {
            resetUpdateManager()
        }
    }

    @Test
    fun sumsDownloadEnforcesHttpsOnPlaintextAndRedirects() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val dest = File.createTempFile("zentv-sums", ".tmp")
        try {
            val port = server.address.port
            server.createContext("/sums") { ex ->
                val bytes = "deadbeef  ZenTV.apk\n".toByteArray()
                ex.sendResponseHeaders(200, bytes.size.toLong())
                ex.responseBody.use { it.write(bytes) }
            }
            server.createContext("/redirect") { ex ->
                ex.responseHeaders.add("Location", "http://127.0.0.1:$port/sums")
                ex.sendResponseHeaders(302, -1)
                ex.close()
            }
            server.start()

            val redirectErr = runCatching {
                Http.download(
                    url = "http://127.0.0.1:$port/redirect",
                    dest = dest,
                    requireHttps = true,
                )
            }.exceptionOrNull()
            assertTrue(redirectErr is Http.HttpException)

            val getRedirectErr = runCatching {
                Http.get(
                    url = "http://127.0.0.1:$port/redirect",
                    requireHttps = true,
                )
            }.exceptionOrNull()
            assertTrue(getRedirectErr is Http.HttpException)

            val getPlainErr = runCatching {
                Http.get(
                    url = "http://127.0.0.1:$port/sums",
                    requireHttps = true,
                )
            }.exceptionOrNull()
            assertTrue(getPlainErr is Http.HttpException)

            assertEquals("deadbeef  ZenTV.apk\n", Http.get("http://127.0.0.1:$port/sums", maxBytes = 64))
            val overflowErr = runCatching {
                Http.get("http://127.0.0.1:$port/sums", maxBytes = 8)
            }.exceptionOrNull()
            assertNotNull(overflowErr)
        } finally {
            server.stop(0)
            dest.delete()
        }
    }

    @Test
    fun updateBadgeOnlyShowsForActionableUpdateStates() {
        assertTrue(UpdateManager.State.Available("0.9.0").showsBadge)
        assertTrue(UpdateManager.State.ReadyToInstall("0.9.0").showsBadge)
        assertTrue(UpdateManager.State.PermissionRequired.showsBadge)

        assertFalse(UpdateManager.State.Idle.showsBadge)
        assertFalse(UpdateManager.State.Checking.showsBadge)
        assertFalse(UpdateManager.State.UpToDate.showsBadge)
        assertFalse(UpdateManager.State.Downloading(42).showsBadge)
        assertFalse(UpdateManager.State.Failed("检查失败").showsBadge)
    }

    private fun setUpdateField(name: String, value: Any?) {
        val field = UpdateManager::class.java.getDeclaredField(name)
        field.isAccessible = true
        field.set(UpdateManager, value)
    }

    private fun getUpdateField(name: String): Any? {
        val field = UpdateManager::class.java.getDeclaredField(name)
        field.isAccessible = true
        return field.get(UpdateManager)
    }

    private fun atomicFlag(name: String): AtomicBoolean =
        getUpdateField(name) as AtomicBoolean

    private fun resetUpdateManager() {
        setUpdateField("state", UpdateManager.State.Idle)
        setUpdateField("release", null)
        setUpdateField("pendingApk", null)
        setUpdateField("appContext", null)
        setUpdateField("listener", null)
        setUpdateField("activeSessionId", UpdateManager.INVALID_SESSION_ID)
        atomicFlag("checking").set(false)
        atomicFlag("downloading").set(false)
        atomicFlag("installing").set(false)
    }
}
