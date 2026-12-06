package com.yangshipin.player.ckey

import android.content.Context
import android.content.ContextWrapper
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager

/**
 * 传给 native 的 Context。
 *
 * 服务端按包名校验 cKey，所以这里返回服务方登记的包名。
 * getPackageInfo 也必须能查到这个名字，否则 native 抛 NameNotFoundException，
 * ART 会带着 pending exception abort 整个进程。
 */
class IdentityContext(base: Context) : ContextWrapper(base) {

    private val identityPm = IdentityPm(base.packageManager)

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
