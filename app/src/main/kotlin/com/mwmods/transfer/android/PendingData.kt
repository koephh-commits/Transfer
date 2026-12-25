// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) MWMods

package com.mwmods.transfer.android

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Environment
import androidx.core.content.ContextCompat
import com.mwmods.transfer.core.DataAccess
import com.mwmods.transfer.core.FileSink
import com.mwmods.transfer.core.JavaFileSink
import com.mwmods.transfer.core.Protocol
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.io.FileInputStream
import java.util.Collections
import java.util.concurrent.Executors

/*
 * Game data and OBB that arrive before their app can take them wait in the app's own folder:
 *   Android 11-12 : the app is not installed yet, or its folder was not granted
 *   Android 13+   : (OBB only) the "install unknown apps" permission is not given yet, or the system has not
 *                   switched this app over to it yet (see InstallerObb.kt)
 *
 *     <external files>/pending-data/<obb|data>/<package>/...        the files
 *     <external files>/pending-data/<obb|data>/.<package>.done      written once the whole group arrived intact;
 *                                                                   its text is the app's name
 *
 * Only groups with the .done marker are ever moved. DataMover looks at them whenever the screen opens, an install
 * finishes or a transfer ends, and DataMoveService moves what is ready, with a progress bar.
 */

/** One complete group waiting for its app. */
internal data class PendingGroup(
    val area: DataArea,
    val pkg: String,
    val dir: File,
    val label: String,
    val bytes: Long,
    val fileCount: Int
)

internal object PendingData {
    private const val ROOT = "pending-data"
    private const val DONE_SUFFIX = ".done"

    fun root(context: Context): File = File(context.getExternalFilesDir(null) ?: context.filesDir, ROOT)

    fun dir(context: Context, area: DataArea, pkg: String): File = File(root(context), area.dirName + "/" + pkg)

    private fun marker(context: Context, area: DataArea, pkg: String): File =
        File(root(context), area.dirName + "/." + pkg + DONE_SUFFIX)

    fun keyOf(area: DataArea, pkg: String): String = area.dirName + "/" + pkg

    /**
     * A transfer is about to fill this group. The marker goes (nothing may move while files are still arriving), and
     * whatever was waiting under the same name is dropped, unless this is the continuation of a transfer that broke
     * ([resuming]): then what already arrived stays, and the transfer only brings the rest.
     */
    fun begin(context: Context, area: DataArea, pkg: String, resuming: Boolean = false) {
        marker(context, area, pkg).delete()
        if (!resuming) dir(context, area, pkg).deleteRecursively()
    }

    /** Does this folder hold the half files of a transfer that broke? */
    fun hasParts(dir: File): Boolean =
        dir.isDirectory && dir.walkTopDown().any { it.isFile && JavaFileSink.isPartName(it.name) }

    /** The whole group arrived intact: from now on it may be moved. */
    fun markComplete(context: Context, area: DataArea, pkg: String, label: String) {
        if (!dir(context, area, pkg).isDirectory) return
        val m = marker(context, area, pkg)
        m.parentFile?.mkdirs()
        m.writeText(label.take(200))
    }

    /** Complete groups only. */
    fun list(context: Context): List<PendingGroup> {
        val out = ArrayList<PendingGroup>()
        for (area in DataArea.values()) {
            val areaDir = File(root(context), area.dirName)
            val names = areaDir.list() ?: continue
            for (name in names) {
                if (!name.startsWith(".") || !name.endsWith(DONE_SUFFIX)) continue
                val pkg = name.substring(1, name.length - DONE_SUFFIX.length)
                if (!Protocol.isValidPackageName(pkg)) continue
                val marker = File(areaDir, name)
                val dir = File(areaDir, pkg)
                val files = if (dir.isDirectory) dir.walkTopDown().filter { it.isFile }.toList() else emptyList()
                if (files.isEmpty()) {
                    // nothing left to move: forget the marker
                    marker.delete()
                    dir.deleteRecursively()
                    continue
                }
                val label = runCatching { marker.readText().trim() }.getOrDefault("").ifEmpty { pkg }
                out.add(PendingGroup(area, pkg, dir, label, files.sumOf { it.length() }, files.size))
            }
        }
        return out.sortedWith(compareBy({ it.label.lowercase() }, { it.area.dirName }))
    }

    /**
     * Throws away groups that never finished arriving (a cut transfer) and that nobody has continued for a day.
     * Complete groups stay, and so does what a transfer that broke a moment ago left: it is about to be continued.
     */
    fun clearIncomplete(context: Context, store: ResumeStore? = null) {
        val now = System.currentTimeMillis()
        for (area in DataArea.values()) {
            val areaDir = File(root(context), area.dirName)
            val names = areaDir.list() ?: continue
            for (name in names) {
                if (name.startsWith(".")) continue
                if (File(areaDir, "." + name + DONE_SUFFIX).exists()) continue
                val dir = File(areaDir, name)
                val lastTouched = dir.walkTopDown().maxOfOrNull { it.lastModified() } ?: 0L
                val waitingForResume = store != null && now - lastTouched <= ResumeStore.KEEP_MS
                if (!waitingForResume) dir.deleteRecursively()
            }
        }
    }

