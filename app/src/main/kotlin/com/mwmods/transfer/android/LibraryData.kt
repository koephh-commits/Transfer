// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) MWMods

package com.mwmods.transfer.android

import android.Manifest
import android.content.ClipData
import android.content.ContentUris
import android.content.Context
import android.app.RecoverableSecurityException
import android.content.Intent
import android.content.IntentSender
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import android.widget.Toast
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import com.mwmods.transfer.core.LibraryEntry
import com.mwmods.transfer.core.LibraryIndex
import com.mwmods.transfer.core.LibraryPaths
import com.mwmods.transfer.core.ReceiveCategory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.concurrent.thread

/** A received file: the pure [entry] the library logic works with, plus what Android needs to open it. */
internal class LibraryItem(val entry: LibraryEntry, val uri: Uri, val file: File?)

/** [needsPermission]: Android 9 and below cannot list the folder before storage access is granted. */
internal class LibraryContent(
    /** The files. */
    val items: List<LibraryItem>,
    val needsPermission: Boolean,
    /** The directories that exist on disk (folders that hold files are also derived from the files' paths). */
    val directories: List<LibraryItem> = emptyList()
) {
    val index = LibraryIndex(items.map { it.entry } + directories.map { it.entry })
    private val byPath = items.associateBy { it.entry.relPath }
    fun itemOf(entry: LibraryEntry): LibraryItem? = byPath[entry.relPath]

    /** The files behind [entries]: a folder stands for everything inside it. */
    fun itemsOf(entries: List<LibraryEntry>): List<LibraryItem> = index.expand(entries).mapNotNull { itemOf(it) }
}

/**
 * Lists what the app received: Download/<app name>/<Apps|Videos|Audio|Images|Files>/...
 *  Android 10+ : MediaStore (the app owns these files, so no permission is needed)
 *  Android 9-  : plain files in Downloads (storage permission)
 * Call from a background thread.
 */
internal object LibraryRepo {

