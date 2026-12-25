// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) MWMods

package com.mwmods.transfer.android

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.Settings
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import com.mwmods.transfer.core.FileSource
import com.mwmods.transfer.core.JavaFileSource
import com.mwmods.transfer.core.Protocol
import java.io.File

/*
 * In-app file browser: data layer. No Compose in this file.
 * Browsing uses plain java.io.File, so it needs real storage access:
 *   Android 10 and below : the READ_EXTERNAL_STORAGE permission
 *   Android 11+          : "All files access" (one switch in system Settings, not a file picker)
 * Android/data and Android/obb of other apps stay unreadable on Android 11+ (a system rule).
 */

internal class StorageRoot(val label: String, val dir: File)

internal enum class FileCategoryFilter(private val ar: String, private val en: String) {
    ALL("الكل", "All"),
    DOCUMENTS("المستندات", "Documents"),
    MEDIA("الوسائط", "Media"),
    ARCHIVES("المضغوطة", "Archives");

    val label: String get() = tr(ar, en)
}

internal object FileAccess {

    fun hasAccess(context: Context): Boolean =
        if (Build.VERSION.SDK_INT >= 30) {
            Environment.isExternalStorageManager()
        } else {
            ContextCompat.checkSelfPermission(context, Manifest.permission.READ_EXTERNAL_STORAGE) ==
                PackageManager.PERMISSION_GRANTED
        }

    @RequiresApi(30)
    fun allFilesIntent(context: Context): Intent =
        Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:${context.packageName}"))

    /** Internal storage first, then SD card / USB volumes. */
    fun volumes(context: Context): List<StorageRoot> {
        @Suppress("DEPRECATION")
        val primary = Environment.getExternalStorageDirectory()
        val out = ArrayList<StorageRoot>()
        out.add(StorageRoot(tr("التخزين الداخلي", "Internal storage"), primary))
        // the app-specific folder of every volume sits at <volume root>/Android/data/<package>/files
        for (dir in ContextCompat.getExternalFilesDirs(context, null)) {
            val path = dir?.absolutePath ?: continue
            val cut = path.indexOf("/Android/data")
            if (cut <= 0) continue
            val root = File(path.substring(0, cut))
            if (out.none { it.dir.absolutePath == root.absolutePath }) {
                out.add(StorageRoot(tr("بطاقة الذاكرة (${root.name})", "SD card (${root.name})"), root))
            }
        }
        return out.filter { it.dir.exists() }
    }

    /** Common folders of the internal storage that exist on this phone. */
    fun shortcuts(): List<StorageRoot> {
        @Suppress("DEPRECATION")
        val primary = Environment.getExternalStorageDirectory()
        val wanted = listOf(
            "Download" to tr("التنزيلات", "Downloads"),
            "DCIM" to tr("الكاميرا", "Camera"),
            "Pictures" to tr("الصور", "Pictures"),
            "Movies" to tr("الأفلام", "Movies"),
            "Music" to tr("الموسيقى", "Music"),
            "Documents" to tr("المستندات", "Documents")
        )
        return wanted.map { (folder, label) -> StorageRoot(label, File(primary, folder)) }.filter { it.dir.isDirectory }
    }


    /** Folders first, then by name; hidden (dot) entries are left out. null = this folder cannot be read. */
    fun list(dir: File, filter: FileCategoryFilter = FileCategoryFilter.ALL): List<File>? {
        val all = dir.listFiles() ?: return null
        return all
            .filter { file ->
                if (file.name.startsWith(".")) return@filter false
                if (file.isDirectory) return@filter true
                when (filter) {
                    FileCategoryFilter.ALL -> true
                    FileCategoryFilter.DOCUMENTS -> DocTypes.isDocument(file.name)
                    FileCategoryFilter.MEDIA -> DocTypes.isMedia(file.name)
                    FileCategoryFilter.ARCHIVES -> DocTypes.isArchive(file.name)
                }
            }
            .map { it to it.isDirectory }
            .sortedWith(compareBy<Pair<File, Boolean>>({ !it.second }, { it.first.name.lowercase() }))
            .map { it.first }
    }

    fun iconFor(name: String, isDir: Boolean): String {
        if (isDir) return "📁"
        return when (name.substringAfterLast('.', "").lowercase()) {
            "jpg", "jpeg", "png", "gif", "webp", "bmp", "heic", "heif" -> "🖼️"
            "mp4", "mkv", "avi", "mov", "3gp", "webm", "m4v" -> "🎬"
            "mp3", "m4a", "aac", "wav", "flac", "ogg", "opus", "amr" -> "🎵"
            "pdf", "doc", "docx", "xls", "xlsx", "ppt", "pptx", "txt", "odt" -> "📄"
            "apk", "xapk", "apks", "zip", "rar", "7z", "tar", "gz" -> "📦"
            else -> "📎"
        }
    }
}

/** Turns ticked paths (files and whole folders) from the in-app browser into streamable sources. */
internal object PathSources {
    /** Far below the protocol limit of 200 000 files per group. */
    private const val MAX_FILES = 150_000
    private const val MAX_DEPTH = 40

    /**
     * [used] holds the names already taken at the top level (so a file and a Uri-picked file with
     * the same name stay distinct). Folders keep their structure: Folder/sub/file.
     * Slow for big folders: call from a background thread.
     */
    fun build(paths: Collection<String>, used: MutableSet<String>): List<FileSource> {
        val picked = paths.map { File(it) }.filter { it.exists() && it.canRead() }
        val folders = picked.filter { it.isDirectory }
        val out = ArrayList<FileSource>()
        for (item in picked) {
            // something inside a ticked folder is already sent together with that folder
            val inside = folders.any { it != item && item.absolutePath.startsWith(it.absolutePath + File.separator) }
            if (inside) continue
            if (item.isDirectory) addFolder(item, used, out) else addFile(item, used, out)
            if (out.size >= MAX_FILES) break
        }
        return out
    }

    private fun addFile(file: File, used: MutableSet<String>, out: MutableList<FileSource>) {
        val rel = uniqueName(safeSegment(file.name), used)
        if (Protocol.isSafeRelPath(rel)) out.add(JavaFileSource(file, rel))
    }

    private fun addFolder(root: File, used: MutableSet<String>, out: MutableList<FileSource>) {
        val top = uniqueName(safeSegment(root.name), used)
        for (file in root.walkTopDown().maxDepth(MAX_DEPTH)) {
            if (out.size >= MAX_FILES) return
            if (!file.isFile || !file.canRead()) continue
            val parts = file.relativeTo(root).invariantSeparatorsPath.split('/').map { safeSegment(it) }
            val rel = top + "/" + parts.joinToString("/")
            if (Protocol.isSafeRelPath(rel)) out.add(JavaFileSource(file, rel))
        }
    }

    private fun safeSegment(raw: String): String {
        val cleaned = raw.replace('\\', '_').replace('\u0000', '_').trim()
        return if (cleaned.isEmpty() || cleaned == "." || cleaned == "..") "_" else cleaned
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
