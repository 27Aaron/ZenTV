package com.yangshipin.player.ckey

import android.annotation.TargetApi
import android.content.ComponentName
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo
import android.content.pm.ChangedPackages
import android.content.pm.FeatureInfo
import android.content.pm.InstrumentationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.content.pm.PermissionGroupInfo
import android.content.pm.PermissionInfo
import android.content.pm.ProviderInfo
import android.content.pm.ResolveInfo
import android.content.pm.ServiceInfo
import android.content.pm.SharedLibraryInfo
import android.content.pm.Signature
import android.content.pm.VersionedPackage
import android.content.res.Resources
import android.content.res.XmlResourceParser
import android.graphics.Rect
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.os.Build
import android.os.UserHandle
import android.util.Base64

/**
 * 包管理器：对外报服务方登记的身份（包名 + 签名），其余接口一律转发给系统。
 *
 * cKey 引擎会查登记包名对应的签名，对不上就取不到流。
 * 任何接口都不能往外抛异常：引擎调到这里时带着没处理的异常往下跑，整个进程会被 ART 直接 abort。
 * 所以转发失败一律按 Throwable 吞掉，回安全默认值。
 */
@Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
class IdentityPm(private val real: PackageManager, private val appPackage: String) : PackageManager() {

    companion object {
        /** 服务方登记的签名（含尾部填充字节，参与 cKey 682 校验，不能裁） */
        private val SERVICE_SIGNATURE_BYTES: ByteArray = Base64.decode(SIGNATURE_BASE64, Base64.DEFAULT)

        private val CACHED_SIGNATURE: Signature? by lazy {
            try {
                Signature(SERVICE_SIGNATURE_BYTES)
            } catch (_: Throwable) {
                null
            }
        }

        private const val SIGNATURE_BASE64 =
            "MIIDXzCCAkegAwIBAgIIeV0ZG/SBcJIwDQYJKoZIhvcNAQEMBQAwXTELMAkGA1UEBhMCQ04xEDAOBgNVBAgTB0JlaWppbmcx" +
            "EDAOBgNVBAcTB0JlaWppbmcxDDAKBgNVBAoTA2RldjEMMAoGA1UECxMDZGV2MQ4wDAYDVQQDEwVZc3BUdjAgFw0yNjEwMjcx" +
            "NTM2MDFaGA8yMDU0MDMxNDE1MzYwMVowXTELMAkGA1UEBhMCQ04xEDAOBgNVBAgTB0JlaWppbmcxEDAOBgNVBAcTB0JlaWpp" +
            "bmcxDDAKBgNVBAoTA2RldjEMMAoGA1UECxMDZGV2MQ4wDAYDVQQDEwVZc3BUdjCCASIwDQYJKoZIhvcNAQEBBQADggEPADCC" +
            "AQoCggEBAKPpf3m0i/7zGsvOUEAZJ/Dhz+DXnKdEud89/eYG8a+zvsKq9JkB1b+vpvlSbBRufF6xME8RQq1JwIerxy/Aiaw2" +
            "R7hd0vGTP95eYwKnyMmc6BbiWemrZM6U+ffYJiGLaESQcYfa6ftpO1SLRuMzCsrwJb+OD4PTrUGhUgeOORZjzUM2hMKhWrfZ" +
            "IPHDvvONRyIxoBZViq80NGgOYBoqzo+uS7rDbS4J+mcWdmTPgd1MyqQZ5hsp9cKvHfv92ZxsMEpFHgYqJ//LZkkaVGWrWK2l" +
            "5LDoa3ICoU+6aUTKg8xZeK5NoYDrCaLrYVEVdjYMBOFPcxRsX1yRXhMokJzXbXsCAwEAAaMhMB8wHQYDVR0OBBYEFMn01jTR" +
            "sPgQJ25Isa6JeSHXCMhZMA0GCSqGSIb3DQEBDAUAA4IBAQCZkgThmHpTnhPmJrYW5KUNBPPaLzsXdr4xe4pyRTZfoWEYd48+" +
            "X79zEmZ/U8lVjuAl7SG+kRzjkvZ7DJp8SGfVdLWpCGA75Xe9HEyZNYiUjg1gnE+9RLGhrr3+1quBBzivNGswBo9ksZ9Z5w5T" +
            "HTIvxyiwvfFbf/+/SSyo1yi6/DjORV3DyO+KEI4js1H+BhugYPER8p/uVjIm28vqz5wCATa2H6Yo+j5RB/XqmEpRLMR4iZ+l" +
            "qBqeO3rL3IvG9n/EJ8yz8Qu5D+gh5YhIgL8HZOUUjcKN2agWG2YJ0jGD1GTUy1/Md7Rdz9aQdiJT8oXuZS4b7RxgZYtAdyuC" +
            "eVkaAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA" +
            "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA" +
            "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA" +
            "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA" +
            "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA" +
            "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA" +
            "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA" +
            "AAAAAAAAAA=="
    }