    fun load(context: Context): LibraryContent {
        val folder = AndroidDestinationResolver.folderName(context)
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                fromMediaStore(context, folder)
            } else if (hasStoragePermission(context)) {
                fromFiles(context, folder)
            } else {
                LibraryContent(emptyList(), needsPermission = true)
            }
        } catch (e: Exception) {
            LibraryContent(emptyList(), needsPermission = false)
        }
    }

    private fun hasStoragePermission(context: Context): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.WRITE_EXTERNAL_STORAGE) ==
            PackageManager.PERMISSION_GRANTED

    private fun escapeLike(text: String): String =
        text.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")

    @RequiresApi(Build.VERSION_CODES.Q)
    @Suppress("DEPRECATION")   // DATA: only to ask the disk whether a row is a directory
    private fun fromMediaStore(context: Context, folder: String): LibraryContent {
        val prefix = Environment.DIRECTORY_DOWNLOADS + "/" + folder + "/"
        val base = MediaStore.Downloads.EXTERNAL_CONTENT_URI
        val projection = arrayOf(
            MediaStore.MediaColumns._ID,
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.SIZE,
            MediaStore.MediaColumns.DATE_MODIFIED,
            MediaStore.MediaColumns.RELATIVE_PATH,
            MediaStore.MediaColumns.MIME_TYPE,
            MediaStore.MediaColumns.DATA
        )
        class Found(val id: Long, val rel: String, val size: Long, val modified: Long, val mime: String?, val path: String?)
        val rows = ArrayList<Found>()
        context.contentResolver.query(
            base,
            projection,
            "${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ? ESCAPE '\\'",
            arrayOf(escapeLike(prefix) + "%"),
            null
        )?.use { c ->
            val idCol = c.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
            val nameCol = c.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME)
            val sizeCol = c.getColumnIndexOrThrow(MediaStore.MediaColumns.SIZE)
            val dateCol = c.getColumnIndexOrThrow(MediaStore.MediaColumns.DATE_MODIFIED)
            val pathCol = c.getColumnIndexOrThrow(MediaStore.MediaColumns.RELATIVE_PATH)
            val mimeCol = c.getColumnIndexOrThrow(MediaStore.MediaColumns.MIME_TYPE)
            val dataCol = c.getColumnIndexOrThrow(MediaStore.MediaColumns.DATA)
            while (c.moveToNext()) {
                val dir = c.getString(pathCol) ?: continue
                if (!dir.startsWith(prefix)) continue   // LIKE is case-insensitive: keep only the exact folder
                val name = c.getString(nameCol) ?: continue
                if (name.startsWith(".")) continue
                val rel = dir.removePrefix(prefix) + name
                rows.add(
                    Found(c.getLong(idCol), rel, c.getLong(sizeCol), c.getLong(dateCol) * 1000L, c.getString(mimeCol), c.getString(dataCol))
                )
            }
        }

        // the index has a row for every directory too: those are folders, never files
        val parents = LibraryPaths.directoriesOf(rows.map { it.rel })
        val files = ArrayList<LibraryItem>()
        val directories = ArrayList<LibraryItem>()
        for (row in rows) {
            val disk = row.path?.let { File(it) }
            val dirOnDisk = disk?.isDirectory == true
            val uri = ContentUris.withAppendedId(base, row.id)
            if (LibraryPaths.isDirectoryRow(row.rel in parents, dirOnDisk, disk?.isFile == true, row.mime)) {
                // a row left behind by a directory that is gone is dropped
                if (dirOnDisk && !LibraryPaths.isTypeDir(row.rel)) directories.add(directoryItem(row.rel, row.modified, uri, disk))
            } else {
                files.add(LibraryItem(LibraryEntry(row.rel, row.size, row.modified), uri, null))
            }
        }
        return LibraryContent(files, needsPermission = false, directories = directories)
    }

    private fun directoryItem(rel: String, modified: Long, uri: Uri, dir: File?): LibraryItem =
        LibraryItem(LibraryEntry(rel, 0, modified, ReceiveCategory.FILES, isFolder = true), uri, dir)

    /**
     * Removes the directories of [folders] once their files are deleted, sub-folders first. Only an empty directory can
     * be removed this way, so a folder that still holds anything stays. Returns how many of [folders] are still there.
     * Blocking: call it from a background thread.
     */
    fun removeEmptyFolders(context: Context, folders: List<String>): Int {
        val now = load(context)
        var left = 0
        for (path in folders) {
            val mine = now.directories.filter { it.entry.relPath == path || LibraryPaths.isInside(it.entry.relPath, path) }
            val top = mine.firstOrNull { it.entry.relPath == path }?.file ?: continue
            // delete() never removes a directory that is not empty
            top.walkBottomUp().filter { it.isDirectory }.forEach { it.delete() }
            for (dir in mine) {
                if (dir.uri != Uri.EMPTY && dir.file?.exists() == false) {
                    runCatching { context.contentResolver.delete(dir.uri, null, null) }
                }
            }
            if (top.exists()) left++
        }
        return left
    }

    @Suppress("DEPRECATION")
    private fun fromFiles(context: Context, folder: String): LibraryContent {
        val root = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), folder)
        if (!root.isDirectory) return LibraryContent(emptyList(), needsPermission = false)
        val authority = AppShare.authority(context)
        val directories = root.walkTopDown()
            .filter { it != root && it.isDirectory && !it.name.startsWith(".") }
            .map { directoryItem(it.relativeTo(root).invariantSeparatorsPath, it.lastModified(), Uri.EMPTY, it) }
            .filterNot { LibraryPaths.isTypeDir(it.entry.relPath) }
            .toList()
        val files = root.walkTopDown()
            .filter { it.isFile && !it.name.startsWith(".") }
            .map { f ->
                val rel = f.relativeTo(root).invariantSeparatorsPath
                val uri = runCatching { FileProvider.getUriForFile(context, authority, f) }.getOrElse { Uri.fromFile(f) }
                LibraryItem(LibraryEntry(rel, f.length(), f.lastModified()), uri, f)
            }
            .toList()
        return LibraryContent(files, needsPermission = false, directories = directories)
    }
}

/** What a library row can do. Failures are shown to the user, never thrown. */
internal object LibraryActions {

