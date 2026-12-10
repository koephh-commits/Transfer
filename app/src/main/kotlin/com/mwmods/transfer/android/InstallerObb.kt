// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) MWMods

package com.mwmods.transfer.android

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.SystemClock
import android.provider.Settings
import com.mwmods.transfer.core.DataAccess
import com.mwmods.transfer.core.DataAccessPolicy
import com.mwmods.transfer.core.Protocol
import java.io.File
import java.io.FileOutputStream

/*
 * Android 13+: OBB through the "install unknown apps" permission.
 *
 * Android/data and Android/obb of other apps are closed to every app, with two exceptions: the system's own Files
 * app, and an INSTALLER, which may put OBB files next to the apps it installs. An app counts as an installer when
 * the user allowed "install unknown apps" for it (Settings > Apps > Special access). Android/data stays closed.
 *
 * Nothing in the permission tells us the system has really switched this app's view of the storage over, so every
 * decision here is made by writing a test file, not by looking at the permission alone.
 */
internal object InstallerObb {
    /** The test file. Never part of what is sent. */
    const val PROBE_NAME = ".transfer-probe"

    private const val ACTIVE_CACHE_MS = 5_000L

    @Volatile private var activeAt = 0L

    /** True on the Android versions where this is the way in for [area] (13+ and OBB). */
    fun applies(area: DataArea): Boolean =
        DataAccessPolicy.accessFor(Build.VERSION.SDK_INT, area.kind) == DataAccess.INSTALLER

    /** The user allowed "install unknown apps" for this app. */
    fun hasPermission(context: Context): Boolean =
        Build.VERSION.SDK_INT < 26 || context.packageManager.canRequestPackageInstalls()

    /** The system page where that switch is ("allow from this source"). */
    fun settingsIntent(context: Context): Intent =
        Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}"))

    @Suppress("DEPRECATION")
    private fun obbRoot(): File = File(Environment.getExternalStorageDirectory(), "Android/obb")

    fun dir(pkg: String): File = File(obbRoot(), pkg)

    /** Writes and removes a test file in [dir]. Throws when the folder does not take it. */
    private fun probe(dir: File) {
        val file = File(dir, PROBE_NAME)
        try {
            FileOutputStream(file).use { it.write(1) }
        } finally {
            file.delete()
        }
    }

    /**
     * Can this app really work inside Android/obb right now? Asks for the permission and then proves it by writing
     * a test file at the top of the folder. Cheap, and a "yes" is remembered for a few seconds.
     */
    fun active(context: Context): Boolean {
        if (!hasPermission(context)) return false
        val now = SystemClock.elapsedRealtime()
        if (activeAt != 0L && now - activeAt < ACTIVE_CACHE_MS) return true
        val root = obbRoot()
        val ok = root.isDirectory && runCatching { probe(root) }.isSuccess
        activeAt = if (ok) now else 0L
        return ok
    }

    /**
     * Can the OBB folder of [pkg] be written right now? Creates the folder when it is not there yet (the app does
     * not have to be installed first) and proves the write with a test file.
     */
    fun canWrite(context: Context, pkg: String): Boolean {
        if (!Protocol.isValidPackageName(pkg) || !hasPermission(context)) return false
        return runCatching {
            val dir = dir(pkg)
            if (!dir.isDirectory) dir.mkdirs()
            if (!dir.isDirectory) return@runCatching false
            probe(dir)
            true
        }.getOrDefault(false)
    }
}
