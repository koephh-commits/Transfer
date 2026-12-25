// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) MWMods

package com.mwmods.transfer.android

import android.Manifest
import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.provider.OpenableColumns
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import com.mwmods.transfer.core.CategorizedSink
import com.mwmods.transfer.core.DestinationResolver
import com.mwmods.transfer.core.FileSink
import com.mwmods.transfer.core.FileSource
import com.mwmods.transfer.core.GroupKind
import com.mwmods.transfer.core.GroupOffer
import com.mwmods.transfer.core.JavaFileSink
import com.mwmods.transfer.core.Meta
import com.mwmods.transfer.core.NoLedger
import com.mwmods.transfer.core.Protocol
import com.mwmods.transfer.core.ResumeLedger
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/** A file chosen with the system picker (content:// Uri). Works on every Android version. */
class UriFileSource private constructor(
    private val resolver: ContentResolver,
    private val uri: Uri,
    override val relPath: String,
    override val size: Long
) : FileSource {

    override fun open(): InputStream = resolver.openInputStream(uri) ?: throw IOException("Cannot open $uri")

    companion object {
        /** Names are sanitised and made unique; files whose size cannot be determined are skipped. */
        fun fromUris(resolver: ContentResolver, uris: List<Uri>): List<UriFileSource> {
            val used = HashSet<String>()
            val out = ArrayList<UriFileSource>()
            for (uri in uris) {
                var name = "file"
                var size = -1L
                // a file:// Uri (a song the music tab found by scanning the storage on Android 9 and older): no provider
                // to ask, the name and the size are the file's own
                if (uri.scheme == "file") {
                    val file = File(uri.path ?: "")
                    if (file.isFile && file.canRead()) out.add(UriFileSource(resolver, uri, uniqueName(sanitize(file.name), used), file.length()))
                    continue
                }
                resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
                    if (c.moveToFirst()) {
                        val nameCol = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        if (nameCol >= 0 && !c.isNull(nameCol)) name = c.getString(nameCol)
                        val sizeCol = c.getColumnIndex(OpenableColumns.SIZE)
                        if (sizeCol >= 0 && !c.isNull(sizeCol)) size = c.getLong(sizeCol)
                    }
                }
                if (size < 0) {
                    size = resolver.openFileDescriptor(uri, "r")?.use { it.statSize } ?: -1L
                }
                if (size < 0) continue   // the protocol needs the exact size up front
                out.add(UriFileSource(resolver, uri, uniqueName(sanitize(name), used), size))
            }
            return out
        }

        private fun sanitize(raw: String): String {
            val cleaned = raw.replace(Regex("[\\\\/\\u0000]"), "_").trim().trimStart('.').take(200)
            return cleaned.ifEmpty { "file" }
        }

        private fun uniqueName(name: String, used: MutableSet<String>): String {
            if (used.add(name)) return name
            val dot = name.lastIndexOf('.')
            val base = if (dot > 0) name.substring(0, dot) else name
            val ext = if (dot > 0) name.substring(dot) else ""
            return generateSequence(1) { it + 1 }
                .map { "$base ($it)$ext" }
                .first { used.add(it) }
        }
    }
}

/**
 * Saves into Download/<folder>/... through MediaStore: no storage permission needed (Android 10+).
 *
 * Without [store] (the browser uploads) the file only becomes visible to the user once it is completely written
 * (IS_PENDING is cleared when the stream is closed).
 *
 * With [store] (app-to-app transfers) the row stays pending, hidden, until [commit] says the file arrived complete and
 * verified. If the connection breaks, the pending row is kept and remembered in [store]; the next attempt reads what is
 * there, verifies it and carries on (openResume), so a big video does not start over.
 */