    fun mimeOf(name: String): String {
        val ext = name.substringAfterLast('.', "").lowercase()
        if (ext == "apk") return "application/vnd.android.package-archive"
        return MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "*/*"
    }

    fun open(context: Context, item: LibraryItem) {
        if (isAppFile(item.entry.name)) {
            install(context, item, null)
            return
        }
        val intent = Intent(Intent.ACTION_VIEW)
            .setDataAndType(item.uri, mimeOf(item.entry.name))
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        launch(context, intent, tr("لا يوجد تطبيق يفتح هذا الملف", "No app can open this file"))
    }

    /**
     * Installs an app file of the Library: one .apk, or an archive with split APKs (all of them go into one install
     * session). The result shows on the app's row: "open" when it worked, the reason and "try again" when not.
     * [packageName] is the app this file holds, when the row knows it.
     */
    fun install(context: Context, item: LibraryItem, packageName: String?) {
        val app = context.applicationContext
        val pkg = packageName
            ?: ApkMetaStore.cached(item.entry.relPath, item.entry.size)?.packageName
            ?: ""
        AppInstalls.start(context, pkg) { installer ->
            if (isAppArchive(item.entry.name)) {
                installer.installArchive(app.contentResolver, item.uri, pkg)
            } else {
                installer.installApk(app.contentResolver, item.uri, pkg)
            }
        }
    }

    fun share(context: Context, item: LibraryItem) {
        val send = Intent(Intent.ACTION_SEND)
            .setType(mimeOf(item.entry.name))
            .putExtra(Intent.EXTRA_STREAM, item.uri)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        send.clipData = ClipData.newRawUri("", item.uri)
        launch(context, Intent.createChooser(send, item.entry.name), tr("تعذّرت المشاركة", "Couldn’t share"))
    }

    /**
     * Several files at once. One file goes the usual way; several are sent together, with one type if they all agree
     * (all videos, say), otherwise a wildcard the share targets understand.
     */
    fun shareMany(context: Context, items: List<LibraryItem>) {
        if (items.isEmpty()) return
        if (items.size == 1) {
            share(context, items.first())
            return
        }
        val types = items.map { mimeOf(it.entry.name) }.distinct()
        val families = types.map { it.substringBefore('/') }.distinct()
        val type = when {
            types.size == 1 -> types.first()
            families.size == 1 -> families.first() + "/*"
            else -> "*/*"
        }
        val uris = ArrayList<Uri>(items.map { it.uri })
        val send = Intent(Intent.ACTION_SEND_MULTIPLE)
            .setType(type)
            .putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        // the read grant is given to every Uri in the clip, so each file opens in the app that was chosen
        val clip = ClipData.newRawUri("", uris.first())
        for (uri in uris.drop(1)) clip.addItem(ClipData.Item(uri))
        send.clipData = clip
        launch(context, Intent.createChooser(send, tr("مشاركة ", "Share ") + items.size + tr(" ملفات", " files")), tr("تعذّرت المشاركة", "Couldn’t share"))
    }

    /**
     * One try at deleting a file, with no question asked. A file the app owns (it saved it itself) is simply deleted.
     * For a file it does not own Android refuses with a SecurityException, and the answer says how to ask the user:
     * Android 11+ asks once for any number of files ([DeleteRun] does it), Android 10 hands out one approval per file.
     * Blocking: call it from a background thread.
     */
    fun attemptDelete(context: Context, item: LibraryItem): DeleteOutcome = try {
        val file = item.file
        val gone = if (file != null) file.delete() else context.contentResolver.delete(item.uri, null, null) > 0
        if (gone) DeleteOutcome.Done else DeleteOutcome.Failed
    } catch (e: SecurityException) {
        when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.R -> DeleteOutcome.NeedsUser(null)
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q -> {
                val sender = approvalOf(e)
                if (sender != null) DeleteOutcome.NeedsUser(sender) else DeleteOutcome.Failed
            }
            else -> DeleteOutcome.Failed
        }
    } catch (e: Exception) {
        DeleteOutcome.Failed
    }

    /** Android 10: the system's "allow this app to delete this file?" for the file that was refused. */
    @RequiresApi(Build.VERSION_CODES.Q)
    private fun approvalOf(e: SecurityException): IntentSender? =
        (e as? RecoverableSecurityException)?.userAction?.actionIntent?.intentSender

    private fun launch(context: Context, intent: Intent, failure: String) {
        try {
            context.startActivity(intent)
        } catch (e: Exception) {
            // no app for it, a revoked grant, ...: tell the user instead of crashing
            Toast.makeText(context, failure, Toast.LENGTH_SHORT).show()
        }
    }
}

