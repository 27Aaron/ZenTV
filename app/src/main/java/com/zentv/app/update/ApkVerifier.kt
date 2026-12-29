package com.zentv.app.update

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.Signature
import android.os.Build
import java.io.File
import java.security.MessageDigest

/**
 * 下载完的安装包在交给系统安装器之前先自己核一遍：
 * 包名必须是本应用、versionCode 必须比当前高、签名证书必须和当前应用一致。
 *
 * 签名核验是防「换了个来路的包」的关键：GitHub 上的资产地址由 HTTPS 保护，
 * 但这里再核一次，免得下错文件或者中途被替换后把用户引到系统安装器的失败页。
 */
internal object ApkVerifier {

    class VerificationException(message: String) : Exception(message)

    fun verify(context: Context, apk: File, expectedVersionName: String) {
        val pm = context.packageManager
        val archive = archiveInfo(pm, apk)
            ?: throw VerificationException("安装包读不出来")
        if (archive.packageName != context.packageName) {
            throw VerificationException("安装包不是本应用")
        }
        val installed = installedInfo(pm, context.packageName)
            ?: throw VerificationException("读不到当前版本信息")
        if (versionCodeOf(archive) <= versionCodeOf(installed)) {
            throw VerificationException("新版本号不比当前高")
        }
        if (expectedVersionName.isNotBlank() &&
            SemVer.compare(archive.versionName.orEmpty(), expectedVersionName) != 0
        ) {
            throw VerificationException("安装包版本对不上")
        }
        val archiveSigners = signersOf(archive)
        val installedSigners = signersOf(installed)
        if (!signersMatch(
                archiveSigners = archiveSigners,
                installedSigners = installedSigners,
                archiveHistory = signerHistoryOf(archive, archiveSigners),
                installedHistory = signerHistoryOf(installed, installedSigners),
            )
        ) {
            throw VerificationException("安装包签名和当前应用不一致")
        }
    }

    fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().toHexString()
    }

    internal fun <T> signersMatch(
        archiveSigners: Set<T>,
        installedSigners: Set<T>,
        archiveHistory: Set<T> = archiveSigners,
        installedHistory: Set<T> = installedSigners,
    ): Boolean {
        if (archiveSigners.isEmpty() || installedSigners.isEmpty()) return false
        if (archiveSigners.size > 1 || installedSigners.size > 1) {
            return archiveSigners == installedSigners
        }
        val archiveSigner = archiveSigners.single()
        val installedSigner = installedSigners.single()
        return archiveSigner == installedSigner ||
            archiveSigner in installedHistory ||
            installedSigner in archiveHistory
    }

    @Suppress("DEPRECATION")
    private fun archiveInfo(pm: PackageManager, apk: File): PackageInfo? =
        pm.getPackageArchiveInfo(apk.absolutePath, signatureFlags())

    @Suppress("DEPRECATION")
    private fun installedInfo(pm: PackageManager, packageName: String): PackageInfo? =
        runCatching { pm.getPackageInfo(packageName, signatureFlags()) }.getOrNull()

    @Suppress("DEPRECATION")
    private fun signatureFlags(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            // Android 9 (API 28) AOSP b/119555066：getPackageArchiveInfo 漏判
            // GET_SIGNING_CERTIFICATES，必须同时带 GET_SIGNATURES 才收集证书；
            // Android 10+ 顺带保留仅 v1 签名包的 legacySignatures 兜底。
            PackageManager.GET_SIGNING_CERTIFICATES or PackageManager.GET_SIGNATURES
        } else {
            PackageManager.GET_SIGNATURES
        }

    private fun versionCodeOf(info: PackageInfo): Long =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            info.longVersionCode
        } else {
            @Suppress("DEPRECATION")
            info.versionCode.toLong()
        }

    private fun signersOf(info: PackageInfo): Set<Signature> {
        val certs = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            info.signingInfo?.apkContentsSigners?.takeIf { it.isNotEmpty() }
                ?: legacySignatures(info)
        } else {
            legacySignatures(info)
        }
        return certs?.toSet().orEmpty()
    }

    private fun signerHistoryOf(info: PackageInfo, fallback: Set<Signature>): Set<Signature> {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return fallback
        val signing = info.signingInfo ?: return fallback
        if (signing.hasMultipleSigners()) return fallback
        val history = signing.signingCertificateHistory
        return if (history.isNullOrEmpty()) fallback else history.toSet()
    }

    /** 老系统（以及 API 28 `getPackageArchiveInfo` / 仅 v1 签名包）走这里 */
    @Suppress("DEPRECATION")
    private fun legacySignatures(info: PackageInfo): Array<Signature>? = info.signatures
}