@RequiresApi(Build.VERSION_CODES.Q)
internal class MediaStoreDownloadsSink(
    private val resolver: ContentResolver,
    private val folder: String,
    private val store: ResumeStore? = null
) : FileSink {
    private val created = HashMap<String, Uri>()

    private fun key(relPath: String) = "$folder/$relPath"

    override fun open(relPath: String): OutputStream {
        // starting over: a half file an earlier attempt left of this one is dropped first
        if (store != null) discard(relPath)
        val slash = relPath.lastIndexOf('/')
        val subDir = if (slash >= 0) relPath.substring(0, slash) else ""
        val name = relPath.substring(slash + 1)
        val relative = buildString {
            append(Environment.DIRECTORY_DOWNLOADS).append('/').append(folder).append('/')
            if (subDir.isNotEmpty()) append(subDir).append('/')
        }
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.RELATIVE_PATH, relative)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: throw IOException("Cannot create $relPath in Downloads")
        created[relPath] = uri
        store?.rememberPart(key(relPath), uri)
        val out = resolver.openOutputStream(uri) ?: throw IOException("Cannot write $relPath")

        return object : OutputStream() {
            override fun write(b: Int) = out.write(b)
            override fun write(b: ByteArray, off: Int, len: Int) = out.write(b, off, len)
            override fun flush() = out.flush()
            override fun close() {
                try {
                    out.close()
                } finally {
                    if (store == null) publish(uri)   // otherwise commit() does it, once the file is verified
                }
            }
        }
    }

    private fun publish(uri: Uri): Boolean {
        val done = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
        return runCatching { resolver.update(uri, done, null, null) > 0 }.getOrDefault(false)
    }

    override fun discard(relPath: String) {
        val uri = created.remove(relPath) ?: store?.partUri(key(relPath))
        if (uri != null) runCatching { resolver.delete(uri, null, null) }
        store?.forgetPart(key(relPath))
    }

    override fun commit(relPath: String): String {
        if (store == null) return created[relPath]?.toString() ?: ""
        val uri = created.remove(relPath) ?: store.partUri(key(relPath)) ?: throw IOException("Nothing to finish for $relPath")
        if (!publish(uri)) throw IOException("Cannot finish $relPath in Downloads")
        store.forgetPart(key(relPath))
        return uri.toString()
    }

    /** The row an earlier attempt left, if it is still there and holds less than the whole file. */
    override fun partialLength(relPath: String, size: Long): Long {
        if (store == null) return 0
        val uri = store.partUri(key(relPath)) ?: return 0
        val length = try {
            resolver.openFileDescriptor(uri, "r")?.use { it.statSize } ?: -1L
        } catch (e: Exception) {
            -1L   // the row was deleted (by the user, or the system cleaned it up)
        }
        if (length <= 0 || length >= size) {
            discard(relPath)
            return 0
        }
        return length
    }

    override fun readPartial(relPath: String): InputStream {
        val uri = store?.partUri(key(relPath)) ?: throw IOException("No partial file for $relPath")
        return resolver.openInputStream(uri) ?: throw IOException("Cannot read $relPath")
    }

    override fun openResume(relPath: String, length: Long): OutputStream {
        val uri = store?.partUri(key(relPath)) ?: throw IOException("No partial file for $relPath")
        val pfd = resolver.openFileDescriptor(uri, "rw") ?: throw IOException("Cannot write $relPath")
        val out = ParcelFileDescriptor.AutoCloseOutputStream(pfd)
        try {
            out.channel.truncate(length)       // in case more than [length] bytes are there
            out.channel.position(length)       // the new bytes go right after them
        } catch (e: IOException) {
            out.close()
            throw e
        }
        created[relPath] = uri
        return out
    }

    /** The connection broke: the pending row stays, remembered in the store, for the next attempt. */
    override fun suspend(relPath: String) {
        if (store == null) discard(relPath) else created.remove(relPath)
    }

    override fun hasComplete(location: String, size: Long): Boolean {
        if (store == null || !location.startsWith("content:")) return false
        return try {
            resolver.openFileDescriptor(Uri.parse(location), "r")?.use { it.statSize == size } ?: false
        } catch (e: Exception) {
            false
        }
    }
}

/**
 * Where received groups go:
 *  FILE           -> Download/<app name>/<Apps|Videos|Audio|Images|Files> by file type
 *                    (MediaStore on Android 10+, plain files + permission below that)
 *  APP            -> a private staging folder; ApkInstaller installs from there
 *  APP_DATA / OBB -> Android/data|obb/<package>:
 *                      Android 10-  : plain files (storage permission)
 *                      Android 11-12: the folder the user granted through SAF (see GameData.kt); when the app is not
 *                                     installed yet, a waiting folder, moved automatically after the install
 *                      Android 13+  : OBB: plain files, once the user allowed "install unknown apps" (InstallerObb.kt);
 *                                     until then a waiting folder, moved automatically after the permission.
 *                                     Android/data: refused, the system blocks it for every app
 */