/** What one try at deleting a file came to. */
internal sealed interface DeleteOutcome {
    object Done : DeleteOutcome
    object Failed : DeleteOutcome

    /** The app does not own the file. [sender] is the Android 10 approval for this one file; null on Android 11+. */
    class NeedsUser(val sender: IntentSender?) : DeleteOutcome
}

/**
 * Deletes [items] and asks the system about the ones the app may not delete by itself (the same way as the Library of
 * WardTube):
 *  - Android 11+: one system question for all of them (MediaStore.createDeleteRequest); when the user agrees the
 *    system has already deleted them.
 *  - Android 10: one question per file; after each "yes" the file is deleted again, then the next question follows.
 *  - Android 9 and older: the app's own files only, no question exists.
 *
 * [askUser] must show the given system dialog and call [onSystemResult] with the answer. [onFinished] gets how many
 * files are gone and how many could not be deleted; files the user said no to count as neither. Everything runs on
 * the main thread except the deleting itself.
 */
internal class DeleteRun(
    private val context: Context,
    private val items: List<LibraryItem>,
    private val scope: CoroutineScope,
    private val askUser: (IntentSender) -> Unit,
    private val onFinished: (done: Int, failed: Int) -> Unit
) {
    private var done = 0
    private var failed = 0

    /** Android 10: the files still to ask about, with the approval of each. */
    private val recovery = ArrayList<Pair<LibraryItem, IntentSender>>()

    /** The files the open system dialog is about. */
    private var asking: List<LibraryItem> = emptyList()

    fun start() {
        scope.launch {
            val needsApproval = ArrayList<LibraryItem>()
            withContext(Dispatchers.IO) {
                for (item in items) {
                    when (val outcome = LibraryActions.attemptDelete(context, item)) {
                        DeleteOutcome.Done -> done++
                        DeleteOutcome.Failed -> failed++
                        is DeleteOutcome.NeedsUser -> {
                            val sender = outcome.sender
                            if (sender != null) recovery.add(item to sender) else needsApproval.add(item)
                        }
                    }
                }
            }
            when {
                needsApproval.isEmpty() -> askNext()
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.R -> askAll(needsApproval)
                else -> {
                    failed += needsApproval.size
                    askNext()
                }
            }
        }
    }

    /** The answer of the system dialog that [askUser] showed. */
    fun onSystemResult(approved: Boolean) {
        val answered = asking
        asking = emptyList()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            // the system deleted every file itself when the user agreed
            if (approved) done += answered.size
            onFinished(done, failed)
        } else {
            // Android 10: the approval only gives access to that file; delete it again, then ask about the next one
            scope.launch {
                if (approved) {
                    for (item in answered) {
                        val gone = withContext(Dispatchers.IO) {
                            LibraryActions.attemptDelete(context, item) == DeleteOutcome.Done
                        }
                        if (gone) done++ else failed++
                    }
                }
                askNext()
            }
        }
    }

    @RequiresApi(Build.VERSION_CODES.R)
    private fun askAll(list: List<LibraryItem>) {
        val sender = try {
            MediaStore.createDeleteRequest(context.contentResolver, list.map { it.uri }).intentSender
        } catch (e: Exception) {
            null
        }
        if (sender == null) {
            failed += list.size
            askNext()
            return
        }
        asking = list
        askUser(sender)
    }

    /** Android 10: the question for the next file, or the end when none is left. */
    private fun askNext() {
        if (recovery.isEmpty()) {
            onFinished(done, failed)
            return
        }
        val (item, sender) = recovery.removeAt(0)
        asking = listOf(item)
        askUser(sender)
    }
}