    private inline fun <T> safe(fallback: () -> T, block: () -> T): T =
        try {
            block()
        } catch (_: Throwable) {
            fallback()
        }

    private inline fun safeUnit(block: () -> Unit) {
        try {
            block()
        } catch (_: Throwable) {
        }
    }

    override fun getPackageInfo(packageName: String, flags: Int): PackageInfo {
        // 不管问的是哪个包名，一律回本应用的 PackageInfo，只把包名和签名换成服务方的
        val info = safe({ PackageInfo() }) { real.getPackageInfo(appPackage, flags) }
        info.packageName = IdentityContext.SERVICE_PKG
        info.applicationInfo?.packageName = IdentityContext.SERVICE_PKG
        CACHED_SIGNATURE?.let { sig -> safeUnit { info.signatures = arrayOf(sig) } }
        return info
    }

    @TargetApi(Build.VERSION_CODES.O)
    override fun getPackageInfo(versionedPackage: VersionedPackage, flags: Int): PackageInfo =
        safe({ PackageInfo().apply { packageName = IdentityContext.SERVICE_PKG } }) {
            getPackageInfo(versionedPackage.packageName, flags)
        }

    override fun getApplicationInfo(packageName: String, flags: Int): ApplicationInfo {
        val queryPkg = if (packageName == IdentityContext.SERVICE_PKG) appPackage else packageName
        return safe({ ApplicationInfo() }) {
            real.getApplicationInfo(queryPkg, flags).apply {
                if (packageName == IdentityContext.SERVICE_PKG) this.packageName = IdentityContext.SERVICE_PKG
            }
        }
    }

