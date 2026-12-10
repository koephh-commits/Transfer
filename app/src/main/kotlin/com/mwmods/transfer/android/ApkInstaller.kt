// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) MWMods

package com.mwmods.transfer.android

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.net.Uri
import android.os.Build
import android.provider.Settings
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.util.zip.ZipInputStream

class ApkInstaller(private val context: Context) {

    /** Android 8+: the user must allow "install unknown apps" for this app once. */
    fun canInstall(): Boolean =
        Build.VERSION.SDK_INT < 26 || context.packageManager.canRequestPackageInstalls()

    fun unknownSourcesSettingsIntent(): Intent =
        Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}"))

    /**
     * Installs base.apk + all splits in ONE session (required for split APKs).
     * The system then shows its own confirmation screen (see InstallResultReceiver).
     * Call from a background thread.
     */
    fun install(apks: List<File>, packageName: String? = null) {
        require(apks.isNotEmpty()) { "No APK files" }
        val installer = context.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
        val sessionId = installer.createSession(params)
        var committed = false
        try {
            installer.openSession(sessionId).use { session ->
                for (file in apks) {
                    FileInputStream(file).use { input ->
                        session.openWrite(file.name, 0, file.length()).use { out ->
                            input.copyTo(out, 64 * 1024)
                            session.fsync(out)
                        }
                    }
                }
                val intent = resultIntent(packageName)
                var flags = PendingIntent.FLAG_UPDATE_CURRENT
                // the system adds the status extras to this intent, so it must be mutable on Android 12+
                if (Build.VERSION.SDK_INT >= 31) flags = flags or PendingIntent.FLAG_MUTABLE
                val pending = PendingIntent.getBroadcast(context, sessionId, intent, flags)
                session.commit(pending.intentSender)
                committed = true
            }
        } catch (e: Exception) {
            if (!committed) runCatching { installer.abandonSession(sessionId) }
            throw e
        }
    }

    /**
     * Installs the APKs inside an .apks / .xapk / .apkm file (a zip) in ONE session, like [install] does for loose files.
     * The Library uses it for apps that arrived with split APKs. Call from a background thread.
     */
    fun installArchive(resolver: ContentResolver, archive: Uri, packageName: String? = null) {
        val installer = context.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
        val sessionId = installer.createSession(params)
        var committed = false
        try {
            installer.openSession(sessionId).use { session ->
                var count = 0
                val input = resolver.openInputStream(archive) ?: throw IOException("تعذّر فتح الملف")
                ZipInputStream(input).use { zip ->
                    while (true) {
                        val entry = zip.nextEntry ?: break
                        if (entry.isDirectory || !entry.name.endsWith(".apk", ignoreCase = true)) continue
                        // names inside a session must be unique
                        val name = count.toString() + "_" + entry.name.substringAfterLast('/')
                        session.openWrite(name, 0, -1).use { out ->
                            zip.copyTo(out, 64 * 1024)
                            session.fsync(out)
                        }
                        count++
                    }
                }
                if (count == 0) throw IOException("لا توجد ملفات APK داخل الملف")
                val intent = resultIntent(packageName)
                var flags = PendingIntent.FLAG_UPDATE_CURRENT
                if (Build.VERSION.SDK_INT >= 31) flags = flags or PendingIntent.FLAG_MUTABLE
                val pending = PendingIntent.getBroadcast(context, sessionId, intent, flags)
                session.commit(pending.intentSender)
                committed = true
            }
        } catch (e: Exception) {
            if (!committed) runCatching { installer.abandonSession(sessionId) }
            throw e
        }
    }

    /**
     * Installs one .apk file the Library holds (a content Uri) through the same session machinery, so the result
     * comes back to the app's row (open / try again) instead of being lost in the system installer.
     * Call from a background thread.
     */
    fun installApk(resolver: ContentResolver, apk: Uri, packageName: String? = null) {
        val installer = context.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
        val sessionId = installer.createSession(params)
        var committed = false
        try {
            installer.openSession(sessionId).use { session ->
                val input = resolver.openInputStream(apk) ?: throw IOException("تعذّر فتح الملف")
                input.use { source ->
                    session.openWrite("base.apk", 0, -1).use { out ->
                        source.copyTo(out, 64 * 1024)
                        session.fsync(out)
                    }
                }
                val intent = resultIntent(packageName)
                var flags = PendingIntent.FLAG_UPDATE_CURRENT
                if (Build.VERSION.SDK_INT >= 31) flags = flags or PendingIntent.FLAG_MUTABLE
                val pending = PendingIntent.getBroadcast(context, sessionId, intent, flags)
                session.commit(pending.intentSender)
                committed = true
            }
        } catch (e: Exception) {
            if (!committed) runCatching { installer.abandonSession(sessionId) }
            throw e
        }
    }

    /** The result comes back with the package this install was for, so the right card shows "open" or "retry". */
    private fun resultIntent(packageName: String?): Intent =
        Intent(context, InstallResultReceiver::class.java).setAction(RESULT_ACTION).apply {
            if (!packageName.isNullOrEmpty()) putExtra(EXTRA_FOR_PACKAGE, packageName)
        }

    companion object {
        const val RESULT_ACTION = "com.mwmods.transfer.INSTALL_RESULT"
        const val EXTRA_FOR_PACKAGE = "com.mwmods.transfer.FOR_PACKAGE"
    }
}

