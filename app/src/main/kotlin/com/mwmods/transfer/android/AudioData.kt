// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) MWMods

package com.mwmods.transfer.android

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.LruCache
import androidx.core.content.ContextCompat
import com.mwmods.transfer.core.AudioExclusion
import com.mwmods.transfer.core.AudioSearch
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

/*
 * The music tab of the send screen: data layer. No Compose in this file. It is the audio browser of Vid2Audio
 * (AudioMediaStoreQuery, AudioCoverFetcher) moved here: folders that hold audio, the embedded cover of each song, and
 * the same search. Items come from MediaStore as Uris, so they flow through the existing SendSelection.uris ->
 * UriFileSource path unchanged (name, size, streaming), exactly like photos and videos.
 */

internal class AudioItem(
    val uri: Uri,
    /** The MediaStore id; negative for a file that only the disk scan found (no MediaStore row). */
    val id: Long,
    val name: String,
    /** Relative to the storage root ("Music/Rock"); empty = the root itself. */
    val folderPath: String,
    val size: Long,
    val durationMs: Long,
    val dateAddedSec: Long
) {
    /** The name normalised for the search (see AudioSearch). */
    val searchKey: String = AudioSearch.normalize(name)
    val key: String get() = uri.toString()
    val folderName: String get() = folderPath.substringAfterLast('/')
}

/** A folder that holds audio files; [items] are newest first and never empty. */
internal class AudioFolder(val path: String, val items: List<AudioItem>) {
    val name: String get() = if (path.isEmpty()) ROOT_NAME else path.substringAfterLast('/')
    val newestSec: Long = items.maxOf { it.dateAddedSec }

    companion object {
        val ROOT_NAME: String get() = tr("التخزين الداخلي", "Internal storage")
    }
}

internal object AudioAccess {
    /** Android 13+ asks per media type; older versions use the single storage permission. */
    fun permission(): String =
        if (Build.VERSION.SDK_INT >= 33) "android.permission.READ_MEDIA_AUDIO" else Manifest.permission.READ_EXTERNAL_STORAGE

    fun granted(context: Context): Boolean =
        ContextCompat.checkSelfPermission(context, permission()) == PackageManager.PERMISSION_GRANTED
}

/**
 * Which ticked Uris are songs, for the badge on the music tab. A song found in MediaStore.Audio has "/audio/" in its Uri;
 * the few that were found another way (an .opus the system did not index as audio) are registered here when the list
 * is read.
 */
internal object AudioUris {
    private val extra: MutableSet<String> = ConcurrentHashMap.newKeySet()

    fun register(uris: List<Uri>) {
        for (uri in uris) extra.add(uri.toString())
    }

    fun isAudio(uriText: String): Boolean = uriText.contains("/audio/") || uriText in extra
}

internal object AudioRepo {
    // MediaStore column names (stable since API 1 / 29; spelled out like in MediaData.kt)
    private const val C_ID = "_id"
    private const val C_NAME = "_display_name"
    private const val C_SIZE = "_size"
    private const val C_DATE_ADDED = "date_added"
    private const val C_DURATION = "duration"
    private const val C_MIME = "mime_type"
    private const val C_RELATIVE_PATH = "relative_path"
    private const val C_DATA = "_data"

    private const val DISK_SCAN_MAX_DEPTH = 6
    private const val DISK_SCAN_MAX_FILES = 2000

    /**
     * Every song of the device, newest first, without voice notes and system sounds. Slow on big libraries: call from a
     * background thread. Songs the system did not index as audio are added from two more sources, each failing alone
     * without losing the others: the Files table of MediaStore, and (Android 9 and older) a scan of the storage.
     */
    fun load(context: Context): List<AudioItem> {
        val fromAudio = queryAudioTable(context)
        val known = HashSet<Long>(fromAudio.size * 2)
        for (item in fromAudio) known.add(item.id)
        val viaFiles = runCatching { queryUnindexedAudio(context, known) }.getOrDefault(emptyList())
        val viaDisk = runCatching { scanDiskForUnindexedAudio(context, viaFiles + fromAudio) }.getOrDefault(emptyList())
        val extras = viaFiles + viaDisk
        if (extras.isEmpty()) return fromAudio
        AudioUris.register(extras.map { it.uri })
        // one row per Uri: the list uses it as the key of the row
        return (fromAudio + extras).distinctBy { it.key }.sortedByDescending { it.dateAddedSec }
    }