class AndroidDestinationResolver(
    private val context: Context,
    /**
     * App-to-app transfers: a file that breaks half way is kept (hidden) and the next attempt continues it, and what
     * arrived complete is remembered. Off for the browser uploads, which write a file in one go.
     */
    private val resumable: Boolean = false
) : DestinationResolver {

    val stagingDir: File = File(context.externalCacheDir ?: context.cacheDir, "incoming-apps")

    private val store: ResumeStore? = if (resumable) ResumeStore(context) else null

    /** "<obb|data>/<package>" of the data groups that went to the waiting folder during this connection. */
    val stagedData: MutableSet<String> = java.util.Collections.synchronizedSet(HashSet<String>())

    override fun ledger(): ResumeLedger = store ?: NoLedger

    /**
     * Called when a session starts, in place of wiping everything: a transfer that broke a moment ago must still find
     * what it had received. Only what is older than a day goes.
     */
    fun prepare() {
        store?.prune()
        ResumeStore.deleteOldFiles(stagingDir)
        PendingData.clearIncomplete(context, store)
    }

    override fun sinkFor(group: GroupOffer): FileSink? = when (group.kind) {
        GroupKind.FILE -> filesSink()
        GroupKind.APP -> JavaFileSink(stagingDir, overwrite = true, resumable = resumable)
        GroupKind.APP_DATA, GroupKind.OBB -> androidDirsSink(group)
    }

    /** The app's folder in Downloads, before the type folders; null when this phone gives no way to write there. */
    fun downloadsSink(): FileSink? {
        val folder = folderName(context)
        return when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q -> MediaStoreDownloadsSink(context.contentResolver, folder, store)
            hasLegacyStoragePermission() -> {
                val dir = File(downloadsDir(), folder)
                store?.rememberDir(dir)
                JavaFileSink(dir, resumable = resumable)
            }
            else -> null
        }
    }

    private fun filesSink(): FileSink? = downloadsSink()?.let { CategorizedSink(it) }

    private fun androidDirsSink(group: GroupOffer): FileSink? {
        val pkg = group.meta[Meta.PACKAGE].orEmpty()
        val area = DataArea.of(group.kind) ?: return null
        if (!Protocol.isValidPackageName(pkg)) return null
        val target = DataTarget.sinkFor(context, area, pkg, resumable = resumable)
        if (target != null) {
            DataTarget.directoryFor(area, pkg)?.let { store?.rememberDir(it) }
            return target
        }
        if (DataTarget.canWait(area)) {
            // Android 11-12 and the app is not installed yet (or its folder was not granted), or Android 13+ and
            // the installer permission is missing: the files wait in the app's own folder and move by themselves
            // once the app can take them (see PendingData.kt)
            val dir = PendingData.dir(context, area, pkg)
            PendingData.begin(context, area, pkg, resuming = store?.hasCompleteUnder(dir) == true || PendingData.hasParts(dir))
            stagedData.add(PendingData.keyOf(area, pkg))
            store?.rememberDir(dir)
            return JavaFileSink(dir, overwrite = true, resumable = resumable)
        }
        return null
    }

    @Suppress("DEPRECATION")
    private fun downloadsDir(): File = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)

    private fun hasLegacyStoragePermission(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.WRITE_EXTERNAL_STORAGE) ==
            PackageManager.PERMISSION_GRANTED

    companion object {
        /** The app's own folder inside Downloads: the app name (strings.xml), cleaned for use as a folder name. */
        fun folderName(context: Context): String {
            // Keep using the folder that already exists, so switching the phone language never hides received files.
            @Suppress("DEPRECATION")
            val downloads = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            return listOf("نقل سريع", "Transfer").firstOrNull { File(downloads, it).isDirectory }
                ?: tr("نقل سريع", "Transfer")
        }
    }
}