    fun clearAll(context: Context) {
        root(context).deleteRecursively()
    }

    /** The group is in place: its waiting copy goes. */
    fun finish(context: Context, group: PendingGroup) {
        group.dir.deleteRecursively()
        marker(context, group.area, group.pkg).delete()
    }

    /**
     * Copies the waiting files to the app's real folder, deleting each one once it is across, so a stopped or
     * failed move can simply be continued. Blocking: call it from a background thread.
     * Returns false when something could not be moved (or [isCancelled] said stop).
     */
    fun move(
        context: Context,
        group: PendingGroup,
        isCancelled: () -> Boolean,
        onBytes: (Long) -> Unit
    ): Boolean {
        val sink = DataTarget.sinkFor(context, group.area, group.pkg) ?: return false
        val files = group.dir.walkTopDown().filter { it.isFile }.toList().sortedBy { it.path }
        val buf = ByteArray(256 * 1024)
        for (file in files) {
            if (isCancelled()) return false
            val rel = file.relativeTo(group.dir).invariantSeparatorsPath
            try {
                sink.open(rel).use { out ->
                    FileInputStream(file).use { input ->
                        while (true) {
                            if (isCancelled()) throw java.io.IOException("Cancelled")
                            val n = input.read(buf)
                            if (n < 0) break
                            out.write(buf, 0, n)
                            onBytes(n.toLong())
                        }
                    }
                }
            } catch (e: Exception) {
                sink.discard(rel)
                return false
            }
            file.delete()
        }
        return true
    }
}

/** Where the files of an app finally go, and facts about the app. */
internal object DataTarget {

    fun isInstalled(context: Context, pkg: String): Boolean = try {
        context.packageManager.getPackageInfo(pkg, 0)
        true
    } catch (e: PackageManager.NameNotFoundException) {
        false
    }

    fun labelOf(context: Context, pkg: String): String? = try {
        val pm = context.packageManager
        pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
    } catch (e: PackageManager.NameNotFoundException) {
        null
    }

    private fun hasLegacyStoragePermission(context: Context): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.WRITE_EXTERNAL_STORAGE) ==
            PackageManager.PERMISSION_GRANTED

    /**
     * The real folder (Android/obb/<pkg> or Android/data/<pkg>), or null when it cannot be written right now:
     *  Android 10-  : plain files, needs the storage permission
     *  Android 11-12: only an installed app whose folder the user granted (see GameData.kt)
     *  Android 13+  : OBB only, plain files, once "install unknown apps" is allowed and the system confirms it by
     *                 taking a test file (see InstallerObb.kt); Android/data never
     */
    @Suppress("DEPRECATION")
    fun sinkFor(context: Context, area: DataArea, pkg: String, resumable: Boolean = false): FileSink? {
        if (!Protocol.isValidPackageName(pkg)) return null
        return when (GameData.accessFor(area)) {
            DataAccess.DIRECT ->
                if (hasLegacyStoragePermission(context)) {
                    val root = Environment.getExternalStorageDirectory()
                    JavaFileSink(File(root, "Android/" + area.dirName + "/" + pkg), overwrite = true, resumable = resumable)
                } else {
                    null
                }
            DataAccess.FOLDER_GRANT ->
                if (isInstalled(context, pkg)) {
                    SafAccess.grantedTree(context, area, pkg)?.let { SafFileSink(context, it) }
                } else {
                    null
                }
            DataAccess.INSTALLER ->
                if (InstallerObb.canWrite(context, pkg)) {
                    JavaFileSink(InstallerObb.dir(pkg), overwrite = true, resumable = resumable)
                } else {
                    null
                }
            DataAccess.NONE -> null
        }
    }

    /** The real folder when files go straight into it as plain files (so half files can be cleaned up there), else null. */
    @Suppress("DEPRECATION")
    fun directoryFor(area: DataArea, pkg: String): File? = when (GameData.accessFor(area)) {
        DataAccess.DIRECT -> File(Environment.getExternalStorageDirectory(), "Android/" + area.dirName + "/" + pkg)
        DataAccess.INSTALLER -> InstallerObb.dir(pkg)
        else -> null
    }

    /** May files of this kind wait in the app's own folder until they can be written? */
    fun canWait(area: DataArea): Boolean = GameData.accessFor(area).canWait

    /** What to tell the user when a move failed. */
    fun failureHint(): String =
        if (Build.VERSION.SDK_INT >= 33) {
            tr("تأكد من منح إذن «تثبيت تطبيقات غير معروفة» لهذا التطبيق، وإن كان ممنوحاً فأغلق التطبيق تماماً وافتحه من جديد، ثم اضغط «متابعة»", "Make sure “Install unknown apps” is granted to this app. If it is, close the app completely, open it again, then tap “Continue”")
        } else {
            tr("تأكد من تثبيت التطبيق ومن منح إذن المجلد ثم اضغط «متابعة»", "Make sure the app is installed and folder access is granted, then tap “Continue”")
        }
}