    /** The folders that hold audio, the one with the newest song first. */
    fun folders(items: List<AudioItem>): List<AudioFolder> =
        items.groupBy { it.folderPath }
            .map { (path, list) -> AudioFolder(path, list) }
            .sortedByDescending { it.newestSec }

    private fun folderOf(useRelativePath: Boolean, raw: String?): String =
        if (useRelativePath) (raw ?: "").trim('/') else legacyFolderOf(raw)

    @Suppress("DEPRECATION")
    private fun queryAudioTable(context: Context): List<AudioItem> {
        val collection = MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
        // Android 10+: RELATIVE_PATH gives the folder directly ("Music/Rock/"). Older: DATA is the whole path.
        val useRelativePath = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
        val pathColumn = if (useRelativePath) C_RELATIVE_PATH else C_DATA
        val projection = arrayOf(C_ID, C_NAME, C_DURATION, C_SIZE, C_DATE_ADDED, pathColumn)

        val cursor = try {
            context.contentResolver.query(collection, projection, null, null, "$C_DATE_ADDED DESC")
        } catch (e: SecurityException) {
            null
        }
        if (cursor == null) return emptyList()

        val items = ArrayList<AudioItem>()
        cursor.use { c ->
            val iId = c.getColumnIndexOrThrow(C_ID)
            val iName = c.getColumnIndexOrThrow(C_NAME)
            val iDuration = c.getColumnIndexOrThrow(C_DURATION)
            val iSize = c.getColumnIndexOrThrow(C_SIZE)
            val iDate = c.getColumnIndexOrThrow(C_DATE_ADDED)
            val iPath = c.getColumnIndexOrThrow(pathColumn)
            while (c.moveToNext()) {
                val size = if (c.isNull(iSize)) 0L else c.getLong(iSize)
                if (size <= 0L) continue   // empty or half-written rows
                val name = if (c.isNull(iName)) "audio" else c.getString(iName)
                val folder = folderOf(useRelativePath, if (c.isNull(iPath)) null else c.getString(iPath))
                if (AudioExclusion.isHidden(folder, name)) continue
                val id = c.getLong(iId)
                items.add(
                    AudioItem(
                        uri = ContentUris.withAppendedId(collection, id),
                        id = id,
                        name = name,
                        folderPath = folder,
                        size = size,
                        durationMs = if (c.isNull(iDuration)) 0L else c.getLong(iDuration),
                        dateAddedSec = if (c.isNull(iDate)) 0L else c.getLong(iDate)
                    )
                )
            }
        }
        return items
    }

