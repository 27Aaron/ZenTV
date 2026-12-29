package com.zentv.app.ckey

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
 * 任何接口都不能往外抛异常：引擎调到这里时带着没处理的异常往下跑，
 * 整个进程会被 ART 直接 abort。
 * 所以转发失败一律吞掉 Throwable，回安全默认值。
 */
@Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
class IdentityPm(private val real: PackageManager, private val appPackage: String) : PackageManager() {

    companion object {
        /** 服务方登记的签名（含尾部填充字节，参与 cKey 682 校验，不能裁） */
        private val CACHED_SIGNATURES: Array<Signature>? by lazy {
            try {
                arrayOf(Signature(Base64.decode(SIGNATURE_BASE64, Base64.DEFAULT)))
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

    override fun getPackageInfo(packageName: String, flags: Int): PackageInfo {
        // 不管问的是哪个包名，一律回本应用的 PackageInfo，只把包名和签名换成服务方的
        val info = safe({ PackageInfo() }) { real.getPackageInfo(appPackage, flags) }
        info.packageName = IdentityContext.SERVICE_PKG
        info.applicationInfo?.packageName = IdentityContext.SERVICE_PKG
        CACHED_SIGNATURES?.let { sigs ->
            try {
                info.signatures = sigs
            } catch (_: Throwable) {
            }
        }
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

    // 身份与基础查询：安全转发给系统
    override fun checkPermission(permName: String, pkgName: String): Int = safe({ 0 }) { real.checkPermission(permName, pkgName) }
    override fun checkSignatures(pkgName1: String, pkgName2: String): Int = safe({ 0 }) { real.checkSignatures(pkgName1, pkgName2) }
    override fun checkSignatures(pkgName1: Int, pkgName2: Int): Int = safe({ 0 }) { real.checkSignatures(pkgName1, pkgName2) }
    override fun getInstallerPackageName(packageName: String): String? = safe({ null }) { real.getInstallerPackageName(packageName) }
    override fun getNameForUid(uid: Int): String? = safe({ null }) { real.getNameForUid(uid) }
    override fun getPackageInstaller(): PackageInstaller = real.packageInstaller
    override fun getPackagesForUid(uid: Int): Array<String>? = safe({ null }) { real.getPackagesForUid(uid) }
    override fun hasSystemFeature(packageName: String): Boolean = safe({ false }) { real.hasSystemFeature(packageName) }
    @TargetApi(Build.VERSION_CODES.N)
    override fun hasSystemFeature(packageName: String, flags: Int): Boolean = safe({ false }) { real.hasSystemFeature(packageName, flags) }

    // 其余 UI/图标/偏好/InstantApp 抽象桩不会被引擎调用，直接返回安全默认值（免生成几十张 kept 异常表）
    override fun addPermission(permissionInfo: PermissionInfo): Boolean = false
    override fun addPermissionAsync(permissionInfo: PermissionInfo): Boolean = false
    @TargetApi(Build.VERSION_CODES.O)
    override fun canRequestPackageInstalls(): Boolean = false
    override fun canonicalToCurrentPackageNames(packageNames: Array<String>): Array<String>? = null
    override fun currentToCanonicalPackageNames(packageNames: Array<String>): Array<String>? = null
    override fun getActivityBanner(bannerName: ComponentName): Drawable? = null
    override fun getActivityBanner(bannerName: Intent): Drawable? = null
    override fun getActivityIcon(iconName: ComponentName): Drawable = ColorDrawable()
    override fun getActivityIcon(iconName: Intent): Drawable = ColorDrawable()
    override fun getActivityInfo(componentName: ComponentName, flags: Int): ActivityInfo = ActivityInfo()
    override fun getActivityLogo(logoName: ComponentName): Drawable? = null
    override fun getActivityLogo(logoName: Intent): Drawable? = null
    override fun getAllPermissionGroups(flags: Int): List<PermissionGroupInfo> = emptyList()
    override fun getApplicationBanner(bannerName: ApplicationInfo): Drawable? = null
    override fun getApplicationBanner(bannerName: String): Drawable? = null
    override fun getApplicationEnabledSetting(packageName: String): Int = COMPONENT_ENABLED_STATE_DEFAULT
    override fun getApplicationIcon(iconName: ApplicationInfo): Drawable = ColorDrawable()
    override fun getApplicationIcon(iconName: String): Drawable = ColorDrawable()
    override fun getApplicationLabel(applicationInfo: ApplicationInfo): CharSequence = ""
    override fun getApplicationLogo(logoName: ApplicationInfo): Drawable? = null
    override fun getApplicationLogo(logoName: String): Drawable? = null
    @TargetApi(Build.VERSION_CODES.O)
    override fun getChangedPackages(flags: Int): ChangedPackages? = null
    override fun getComponentEnabledSetting(componentName: ComponentName): Int = COMPONENT_ENABLED_STATE_DEFAULT
    override fun getDefaultActivityIcon(): Drawable = ColorDrawable()
    override fun getDrawable(resName: String, flags: Int, applicationInfo: ApplicationInfo?): Drawable? = null
    override fun getInstalledApplications(flags: Int): List<ApplicationInfo> = emptyList()
    override fun getInstalledPackages(flags: Int): List<PackageInfo> = emptyList()
    @TargetApi(Build.VERSION_CODES.O)
    override fun getInstantAppCookie(): ByteArray = ByteArray(0)
    @TargetApi(Build.VERSION_CODES.O)
    override fun getInstantAppCookieMaxBytes(): Int = 0
    override fun getInstrumentationInfo(componentName: ComponentName, flags: Int): InstrumentationInfo = InstrumentationInfo()
    override fun getLaunchIntentForPackage(packageName: String): Intent? = null
    override fun getLeanbackLaunchIntentForPackage(packageName: String): Intent? = null
    override fun getPackageGids(packageName: String): IntArray? = null
    @TargetApi(Build.VERSION_CODES.N)
    override fun getPackageGids(packageName: String, flags: Int): IntArray? = null
    @TargetApi(Build.VERSION_CODES.N)
    override fun getPackageUid(packageName: String, flags: Int): Int = 0
    override fun getPackagesHoldingPermissions(packageNames: Array<String>, flags: Int): List<PackageInfo> = emptyList()
    override fun getPermissionGroupInfo(packageName: String, flags: Int): PermissionGroupInfo = PermissionGroupInfo()
    override fun getPermissionInfo(packageName: String, flags: Int): PermissionInfo? = null
    override fun getPreferredActivities(filters: List<IntentFilter>, components: List<ComponentName>, packageName: String?): Int = 0
    override fun getPreferredPackages(flags: Int): List<PackageInfo> = emptyList()
    override fun getProviderInfo(componentName: ComponentName, flags: Int): ProviderInfo = ProviderInfo()
    override fun getReceiverInfo(componentName: ComponentName, flags: Int): ActivityInfo = ActivityInfo()
    override fun getResourcesForActivity(componentName: ComponentName): Resources = Resources.getSystem()
    override fun getResourcesForApplication(applicationInfo: ApplicationInfo): Resources = Resources.getSystem()
    override fun getResourcesForApplication(packageName: String): Resources = Resources.getSystem()
    override fun getServiceInfo(componentName: ComponentName, flags: Int): ServiceInfo = ServiceInfo()
    @TargetApi(Build.VERSION_CODES.O)
    override fun getSharedLibraries(flags: Int): List<SharedLibraryInfo> = emptyList()
    override fun getSystemAvailableFeatures(): Array<FeatureInfo> = emptyArray()
    override fun getSystemSharedLibraryNames(): Array<String>? = null
    override fun getText(resName: String, flags: Int, applicationInfo: ApplicationInfo?): CharSequence? = null
    override fun getUserBadgedDrawableForDensity(drawable: Drawable, user: UserHandle, bounds: Rect?, density: Int): Drawable = ColorDrawable()
    override fun getUserBadgedIcon(drawable: Drawable, user: UserHandle): Drawable = ColorDrawable()
    override fun getUserBadgedLabel(label: CharSequence, user: UserHandle): CharSequence = ""
    override fun getXml(resName: String, flags: Int, applicationInfo: ApplicationInfo?): XmlResourceParser? = null
    @TargetApi(Build.VERSION_CODES.O)
    override fun isInstantApp(): Boolean = false
    @TargetApi(Build.VERSION_CODES.O)
    override fun isInstantApp(packageName: String): Boolean = false
    @TargetApi(Build.VERSION_CODES.M)
    override fun isPermissionRevokedByPolicy(permName: String, pkgName: String): Boolean = false
    override fun isSafeMode(): Boolean = false
    override fun queryBroadcastReceivers(intent: Intent, flags: Int): List<ResolveInfo> = emptyList()
    override fun queryContentProviders(processName: String?, flags: Int, flags2: Int): List<ProviderInfo> = emptyList()
    override fun queryInstrumentation(packageName: String, flags: Int): List<InstrumentationInfo> = emptyList()
    override fun queryIntentActivities(intent: Intent, flags: Int): List<ResolveInfo> = emptyList()
    override fun queryIntentActivityOptions(componentName: ComponentName?, intents: Array<Intent>?, intent: Intent, flags: Int): List<ResolveInfo> = emptyList()
    override fun queryIntentContentProviders(intent: Intent, flags: Int): List<ResolveInfo> = emptyList()
    override fun queryIntentServices(intent: Intent, flags: Int): List<ResolveInfo> = emptyList()
    override fun queryPermissionsByGroup(packageName: String?, flags: Int): List<PermissionInfo> = emptyList()
    override fun resolveActivity(intent: Intent, flags: Int): ResolveInfo? = null
    override fun resolveContentProvider(packageName: String, flags: Int): ProviderInfo? = null
    override fun resolveService(intent: Intent, flags: Int): ResolveInfo? = null
    override fun addPackageToPreferred(packageName: String) = Unit
    override fun addPreferredActivity(filter: IntentFilter, flags: Int, components: Array<ComponentName>?, preferred: ComponentName) = Unit
    @TargetApi(Build.VERSION_CODES.O)
    override fun clearInstantAppCookie() = Unit
    override fun clearPackagePreferredActivities(packageName: String) = Unit
    override fun extendVerificationTimeout(flags: Int, flags2: Int, timeout: Long) = Unit
    override fun removePackageFromPreferred(packageName: String) = Unit
    override fun removePermission(packageName: String) = Unit
    @TargetApi(Build.VERSION_CODES.O)
    override fun setApplicationCategoryHint(packageName: String, categoryHint: Int) = Unit
    override fun setApplicationEnabledSetting(packageName: String, newState: Int, flags: Int) = Unit
    override fun setComponentEnabledSetting(componentName: ComponentName, newState: Int, flags: Int) = Unit
    override fun setInstallerPackageName(packageName: String, installerPackageName: String?) = Unit
    @TargetApi(Build.VERSION_CODES.O)
    override fun updateInstantAppCookie(bytes: ByteArray?) = Unit
    override fun verifyPendingInstall(flags: Int, flags2: Int) = Unit
}
