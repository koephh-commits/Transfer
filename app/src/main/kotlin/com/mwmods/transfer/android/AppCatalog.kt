// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) MWMods

package com.mwmods.transfer.android

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import com.mwmods.transfer.core.GroupKind
import com.mwmods.transfer.core.JavaFileSource
import com.mwmods.transfer.core.Meta
import com.mwmods.transfer.core.SendGroup
import java.io.File

data class InstalledApp(
    val packageName: String,
    val label: String,
    val versionCode: Long,
    val isSystem: Boolean,
    /** base.apk first, then every split (config / feature) APK of the installed app. */
    val apkFiles: List<File>,
    val sizeBytes: Long,
    val versionName: String? = null
)

object AppCatalogCache {
    @Volatile
    private var cachedUserApps: List<InstalledApp>? = null
    @Volatile
    private var cachedAllApps: List<InstalledApp>? = null

    fun get(includeSystem: Boolean): List<InstalledApp>? =
        if (includeSystem) cachedAllApps else cachedUserApps

    fun put(includeSystem: Boolean, list: List<InstalledApp>) {
        if (includeSystem) cachedAllApps = list else cachedUserApps = list
    }

    fun clear() {
        cachedUserApps = null
        cachedAllApps = null
    }
}

class AppCatalog(private val context: Context) {

    /**
     * Launchable apps. Needs the <queries> LAUNCHER intent in the manifest on Android 11+,
     * which avoids the restricted QUERY_ALL_PACKAGES permission. Call from a background thread.
     */
    @Suppress("DEPRECATION")
    fun list(includeSystem: Boolean): List<InstalledApp> {
        val pm = context.packageManager
        val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val seen = HashSet<String>()
        val result = ArrayList<InstalledApp>()

        for (resolved in pm.queryIntentActivities(launcher, 0)) {
            val pkg = resolved.activityInfo.packageName
            if (pkg == context.packageName || !seen.add(pkg)) continue
            try {
                val info = pm.getApplicationInfo(pkg, 0)
                val isSystem = (info.flags and ApplicationInfo.FLAG_SYSTEM) != 0 &&
                    (info.flags and ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) == 0
                if (isSystem && !includeSystem) continue

                val packageInfo = pm.getPackageInfo(pkg, 0)
                val files = ArrayList<File>()
                files.add(File(info.sourceDir))
                info.splitSourceDirs?.forEach { files.add(File(it)) }

                result.add(
                    InstalledApp(
                        packageName = pkg,
                        label = pm.getApplicationLabel(info).toString(),
                        versionCode = versionOf(packageInfo),
                        isSystem = isSystem,
                        apkFiles = files,
                        sizeBytes = files.sumOf { it.length() },
                        versionName = packageInfo.versionName
                    )
                )
            } catch (e: PackageManager.NameNotFoundException) {
                // uninstalled while we were listing
            }
        }
        return result.sortedBy { it.label.lowercase() }
    }

    @Suppress("DEPRECATION")
    private fun versionOf(info: PackageInfo): Long =
        if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else info.versionCode.toLong()
}

/**
 * One app = one group. relPath is "<package>/<apk file name>", so the receiver ends up with
 * a folder per app that holds base.apk and all its splits, ready for PackageInstaller.
 */
fun InstalledApp.toSendGroup(id: Int, context: Context? = null): SendGroup = SendGroup(
    id = id,
    kind = GroupKind.APP,
    title = label,
    meta = offerMeta(context),
    sources = apkFiles.map { JavaFileSource(it, "$packageName/${it.name}") }
)

/**
 * What the offer says about this app: package, version, name and (with a [context] to read it) the icon, so the
 * other phone can show the name and icon even when the app is not installed there. The icon is a small PNG.
 */
internal fun InstalledApp.offerMeta(context: Context?): Map<String, String> {
    val meta = LinkedHashMap<String, String>()
    meta[Meta.PACKAGE] = packageName
    meta[Meta.VERSION_CODE] = versionCode.toString()
    meta[Meta.LABEL] = label.take(200)
    versionName?.takeIf { it.isNotBlank() }?.let { meta[Meta.VERSION_NAME] = it.take(100) }
    if (context != null) AppIcons.encodeInstalled(context, packageName)?.let { meta[Meta.ICON] = it }
    return meta
}
