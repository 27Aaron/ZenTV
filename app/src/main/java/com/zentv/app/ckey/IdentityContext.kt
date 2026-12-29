package com.zentv.app.ckey

import android.content.Context
import android.content.ContextWrapper
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager

/**
 * 传给 cKey 引擎的 Context。
 *
 * 服务端按包名校验 cKey，这里报的是服务方登记的包名。
 * getPackageInfo 也必须能查到这个名字，否则引擎抛 NameNotFoundException，
 * JNI 层带着 pending exception 继续跑，ART 直接 abort 掉整个进程。
 */
class IdentityContext(base: Context) : ContextWrapper(base) {

    private val identityPm: PackageManager by lazy(LazyThreadSafetyMode.PUBLICATION) {
        IdentityPm(base.packageManager, base.packageName)
    }

    override fun getPackageName(): String = SERVICE_PKG

    override fun getApplicationContext(): Context = this

    override fun getPackageManager(): PackageManager = identityPm

    override fun getApplicationInfo(): ApplicationInfo {
        val copy = ApplicationInfo(super.getApplicationInfo())
        copy.packageName = SERVICE_PKG
        return copy
    }

    companion object {
        /** 服务方登记的包名 */
        const val SERVICE_PKG = "com.cctv.yangshipin.app.androidp"
    }
}