/** A waiting group as the screen shows it. */
internal data class WaitingData(
    val group: PendingGroup,
    val label: String,
    val installed: Boolean,
    /** Android 11-12: the folder of this (installed) app was not granted yet. */
    val needsGrant: Boolean,
    /** Stopped by the user or failed: nothing restarts it by itself, the "continue" button does. */
    val halted: Boolean,
    val access: DataAccess,
    /** Android 13+: "install unknown apps" is not allowed for this app yet. */
    val needsInstallPermission: Boolean,
    /** Android 13+: it is allowed, but the system still refuses the write (it takes effect after a restart of the app). */
    val installerNotReady: Boolean
) {
    val key: String get() = PendingData.keyOf(group.area, group.pkg)

    /** On Android 13+ the app need not be installed: the folder is created, like an installer does. */
    val canMove: Boolean
        get() = when (access) {
            DataAccess.INSTALLER -> !needsInstallPermission && !installerNotReady
            else -> installed && !needsGrant
        }
}

internal data class MoveProgress(
    val key: String,
    val label: String,
    val doneBytes: Long,
    val totalBytes: Long,
    val index: Int,
    val count: Int
)

/**
 * What the screens read: the groups waiting, the move in progress, and the last result line.
 * [refresh] looks at the disk and the installed apps, and starts DataMoveService when something can move now.
 */
internal object DataMover {
    private val _waiting = MutableStateFlow<List<WaitingData>>(emptyList())
    val waiting: StateFlow<List<WaitingData>> = _waiting.asStateFlow()

    private val _progress = MutableStateFlow<MoveProgress?>(null)
    val progress: StateFlow<MoveProgress?> = _progress.asStateFlow()

    private val _message = MutableStateFlow<String?>(null)
    val message: StateFlow<String?> = _message.asStateFlow()

    private val halted: MutableSet<String> = Collections.synchronizedSet(HashSet<String>())
    private val io = Executors.newSingleThreadExecutor()

    /** Blocking (it lists folders): the service calls it from its own thread, screens go through [refresh]. */
    fun scan(context: Context): List<WaitingData> {
        val out = ArrayList<WaitingData>()
        for (g in PendingData.list(context)) {
            if (!DataTarget.canWait(g.area)) {
                // this Android can never take these files (they waited under an older version): do not keep them
                PendingData.finish(context, g)
                continue
            }
            val access = GameData.accessFor(g.area)
            val installed = DataTarget.isInstalled(context, g.pkg)
            val label = (if (installed) DataTarget.labelOf(context, g.pkg) else null) ?: g.label
            val needsGrant = access == DataAccess.FOLDER_GRANT && installed &&
                SafAccess.grantedTree(context, g.area, g.pkg) == null
            val needsInstallPermission = access == DataAccess.INSTALLER && !InstallerObb.hasPermission(context)
            val installerNotReady = access == DataAccess.INSTALLER && !needsInstallPermission &&
                !InstallerObb.canWrite(context, g.pkg)
            out.add(
                WaitingData(
                    g, label, installed, needsGrant, PendingData.keyOf(g.area, g.pkg) in halted,
                    access, needsInstallPermission, installerNotReady
                )
            )
        }
        return out
    }

    /** Safe to call from anywhere, any number of times. */
    fun refresh(context: Context) {
        val app = context.applicationContext
        io.execute {
            val list = runCatching { scan(app) }.getOrNull() ?: return@execute
            _waiting.value = list
            if (list.any { it.canMove && !it.halted }) start(app)
        }
    }

    fun start(context: Context) {
        try {
            val intent = Intent(context, DataMoveService::class.java).setAction(DataMoveService.ACTION_MOVE)
            ContextCompat.startForegroundService(context, intent)
        } catch (e: Exception) {
            // the system refuses a background start (Android 12+): the next time the app opens it tries again
        }
    }

    fun cancel(context: Context) {
        try {
            context.startService(Intent(context, DataMoveService::class.java).setAction(DataMoveService.ACTION_CANCEL))
        } catch (e: Exception) {
            // nothing is running that could be stopped
        }
    }

    fun halt(key: String) {
        halted.add(key)
    }

    /** Stops the automatic restart of everything that can move now (after an unexpected error). */
    fun haltAll(context: Context) {
        runCatching { scan(context).forEach { halted.add(it.key) } }
    }

    fun resume(context: Context, key: String) {
        halted.remove(key)
        _message.value = null
        refresh(context)
    }

    fun publish(progress: MoveProgress?) {
        _progress.value = progress
    }

    fun report(text: String?) {
        _message.value = text
    }

    fun clearMessage() {
        _message.value = null
    }
}