/** Where one app stands in an install that this app started. */
sealed interface InstallState {
    /** The system install screen is open, or the install is running. [since] is System.currentTimeMillis(). */
    class Installing(val since: Long) : InstallState

    /** Installed: the card shows "open". */
    object Installed : InstallState

    /** Did not install: the card shows [reason] and "try again". */
    class Failed(val reason: String) : InstallState
}

/** Install results for the UI: the state of each package, and the last message. */
object InstallEvents {
    private val _last = MutableStateFlow<String?>(null)
    val last: StateFlow<String?> = _last.asStateFlow()

    private val _states = MutableStateFlow<Map<String, InstallState>>(emptyMap())
    val states: StateFlow<Map<String, InstallState>> = _states.asStateFlow()

    fun post(message: String) {
        _last.value = message
    }

    fun clear() {
        _last.value = null
    }

    private fun set(pkg: String, state: InstallState) {
        if (pkg.isEmpty()) return
        _states.value = _states.value + (pkg to state)
    }

    fun begin(pkg: String) {
        _last.value = null
        set(pkg, InstallState.Installing(System.currentTimeMillis()))
    }

    fun succeeded(pkg: String) {
        _last.value = "تم تثبيت التطبيق"
        set(pkg, InstallState.Installed)
    }

    fun failed(pkg: String, reason: String) {
        _last.value = "فشل التثبيت: $reason"
        set(pkg, InstallState.Failed(reason))
    }

    /** Forgets what happened to [pkg] (the card goes back to "install"). */
    fun forget(pkg: String) {
        if (pkg in _states.value) _states.value = _states.value - pkg
    }
}

/** A reason the user can act on, in place of the system's English code. */
internal fun installFailureReason(status: Int, message: String?): String {
    val raw = message.orEmpty()
    return when {
        status == PackageInstaller.STATUS_FAILURE_ABORTED -> "أُلغي التثبيت"
        "VERSION_DOWNGRADE" in raw -> "النسخة المثبتة على هذا الجهاز أحدث من هذه النسخة"
        "UPDATE_INCOMPATIBLE" in raw || "SIGNATURE" in raw || status == PackageInstaller.STATUS_FAILURE_CONFLICT ->
            "يتعارض مع نسخة مثبتة موقّعة بتوقيع مختلف: احذف النسخة الحالية ثم أعد المحاولة"
        "NO_MATCHING_ABIS" in raw -> "التطبيق غير متوافق مع معالج هذا الجهاز"
        "MISSING_SPLIT" in raw -> "ملفات التطبيق ناقصة (يلزم استلام كل الأجزاء)"
        "INSUFFICIENT_STORAGE" in raw || status == PackageInstaller.STATUS_FAILURE_STORAGE ->
            "لا توجد مساحة تخزين كافية على الجهاز"
        status == PackageInstaller.STATUS_FAILURE_INCOMPATIBLE -> "التطبيق غير متوافق مع هذا الجهاز أو إصدار أندرويد"
        status == PackageInstaller.STATUS_FAILURE_INVALID -> "ملف التطبيق تالف أو غير مكتمل"
        status == PackageInstaller.STATUS_FAILURE_BLOCKED ->
            "منع النظام التثبيت (راجع إعدادات الأمان، أو حماية الجهاز من التثبيت)"
        raw.isNotBlank() -> raw
        else -> "سبب غير معروف"
    }
}

class InstallResultReceiver : BroadcastReceiver() {
    @Suppress("DEPRECATION")
    override fun onReceive(context: Context, intent: Intent) {
        val pkg = intent.getStringExtra(ApkInstaller.EXTRA_FOR_PACKAGE)
            ?: intent.getStringExtra(PackageInstaller.EXTRA_PACKAGE_NAME)
            ?: ""
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        when (status) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                val confirm: Intent? = if (Build.VERSION.SDK_INT >= 33) {
                    intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
                } else {
                    intent.getParcelableExtra(Intent.EXTRA_INTENT)
                }
                if (confirm != null) {
                    confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    context.startActivity(confirm)
                }
            }
            PackageInstaller.STATUS_SUCCESS -> {
                InstallEvents.succeeded(pkg)
                // game data / OBB that waited for this app moves now (or when the app is next opened)
                DataMover.refresh(context)
            }
            else -> {
                InstallEvents.failed(pkg, installFailureReason(status, intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)))
            }
        }
    }
}