    override fun addPermission(permissionInfo: PermissionInfo): Boolean = safe({ false }) { real.addPermission(permissionInfo) }
    override fun addPermissionAsync(permissionInfo: PermissionInfo): Boolean = safe({ false }) { real.addPermissionAsync(permissionInfo) }
    @TargetApi(Build.VERSION_CODES.O)
    override fun canRequestPackageInstalls(): Boolean = safe({ false }) { real.canRequestPackageInstalls() }
    override fun canonicalToCurrentPackageNames(packageNames: Array<String>): Array<String>? = safe({ emptyArray() }) { real.canonicalToCurrentPackageNames(packageNames) }
    override fun checkPermission(permName: String, pkgName: String): Int = safe({ 0 }) { real.checkPermission(permName, pkgName) }
    override fun checkSignatures(pkgName1: String, pkgName2: String): Int = safe({ 0 }) { real.checkSignatures(pkgName1, pkgName2) }
    override fun checkSignatures(pkgName1: Int, pkgName2: Int): Int = safe({ 0 }) { real.checkSignatures(pkgName1, pkgName2) }
    override fun currentToCanonicalPackageNames(packageNames: Array<String>): Array<String>? = safe({ emptyArray() }) { real.currentToCanonicalPackageNames(packageNames) }
    override fun getActivityBanner(bannerName: ComponentName): Drawable? = safe({ null }) { real.getActivityBanner(bannerName) }
    override fun getActivityBanner(bannerName: Intent): Drawable? = safe({ null }) { real.getActivityBanner(bannerName) }
    override fun getActivityIcon(iconName: ComponentName): Drawable = safe({ ColorDrawable() }) { real.getActivityIcon(iconName) }
    override fun getActivityIcon(iconName: Intent): Drawable = safe({ ColorDrawable() }) { real.getActivityIcon(iconName) }
    override fun getActivityInfo(componentName: ComponentName, flags: Int): ActivityInfo = safe({ ActivityInfo() }) { real.getActivityInfo(componentName, flags) }
    override fun getActivityLogo(logoName: ComponentName): Drawable? = safe({ null }) { real.getActivityLogo(logoName) }
    override fun getActivityLogo(logoName: Intent): Drawable? = safe({ null }) { real.getActivityLogo(logoName) }
    override fun getAllPermissionGroups(flags: Int): List<PermissionGroupInfo> = safe({ emptyList() }) { real.getAllPermissionGroups(flags) }
    override fun getApplicationBanner(bannerName: ApplicationInfo): Drawable? = safe({ null }) { real.getApplicationBanner(bannerName) }
    override fun getApplicationBanner(bannerName: String): Drawable? = safe({ null }) { real.getApplicationBanner(bannerName) }
    override fun getApplicationEnabledSetting(packageName: String): Int = safe({ 0 }) { real.getApplicationEnabledSetting(packageName) }
    override fun getApplicationIcon(iconName: ApplicationInfo): Drawable = safe({ ColorDrawable() }) { real.getApplicationIcon(iconName) }
    override fun getApplicationIcon(iconName: String): Drawable = safe({ ColorDrawable() }) { real.getApplicationIcon(iconName) }
    override fun getApplicationLabel(applicationInfo: ApplicationInfo): CharSequence = safe({ "" }) { real.getApplicationLabel(applicationInfo) }
    override fun getApplicationLogo(logoName: ApplicationInfo): Drawable? = safe({ null }) { real.getApplicationLogo(logoName) }
    override fun getApplicationLogo(logoName: String): Drawable? = safe({ null }) { real.getApplicationLogo(logoName) }
    @TargetApi(Build.VERSION_CODES.O)
    override fun getChangedPackages(flags: Int): ChangedPackages? = safe({ null }) { real.getChangedPackages(flags) }
    override fun getComponentEnabledSetting(componentName: ComponentName): Int = safe({ 0 }) { real.getComponentEnabledSetting(componentName) }
    override fun getDefaultActivityIcon(): Drawable = safe({ ColorDrawable() }) { real.getDefaultActivityIcon() }
    override fun getDrawable(resName: String, flags: Int, applicationInfo: ApplicationInfo?): Drawable? = safe({ null }) { real.getDrawable(resName, flags, applicationInfo) }
    override fun getInstalledApplications(flags: Int): List<ApplicationInfo> = safe({ emptyList() }) { real.getInstalledApplications(flags) }
    override fun getInstalledPackages(flags: Int): List<PackageInfo> = safe({ emptyList() }) { real.getInstalledPackages(flags) }
    override fun getInstallerPackageName(packageName: String): String? = safe({ null }) { real.getInstallerPackageName(packageName) }
    @TargetApi(Build.VERSION_CODES.O)
    override fun getInstantAppCookie(): ByteArray = safe({ ByteArray(0) }) { real.getInstantAppCookie() }
    @TargetApi(Build.VERSION_CODES.O)
    override fun getInstantAppCookieMaxBytes(): Int = safe({ 0 }) { real.getInstantAppCookieMaxBytes() }
    override fun getInstrumentationInfo(componentName: ComponentName, flags: Int): InstrumentationInfo = safe({ InstrumentationInfo() }) { real.getInstrumentationInfo(componentName, flags) }
    override fun getLaunchIntentForPackage(packageName: String): Intent? = safe({ null }) { real.getLaunchIntentForPackage(packageName) }
    override fun getLeanbackLaunchIntentForPackage(packageName: String): Intent? = safe({ null }) { real.getLeanbackLaunchIntentForPackage(packageName) }
    override fun getNameForUid(uid: Int): String? = safe({ null }) { real.getNameForUid(uid) }
    override fun getPackageGids(packageName: String): IntArray? = safe({ intArrayOf() }) { real.getPackageGids(packageName) }
    @TargetApi(Build.VERSION_CODES.N)
    override fun getPackageGids(packageName: String, flags: Int): IntArray? = safe({ intArrayOf() }) { real.getPackageGids(packageName, flags) }
    override fun getPackageInstaller(): PackageInstaller = real.getPackageInstaller()
    @TargetApi(Build.VERSION_CODES.N)
    override fun getPackageUid(packageName: String, flags: Int): Int = safe({ 0 }) { real.getPackageUid(packageName, flags) }
    override fun getPackagesForUid(uid: Int): Array<String>? = safe({ null }) { real.getPackagesForUid(uid) }
    override fun getPackagesHoldingPermissions(packageNames: Array<String>, flags: Int): List<PackageInfo> = safe({ emptyList() }) { real.getPackagesHoldingPermissions(packageNames, flags) }
    override fun getPermissionGroupInfo(packageName: String, flags: Int): PermissionGroupInfo = safe({ PermissionGroupInfo() }) { real.getPermissionGroupInfo(packageName, flags) }
    override fun getPermissionInfo(packageName: String, flags: Int): PermissionInfo? = safe({ null }) { real.getPermissionInfo(packageName, flags) }
    override fun getPreferredActivities(filters: List<IntentFilter>, components: List<ComponentName>, packageName: String?): Int = safe({ 0 }) { real.getPreferredActivities(filters, components, packageName) }
    override fun getPreferredPackages(flags: Int): List<PackageInfo> = safe({ emptyList() }) { real.getPreferredPackages(flags) }
    override fun getProviderInfo(componentName: ComponentName, flags: Int): ProviderInfo = safe({ ProviderInfo() }) { real.getProviderInfo(componentName, flags) }
    override fun getReceiverInfo(componentName: ComponentName, flags: Int): ActivityInfo = safe({ ActivityInfo() }) { real.getReceiverInfo(componentName, flags) }
    override fun getResourcesForActivity(componentName: ComponentName): Resources = safe({ Resources.getSystem() }) { real.getResourcesForActivity(componentName) }
    override fun getResourcesForApplication(applicationInfo: ApplicationInfo): Resources = safe({ Resources.getSystem() }) { real.getResourcesForApplication(applicationInfo) }
    override fun getResourcesForApplication(packageName: String): Resources = safe({ Resources.getSystem() }) { real.getResourcesForApplication(packageName) }
    override fun getServiceInfo(componentName: ComponentName, flags: Int): ServiceInfo = safe({ ServiceInfo() }) { real.getServiceInfo(componentName, flags) }
    @TargetApi(Build.VERSION_CODES.O)
    override fun getSharedLibraries(flags: Int): List<SharedLibraryInfo> = safe({ emptyList() }) { real.getSharedLibraries(flags) }
    override fun getSystemAvailableFeatures(): Array<FeatureInfo> = safe({ emptyArray() }) { real.getSystemAvailableFeatures() }
    override fun getSystemSharedLibraryNames(): Array<String>? = safe({ null }) { real.getSystemSharedLibraryNames() }
    override fun getText(resName: String, flags: Int, applicationInfo: ApplicationInfo?): CharSequence? = safe({ null }) { real.getText(resName, flags, applicationInfo) }
    override fun getUserBadgedDrawableForDensity(drawable: Drawable, user: UserHandle, bounds: Rect?, density: Int): Drawable = safe({ ColorDrawable() }) { real.getUserBadgedDrawableForDensity(drawable, user, bounds, density) }
    override fun getUserBadgedIcon(drawable: Drawable, user: UserHandle): Drawable = safe({ ColorDrawable() }) { real.getUserBadgedIcon(drawable, user) }
    override fun getUserBadgedLabel(label: CharSequence, user: UserHandle): CharSequence = safe({ "" }) { real.getUserBadgedLabel(label, user) }
    override fun getXml(resName: String, flags: Int, applicationInfo: ApplicationInfo?): XmlResourceParser? = safe({ null }) { real.getXml(resName, flags, applicationInfo) }
    override fun hasSystemFeature(packageName: String): Boolean = safe({ false }) { real.hasSystemFeature(packageName) }
    @TargetApi(Build.VERSION_CODES.N)
    override fun hasSystemFeature(packageName: String, flags: Int): Boolean = safe({ false }) { real.hasSystemFeature(packageName, flags) }
    @TargetApi(Build.VERSION_CODES.O)
    override fun isInstantApp(): Boolean = safe({ false }) { real.isInstantApp() }
    @TargetApi(Build.VERSION_CODES.O)
    override fun isInstantApp(packageName: String): Boolean = safe({ false }) { real.isInstantApp(packageName) }
    @TargetApi(Build.VERSION_CODES.M)
    override fun isPermissionRevokedByPolicy(permName: String, pkgName: String): Boolean = safe({ false }) { real.isPermissionRevokedByPolicy(permName, pkgName) }
    override fun isSafeMode(): Boolean = safe({ false }) { real.isSafeMode() }
    override fun queryBroadcastReceivers(intent: Intent, flags: Int): List<ResolveInfo> = safe({ emptyList() }) { real.queryBroadcastReceivers(intent, flags) }
    override fun queryContentProviders(processName: String?, flags: Int, flags2: Int): List<ProviderInfo> = safe({ emptyList() }) { real.queryContentProviders(processName, flags, flags2) }
    override fun queryInstrumentation(packageName: String, flags: Int): List<InstrumentationInfo> = safe({ emptyList() }) { real.queryInstrumentation(packageName, flags) }
    override fun queryIntentActivities(intent: Intent, flags: Int): List<ResolveInfo> = safe({ emptyList() }) { real.queryIntentActivities(intent, flags) }
    override fun queryIntentActivityOptions(componentName: ComponentName?, intents: Array<Intent>?, intent: Intent, flags: Int): List<ResolveInfo> = safe({ emptyList() }) { real.queryIntentActivityOptions(componentName, intents, intent, flags) }
    override fun queryIntentContentProviders(intent: Intent, flags: Int): List<ResolveInfo> = safe({ emptyList() }) { real.queryIntentContentProviders(intent, flags) }
    override fun queryIntentServices(intent: Intent, flags: Int): List<ResolveInfo> = safe({ emptyList() }) { real.queryIntentServices(intent, flags) }
    override fun queryPermissionsByGroup(packageName: String?, flags: Int): List<PermissionInfo> = safe({ emptyList() }) { real.queryPermissionsByGroup(packageName, flags) }
    override fun resolveActivity(intent: Intent, flags: Int): ResolveInfo? = safe({ null }) { real.resolveActivity(intent, flags) }
    override fun resolveContentProvider(packageName: String, flags: Int): ProviderInfo? = safe({ null }) { real.resolveContentProvider(packageName, flags) }
    override fun resolveService(intent: Intent, flags: Int): ResolveInfo? = safe({ null }) { real.resolveService(intent, flags) }
    override fun addPackageToPreferred(packageName: String) = safeUnit { real.addPackageToPreferred(packageName) }
    override fun addPreferredActivity(filter: IntentFilter, flags: Int, components: Array<ComponentName>?, preferred: ComponentName) = safeUnit { real.addPreferredActivity(filter, flags, components, preferred) }
    @TargetApi(Build.VERSION_CODES.O)
    override fun clearInstantAppCookie() = safeUnit { real.clearInstantAppCookie() }
    override fun clearPackagePreferredActivities(packageName: String) = safeUnit { real.clearPackagePreferredActivities(packageName) }
    override fun extendVerificationTimeout(flags: Int, flags2: Int, timeout: Long) = safeUnit { real.extendVerificationTimeout(flags, flags2, timeout) }
    override fun removePackageFromPreferred(packageName: String) = safeUnit { real.removePackageFromPreferred(packageName) }
    override fun removePermission(packageName: String) = safeUnit { real.removePermission(packageName) }
    @TargetApi(Build.VERSION_CODES.O)
    override fun setApplicationCategoryHint(packageName: String, categoryHint: Int) = safeUnit { real.setApplicationCategoryHint(packageName, categoryHint) }
    override fun setApplicationEnabledSetting(packageName: String, newState: Int, flags: Int) = safeUnit { real.setApplicationEnabledSetting(packageName, newState, flags) }
    override fun setComponentEnabledSetting(componentName: ComponentName, newState: Int, flags: Int) = safeUnit { real.setComponentEnabledSetting(componentName, newState, flags) }
    override fun setInstallerPackageName(packageName: String, installerPackageName: String?) = safeUnit { real.setInstallerPackageName(packageName, installerPackageName) }
    @TargetApi(Build.VERSION_CODES.O)
    override fun updateInstantAppCookie(bytes: ByteArray?) = safeUnit { real.updateInstantAppCookie(bytes) }
    override fun verifyPendingInstall(flags: Int, flags2: Int) = safeUnit { real.verifyPendingInstall(flags, flags2) }
}