    /**
     * .opus (and its relatives) is what the system often does not index as audio: voice notes, and what is downloaded
     * from the internet. They are read from the general Files table instead, skipping what the audio table gave.
     * Needs no extra permission; a phone that refuses the query just gives no extras (caught by the caller).
     */
    @Suppress("DEPRECATION")
    private fun queryUnindexedAudio(context: Context, knownIds: Set<Long>): List<AudioItem> {
        val filesCollection = MediaStore.Files.getContentUri("external")
        val useRelativePath = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
        val pathColumn = if (useRelativePath) C_RELATIVE_PATH else C_DATA
        val projection = arrayOf(C_ID, C_NAME, C_SIZE, C_DATE_ADDED, C_MIME, pathColumn)

        // by extension and by MIME type: some phones leave the MIME type empty for these files
        val extensions = listOf("opus", "oga", "weba", "mka")
        val extClauses = extensions.joinToString(" OR ") { "$C_NAME LIKE ?" }
        val selection = "(($extClauses) OR $C_MIME IN (?, ?, ?)) AND ($C_SIZE > 0)"
        val args = (extensions.map { "%.$it" } + listOf("audio/opus", "audio/ogg", "application/ogg")).toTypedArray()

        val cursor = context.contentResolver.query(filesCollection, projection, selection, args, "$C_DATE_ADDED DESC")
            ?: return emptyList()
        val extras = ArrayList<AudioItem>()
        cursor.use { c ->
            val iId = c.getColumnIndexOrThrow(C_ID)
            val iName = c.getColumnIndexOrThrow(C_NAME)
            val iSize = c.getColumnIndexOrThrow(C_SIZE)
            val iDate = c.getColumnIndexOrThrow(C_DATE_ADDED)
            val iPath = c.getColumnIndexOrThrow(pathColumn)
            while (c.moveToNext()) {
                val id = c.getLong(iId)
                if (id in knownIds) continue
                if (c.isNull(iName)) continue
                val name = c.getString(iName)
                val folder = folderOf(useRelativePath, if (c.isNull(iPath)) null else c.getString(iPath))
                if (AudioExclusion.isHidden(folder, name)) continue
                extras.add(
                    AudioItem(
                        // the Files Uri, not the audio one: MediaProvider only opens audio/media/{id} for rows it
                        // classified as audio, and these were not
                        uri = ContentUris.withAppendedId(filesCollection, id),
                        id = id,
                        name = name,
                        folderPath = folder,
                        size = if (c.isNull(iSize)) 0L else c.getLong(iSize),
                        durationMs = 0L,   // not in this table; the row simply shows no duration
                        dateAddedSec = if (c.isNull(iDate)) 0L else c.getLong(iDate)
                    )
                )
            }
        }
        return extras
    }

    /**
     * Android 9 and older only: .opus files that left no trace in any MediaStore table are found by walking the storage.
     * From Android 10 the system indexes .opus by itself and Scoped Storage forbids reading other apps' files anyway.
     * Depth and count are limited so a huge folder or a loop of links cannot freeze a weak phone. Such a file has no
     * MediaStore id, so it gets a stable negative one made from its path.
     */
    @Suppress("DEPRECATION")
    private fun scanDiskForUnindexedAudio(context: Context, alreadyFound: List<AudioItem>): List<AudioItem> {
        if (Build.VERSION.SDK_INT > Build.VERSION_CODES.P) return emptyList()
        val hasPermission = ContextCompat.checkSelfPermission(context, Manifest.permission.READ_EXTERNAL_STORAGE) ==
            PackageManager.PERMISSION_GRANTED
        if (!hasPermission) return emptyList()
        val root = Environment.getExternalStorageDirectory() ?: return emptyList()
        if (!root.canRead()) return emptyList()

        val knownPaths = HashSet<String>(alreadyFound.size * 2)
        for (item in alreadyFound) {
            knownPaths.add(if (item.folderPath.isEmpty()) item.name else "${item.folderPath}/${item.name}")
        }

        val found = ArrayList<AudioItem>()
        val rootPath = root.absolutePath

        fun walk(dir: File, depth: Int) {
            if (depth > DISK_SCAN_MAX_DEPTH || found.size >= DISK_SCAN_MAX_FILES) return
            val children = dir.listFiles() ?: return
            for (child in children) {
                if (found.size >= DISK_SCAN_MAX_FILES) return
                val name = child.name
                if (name.startsWith(".")) continue   // hidden: caches, .thumbnails, .nomedia
                if (child.isDirectory) {
                    if (depth == 0 && name == "Android") continue   // other apps' data: closed, slow, no music of the user
                    val relDir = child.absolutePath.removePrefix(rootPath).trim('/')
                    if (AudioExclusion.isHiddenFolder(relDir)) continue   // WhatsApp and the like: skipped whole
                    walk(child, depth + 1)
                } else if (child.isFile && name.endsWith(".opus", ignoreCase = true)) {
                    val relParent = child.parent?.removePrefix(rootPath)?.trim('/') ?: ""
                    if (AudioExclusion.isHidden(relParent, name)) continue
                    val relPath = if (relParent.isEmpty()) name else "$relParent/$name"
                    if (relPath in knownPaths) continue
                    val size = child.length()
                    if (size <= 0L) continue
                    found.add(
                        AudioItem(
                            uri = Uri.fromFile(child),
                            id = syntheticIdFor(child.absolutePath),
                            name = name,
                            folderPath = relParent,
                            size = size,
                            durationMs = 0L,
                            dateAddedSec = child.lastModified() / 1000L
                        )
                    )
                }
            }
        }
        walk(root, 0)
        return found
    }

