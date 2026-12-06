package com.yangshipin.player.ckey

import android.app.Application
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
import android.os.UserHandle
import android.util.Base64

/**
 * 包管理器：对外报服务方登记的身份（包名 + 签名），其余接口一律转发给系统。
 *
 * cKey 引擎会查「服务方包名」对应的签名，对不上就取不到流。
 * 这里只把包名换成登记的那个，签名按登记值回。
 */
@Suppress("DEPRECATION")
class IdentityPm(private val real: PackageManager) : PackageManager() {

    companion object {
        /** 本应用自己的包名 */
        private const val APP_PKG = "com.yangshipin.player"

        /** 服务方登记的包名 */
        private const val SERVICE_PKG = "com.cctv.yangshipin.app.androidp"

        /** 服务方登记的签名 */
        private val SERVICE_SIGNATURE: ByteArray = Base64.decode(SIGNATURE_BASE64, Base64.DEFAULT)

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

    @Suppress("DEPRECATION")
    override fun getPackageInfo(packageName: String, flags: Int): PackageInfo {
        val info = try {
            real.getPackageInfo(APP_PKG, flags)
        } catch (e: PackageManager.NameNotFoundException) {
            val current = currentApplication()
            if (current != null) {
                try {
                    real.getPackageInfo(current.packageName, flags)
                } catch (e2: Exception) {
                    PackageInfo()
                }
            } else {
                PackageInfo()
            }
        }
        info.packageName = SERVICE_PKG
        info.applicationInfo?.packageName = SERVICE_PKG
        try {
            info.signatures = arrayOf(Signature(SERVICE_SIGNATURE))
        } catch (e: Exception) {
            // 签名取不到就按没有签名报
        }
        return info
    }

    override fun getPackageInfo(versionedPackage: VersionedPackage, flags: Int): PackageInfo =
        try {
            real.getPackageInfo(versionedPackage, flags)
        } catch (e: Exception) {
            try {
                getPackageInfo(versionedPackage.packageName, flags)
            } catch (e2: Exception) {
                PackageInfo().apply { packageName = SERVICE_PKG }
            }
        }

    override fun addPermission(permissionInfo: PermissionInfo): Boolean =
        try {
            real.addPermission(permissionInfo)
        } catch (e: Exception) {
            false
        }

    override fun addPermissionAsync(permissionInfo: PermissionInfo): Boolean =
        try {
            real.addPermissionAsync(permissionInfo)
        } catch (e: Exception) {
            false
        }

    override fun canRequestPackageInstalls(): Boolean =
        try {
            real.canRequestPackageInstalls()
        } catch (e: Exception) {
            false
        }

    override fun canonicalToCurrentPackageNames(packageNames: Array<String>): Array<String>? =
        try {
            real.canonicalToCurrentPackageNames(packageNames)
        } catch (e: Exception) {
            emptyArray()
        }

    override fun checkPermission(permName: String, pkgName: String): Int =
        try {
            real.checkPermission(permName, pkgName)
        } catch (e: Exception) {
            0
        }

    override fun checkSignatures(pkgName1: String, pkgName2: String): Int =
        try {
            real.checkSignatures(pkgName1, pkgName2)
        } catch (e: Exception) {
            0
        }

    override fun checkSignatures(pkgName1: Int, pkgName2: Int): Int =
        try {
            real.checkSignatures(pkgName1, pkgName2)
        } catch (e: Exception) {
            0
        }

    override fun currentToCanonicalPackageNames(packageNames: Array<String>): Array<String>? =
        try {
            real.currentToCanonicalPackageNames(packageNames)
        } catch (e: Exception) {
            emptyArray()
        }

    override fun getActivityBanner(bannerName: ComponentName): Drawable? =
        try {
            real.getActivityBanner(bannerName)
        } catch (e: Exception) {
            null
        }

    override fun getActivityBanner(bannerName: Intent): Drawable? =
        try {
            real.getActivityBanner(bannerName)
        } catch (e: Exception) {
            null
        }

    override fun getActivityIcon(iconName: ComponentName): Drawable =
        try {
            real.getActivityIcon(iconName)
        } catch (e: Exception) {
            ColorDrawable()
        }

    override fun getActivityIcon(iconName: Intent): Drawable =
        try {
            real.getActivityIcon(iconName)
        } catch (e: Exception) {
            ColorDrawable()
        }

    override fun getActivityInfo(componentName: ComponentName, flags: Int): ActivityInfo =
        try {
            real.getActivityInfo(componentName, flags)
        } catch (e: Exception) {
            ActivityInfo()
        }

    override fun getActivityLogo(logoName: ComponentName): Drawable? =
        try {
            real.getActivityLogo(logoName)
        } catch (e: Exception) {
            null
        }

    override fun getActivityLogo(logoName: Intent): Drawable? =
        try {
            real.getActivityLogo(logoName)
        } catch (e: Exception) {
            null
        }

    override fun getAllPermissionGroups(flags: Int): List<PermissionGroupInfo> =
        try {
            real.getAllPermissionGroups(flags)
        } catch (e: Exception) {
            emptyList()
        }

    override fun getApplicationBanner(bannerName: ApplicationInfo): Drawable? =
        try {
            real.getApplicationBanner(bannerName)
        } catch (e: Exception) {
            null
        }

    override fun getApplicationBanner(bannerName: String): Drawable? =
        try {
            real.getApplicationBanner(bannerName)
        } catch (e: Exception) {
            null
        }

    override fun getApplicationEnabledSetting(packageName: String): Int =
        try {
            real.getApplicationEnabledSetting(packageName)
        } catch (e: Exception) {
            0
        }

    override fun getApplicationIcon(iconName: ApplicationInfo): Drawable =
        try {
            real.getApplicationIcon(iconName)
        } catch (e: Exception) {
            ColorDrawable()
        }

    override fun getApplicationIcon(iconName: String): Drawable =
        try {
            real.getApplicationIcon(iconName)
        } catch (e: Exception) {
            ColorDrawable()
        }

    override fun getApplicationInfo(packageName: String, flags: Int): ApplicationInfo =
        try {
            real.getApplicationInfo(packageName, flags)
        } catch (e: Exception) {
            ApplicationInfo()
        }

    override fun getApplicationLabel(applicationInfo: ApplicationInfo): CharSequence =
        try {
            real.getApplicationLabel(applicationInfo)
        } catch (e: Exception) {
            ""
        }

    override fun getApplicationLogo(logoName: ApplicationInfo): Drawable? =
        try {
            real.getApplicationLogo(logoName)
        } catch (e: Exception) {
            null
        }

    override fun getApplicationLogo(logoName: String): Drawable? =
        try {
            real.getApplicationLogo(logoName)
        } catch (e: Exception) {
            null
        }

    override fun getChangedPackages(flags: Int): ChangedPackages? =
        try {
            real.getChangedPackages(flags)
        } catch (e: Exception) {
            null
        }

    override fun getComponentEnabledSetting(componentName: ComponentName): Int =
        try {
            real.getComponentEnabledSetting(componentName)
        } catch (e: Exception) {
            0
        }

    override fun getDefaultActivityIcon(): Drawable =
        try {
            real.getDefaultActivityIcon()
        } catch (e: Exception) {
            ColorDrawable()
        }

    override fun getDrawable(resName: String, flags: Int, applicationInfo: ApplicationInfo?): Drawable? =
        try {
            real.getDrawable(resName, flags, applicationInfo)
        } catch (e: Exception) {
            null
        }

    override fun getInstalledApplications(flags: Int): List<ApplicationInfo> =
        try {
            real.getInstalledApplications(flags)
        } catch (e: Exception) {
            emptyList()
        }

    override fun getInstalledPackages(flags: Int): List<PackageInfo> =
        try {
            real.getInstalledPackages(flags)
        } catch (e: Exception) {
            emptyList()
        }

    override fun getInstallerPackageName(packageName: String): String? =
        try {
            real.getInstallerPackageName(packageName)
        } catch (e: Exception) {
            null
        }

    override fun getInstantAppCookie(): ByteArray =
        try {
            real.getInstantAppCookie()
        } catch (e: Exception) {
            ByteArray(0)
        }

    override fun getInstantAppCookieMaxBytes(): Int =
        try {
            real.getInstantAppCookieMaxBytes()
        } catch (e: Exception) {
            0
        }

    override fun getInstrumentationInfo(componentName: ComponentName, flags: Int): InstrumentationInfo =
        try {
            real.getInstrumentationInfo(componentName, flags)
        } catch (e: Exception) {
            InstrumentationInfo()
        }

    override fun getLaunchIntentForPackage(packageName: String): Intent? =
        try {
            real.getLaunchIntentForPackage(packageName)
        } catch (e: Exception) {
            null
        }

    override fun getLeanbackLaunchIntentForPackage(packageName: String): Intent? =
        try {
            real.getLeanbackLaunchIntentForPackage(packageName)
        } catch (e: Exception) {
            null
        }

    override fun getNameForUid(uid: Int): String? =
        try {
            real.getNameForUid(uid)
        } catch (e: Exception) {
            null
        }

    override fun getPackageGids(packageName: String): IntArray? =
        try {
            real.getPackageGids(packageName)
        } catch (e: Exception) {
            intArrayOf()
        }

    override fun getPackageGids(packageName: String, flags: Int): IntArray? =
        try {
            real.getPackageGids(packageName, flags)
        } catch (e: Exception) {
            intArrayOf()
        }

    override fun getPackageInstaller(): PackageInstaller = real.getPackageInstaller()

    override fun getPackageUid(packageName: String, flags: Int): Int =
        try {
            real.getPackageUid(packageName, flags)
        } catch (e: Exception) {
            0
        }

    override fun getPackagesForUid(uid: Int): Array<String>? =
        try {
            real.getPackagesForUid(uid)
        } catch (e: Exception) {
            null
        }

    override fun getPackagesHoldingPermissions(packageNames: Array<String>, flags: Int): List<PackageInfo> =
        try {
            real.getPackagesHoldingPermissions(packageNames, flags)
        } catch (e: Exception) {
            emptyList()
        }

    override fun getPermissionGroupInfo(packageName: String, flags: Int): PermissionGroupInfo =
        try {
            real.getPermissionGroupInfo(packageName, flags)
        } catch (e: Exception) {
            PermissionGroupInfo()
        }

    override fun getPermissionInfo(packageName: String, flags: Int): PermissionInfo? =
        try {
            real.getPermissionInfo(packageName, flags)
        } catch (e: Exception) {
            null
        }

    override fun getPreferredActivities(filters: List<IntentFilter>, components: List<ComponentName>, packageName: String?): Int =
        try {
            real.getPreferredActivities(filters, components, packageName)
        } catch (e: Exception) {
            0
        }

    override fun getPreferredPackages(flags: Int): List<PackageInfo> =
        try {
            real.getPreferredPackages(flags)
        } catch (e: Exception) {
            emptyList()
        }

    override fun getProviderInfo(componentName: ComponentName, flags: Int): ProviderInfo =
        try {
            real.getProviderInfo(componentName, flags)
        } catch (e: Exception) {
            ProviderInfo()
        }

    override fun getReceiverInfo(componentName: ComponentName, flags: Int): ActivityInfo =
        try {
            real.getReceiverInfo(componentName, flags)
        } catch (e: Exception) {
            ActivityInfo()
        }

    override fun getResourcesForActivity(componentName: ComponentName): Resources =
        try {
            real.getResourcesForActivity(componentName)
        } catch (e: Exception) {
            Resources.getSystem()
        }

    override fun getResourcesForApplication(applicationInfo: ApplicationInfo): Resources =
        try {
            real.getResourcesForApplication(applicationInfo)
        } catch (e: Exception) {
            Resources.getSystem()
        }

    override fun getResourcesForApplication(packageName: String): Resources =
        try {
            real.getResourcesForApplication(packageName)
        } catch (e: Exception) {
            Resources.getSystem()
        }

    override fun getServiceInfo(componentName: ComponentName, flags: Int): ServiceInfo =
        try {
            real.getServiceInfo(componentName, flags)
        } catch (e: Exception) {
            ServiceInfo()
        }

    override fun getSharedLibraries(flags: Int): List<SharedLibraryInfo> =
        try {
            real.getSharedLibraries(flags)
        } catch (e: Exception) {
            emptyList()
        }

    override fun getSystemAvailableFeatures(): Array<FeatureInfo> =
        try {
            real.getSystemAvailableFeatures()
        } catch (e: Exception) {
            emptyArray()
        }

    override fun getSystemSharedLibraryNames(): Array<String>? =
        try {
            real.getSystemSharedLibraryNames()
        } catch (e: Exception) {
            null
        }

    override fun getText(resName: String, flags: Int, applicationInfo: ApplicationInfo?): CharSequence? =
        try {
            real.getText(resName, flags, applicationInfo)
        } catch (e: Exception) {
            null
        }

    override fun getUserBadgedDrawableForDensity(drawable: Drawable, user: UserHandle, bounds: Rect?, density: Int): Drawable =
        try {
            real.getUserBadgedDrawableForDensity(drawable, user, bounds, density)
        } catch (e: Exception) {
            ColorDrawable()
        }

    override fun getUserBadgedIcon(drawable: Drawable, user: UserHandle): Drawable =
        try {
            real.getUserBadgedIcon(drawable, user)
        } catch (e: Exception) {
            ColorDrawable()
        }

    override fun getUserBadgedLabel(label: CharSequence, user: UserHandle): CharSequence =
        try {
            real.getUserBadgedLabel(label, user)
        } catch (e: Exception) {
            ""
        }

    override fun getXml(resName: String, flags: Int, applicationInfo: ApplicationInfo?): XmlResourceParser? =
        try {
            real.getXml(resName, flags, applicationInfo)
        } catch (e: Exception) {
            null
        }

    override fun hasSystemFeature(packageName: String): Boolean =
        try {
            real.hasSystemFeature(packageName)
        } catch (e: Exception) {
            false
        }

    override fun hasSystemFeature(packageName: String, flags: Int): Boolean =
        try {
            real.hasSystemFeature(packageName, flags)
        } catch (e: Exception) {
            false
        }

    override fun isInstantApp(): Boolean =
        try {
            real.isInstantApp()
        } catch (e: Exception) {
            false
        }

    override fun isInstantApp(packageName: String): Boolean =
        try {
            real.isInstantApp(packageName)
        } catch (e: Exception) {
            false
        }

    override fun isPermissionRevokedByPolicy(permName: String, pkgName: String): Boolean =
        try {
            real.isPermissionRevokedByPolicy(permName, pkgName)
        } catch (e: Exception) {
            false
        }

    override fun isSafeMode(): Boolean =
        try {
            real.isSafeMode()
        } catch (e: Exception) {
            false
        }

    override fun queryBroadcastReceivers(intent: Intent, flags: Int): List<ResolveInfo> =
        try {
            real.queryBroadcastReceivers(intent, flags)
        } catch (e: Exception) {
            emptyList()
        }

    override fun queryContentProviders(processName: String?, flags: Int, flags2: Int): List<ProviderInfo> =
        try {
            real.queryContentProviders(processName, flags, flags2)
        } catch (e: Exception) {
            emptyList()
        }

    override fun queryInstrumentation(packageName: String, flags: Int): List<InstrumentationInfo> =
        try {
            real.queryInstrumentation(packageName, flags)
        } catch (e: Exception) {
            emptyList()
        }

    override fun queryIntentActivities(intent: Intent, flags: Int): List<ResolveInfo> =
        try {
            real.queryIntentActivities(intent, flags)
        } catch (e: Exception) {
            emptyList()
        }

    override fun queryIntentActivityOptions(componentName: ComponentName?, intents: Array<Intent>?, intent: Intent, flags: Int): List<ResolveInfo> =
        try {
            real.queryIntentActivityOptions(componentName, intents, intent, flags)
        } catch (e: Exception) {
            emptyList()
        }

    override fun queryIntentContentProviders(intent: Intent, flags: Int): List<ResolveInfo> =
        try {
            real.queryIntentContentProviders(intent, flags)
        } catch (e: Exception) {
            emptyList()
        }

    override fun queryIntentServices(intent: Intent, flags: Int): List<ResolveInfo> =
        try {
            real.queryIntentServices(intent, flags)
        } catch (e: Exception) {
            emptyList()
        }

    override fun queryPermissionsByGroup(packageName: String?, flags: Int): List<PermissionInfo> =
        try {
            real.queryPermissionsByGroup(packageName, flags)
        } catch (e: Exception) {
            emptyList()
        }

    override fun resolveActivity(intent: Intent, flags: Int): ResolveInfo? =
        try {
            real.resolveActivity(intent, flags)
        } catch (e: Exception) {
            null
        }

    override fun resolveContentProvider(packageName: String, flags: Int): ProviderInfo? =
        try {
            real.resolveContentProvider(packageName, flags)
        } catch (e: Exception) {
            null
        }

    override fun resolveService(intent: Intent, flags: Int): ResolveInfo? =
        try {
            real.resolveService(intent, flags)
        } catch (e: Exception) {
            null
        }

    override fun addPackageToPreferred(packageName: String) {
        try {
            real.addPackageToPreferred(packageName)
        } catch (e: Exception) {
            // 取不到就算了，调用方拿不到就当没有
        }
    }

    override fun addPreferredActivity(filter: IntentFilter, flags: Int, components: Array<ComponentName>?, preferred: ComponentName) {
        try {
            real.addPreferredActivity(filter, flags, components, preferred)
        } catch (e: Exception) {
            // 取不到就算了，调用方拿不到就当没有
        }
    }

    override fun clearInstantAppCookie() {
        try {
            real.clearInstantAppCookie()
        } catch (e: Exception) {
            // 取不到就算了，调用方拿不到就当没有
        }
    }

    override fun clearPackagePreferredActivities(packageName: String) {
        try {
            real.clearPackagePreferredActivities(packageName)
        } catch (e: Exception) {
            // 取不到就算了，调用方拿不到就当没有
        }
    }

    override fun extendVerificationTimeout(flags: Int, flags2: Int, timeout: Long) {
        try {
            real.extendVerificationTimeout(flags, flags2, timeout)
        } catch (e: Exception) {
            // 取不到就算了，调用方拿不到就当没有
        }
    }

    override fun removePackageFromPreferred(packageName: String) {
        try {
            real.removePackageFromPreferred(packageName)
        } catch (e: Exception) {
            // 取不到就算了，调用方拿不到就当没有
        }
    }

    override fun removePermission(packageName: String) {
        try {
            real.removePermission(packageName)
        } catch (e: Exception) {
            // 取不到就算了，调用方拿不到就当没有
        }
    }

    override fun setApplicationCategoryHint(packageName: String, categoryHint: Int) {
        try {
            real.setApplicationCategoryHint(packageName, categoryHint)
        } catch (e: Exception) {
            // 取不到就算了，调用方拿不到就当没有
        }
    }

    override fun setApplicationEnabledSetting(packageName: String, newState: Int, flags: Int) {
        try {
            real.setApplicationEnabledSetting(packageName, newState, flags)
        } catch (e: Exception) {
            // 取不到就算了，调用方拿不到就当没有
        }
    }

    override fun setComponentEnabledSetting(componentName: ComponentName, newState: Int, flags: Int) {
        try {
            real.setComponentEnabledSetting(componentName, newState, flags)
        } catch (e: Exception) {
            // 取不到就算了，调用方拿不到就当没有
        }
    }

    override fun setInstallerPackageName(packageName: String, installerPackageName: String?) {
        try {
            real.setInstallerPackageName(packageName, installerPackageName)
        } catch (e: Exception) {
            // 取不到就算了，调用方拿不到就当没有
        }
    }

    override fun updateInstantAppCookie(bytes: ByteArray?) {
        try {
            real.updateInstantAppCookie(bytes)
        } catch (e: Exception) {
            // 取不到就算了，调用方拿不到就当没有
        }
    }

    override fun verifyPendingInstall(flags: Int, flags2: Int) {
        try {
            real.verifyPendingInstall(flags, flags2)
        } catch (e: Exception) {
            // 取不到就算了，调用方拿不到就当没有
        }
    }

    private fun currentApplication(): Application? = try {
        val method = Class.forName("android.app.ActivityThread").getMethod("currentApplication")
        method.invoke(null) as? Application
    } catch (e: Exception) {
        null
    }
}