    /** Negative so it never meets a real (positive) MediaStore id; made from the path so it stays the same between reads. */
    private fun syntheticIdFor(path: String): Long = -((path.hashCode().toLong() and 0x7FFFFFFFL) + 1L)

    /** Android 9 and older: the folder of a file from its whole path, relative to the storage root when possible. */
    @Suppress("DEPRECATION")
    private fun legacyFolderOf(dataPath: String?): String {
        if (dataPath.isNullOrEmpty()) return ""
        val parent = File(dataPath).parent ?: return ""
        val root = Environment.getExternalStorageDirectory().absolutePath
        return if (parent == root) "" else parent.removePrefix("$root/")
    }
}

/**
 * The embedded cover of a song (ID3 APIC in mp3, covr in m4a, PICTURE in flac / ogg / opus), read with
 * MediaMetadataRetriever. A small bitmap in a byte-sized LruCache and at most two reads at a time, so a fast scroll
 * through hundreds of songs cannot exhaust a 2 GB phone. A song with no cover is remembered too, because that is the
 * usual case and reading the header again on every scroll would cost as much as finding a cover.
 */
internal object AudioCovers {
    private val cache = object : LruCache<String, Bitmap>(cacheKb()) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount / 1024
    }
    private val withoutCover = LruCache<String, Boolean>(4000)
    private val gate = Semaphore(2)

    private fun cacheKb(): Int = (Runtime.getRuntime().maxMemory() / 1024 / 8).toInt().coerceIn(4 * 1024, 48 * 1024)

    private fun keyOf(uri: Uri, px: Int) = "$uri@$px"

    fun peek(uri: Uri, px: Int): Bitmap? = cache.get(keyOf(uri, px))

    /** The cover scaled down to about [px] on its short side, or null when the file has none (or cannot be read). */
    suspend fun load(context: Context, uri: Uri, px: Int): Bitmap? {
        val key = keyOf(uri, px)
        cache.get(key)?.let { return it }
        val song = uri.toString()
        if (withoutCover.get(song) != null) return null
        val app = context.applicationContext
        val bitmap = gate.withPermit { withContext(Dispatchers.IO) { extract(app, uri, px) } }
        if (bitmap != null) cache.put(key, bitmap) else withoutCover.put(song, true)
        return bitmap
    }

    private fun extract(context: Context, uri: Uri, px: Int): Bitmap? {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(context, uri)
            val bytes = retriever.embeddedPicture
            if (bytes == null) {
                null
            } else {
                // measure first, then decode scaled down: a cover can be 1000 x 1000 or more
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
                    null
                } else {
                    var sample = 1
                    while (bounds.outWidth / (sample * 2) >= px && bounds.outHeight / (sample * 2) >= px) sample *= 2
                    val options = BitmapFactory.Options().apply { inSampleSize = sample }
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
                }
            }
        } catch (e: Throwable) {
            null
        } finally {
            try {
                retriever.release()
            } catch (e: Exception) {
                // nothing left to free
            }
        }
    }
}
