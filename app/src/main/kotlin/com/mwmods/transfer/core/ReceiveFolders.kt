// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) MWMods

package com.mwmods.transfer.core

import java.io.InputStream
import java.io.OutputStream

/** Sub-folders of the app's own folder; every received file lands in exactly one of them. */
enum class ReceiveCategory(val dir: String) {
    APPS("Apps"),
    VIDEOS("Videos"),
    AUDIO("Audio"),
    IMAGES("Images"),
    FILES("Files")   // anything not recognised, and whole folders that were sent with their structure
}

object ReceiveFolders {
    private val apps = setOf("apk", "apks", "xapk", "apkm")
    private val videos = setOf(
        "mp4", "mkv", "avi", "mov", "wmv", "flv", "webm", "3gp", "3g2", "m4v", "mpg", "mpeg", "ogv", "mts", "m2ts"
    )
    private val audio = setOf(
        "mp3", "m4a", "aac", "wav", "flac", "ogg", "oga", "opus", "wma", "amr", "mid", "midi", "m4b", "aiff", "aif"
    )
    private val images = setOf(
        "jpg", "jpeg", "png", "gif", "webp", "bmp", "heic", "heif", "tif", "tiff", "dng"
    )

    fun categoryOf(fileName: String): ReceiveCategory {
        val dot = fileName.lastIndexOf('.')
        if (dot < 0 || dot == fileName.length - 1) return ReceiveCategory.FILES
        val ext = fileName.substring(dot + 1).lowercase()
        return when (ext) {
            in apps -> ReceiveCategory.APPS
            in videos -> ReceiveCategory.VIDEOS
            in audio -> ReceiveCategory.AUDIO
            in images -> ReceiveCategory.IMAGES
            else -> ReceiveCategory.FILES
        }
    }

    /**
     * The path inside the app folder. A single file goes to the folder of its type. A file that
     * came from a sent folder (its path has a '/') keeps the folder together under Files, so the
     * folder is not scattered over the type folders.
     */
    fun targetPath(relPath: String): String =
        if (relPath.contains('/')) "${ReceiveCategory.FILES.dir}/$relPath"
        else "${categoryOf(relPath).dir}/$relPath"

    /** The reverse of [targetPath]: the type folder is the first segment ("Videos/a.mp4" -> VIDEOS). Unknown folder -> FILES. */
    fun categoryOfTargetPath(path: String): ReceiveCategory {
        val clean = path.trimStart('/')
        if (!clean.contains('/')) return categoryOf(clean)   // a file lying directly in the app folder: go by its extension
        val first = clean.substringBefore('/')
        return ReceiveCategory.values().firstOrNull { it.dir == first } ?: ReceiveCategory.FILES
    }
}

/** Puts every file into its type folder; every call goes through [ReceiveFolders.targetPath], so they all agree. */
class CategorizedSink(private val inner: FileSink) : FileSink {
    private fun map(relPath: String) = ReceiveFolders.targetPath(relPath)

    override fun open(relPath: String): OutputStream = inner.open(map(relPath))
    override fun discard(relPath: String) = inner.discard(map(relPath))
    override fun commit(relPath: String): String = inner.commit(map(relPath))
    override fun partialLength(relPath: String, size: Long): Long = inner.partialLength(map(relPath), size)
    override fun readPartial(relPath: String): InputStream = inner.readPartial(map(relPath))
    override fun openResume(relPath: String, length: Long): OutputStream = inner.openResume(map(relPath), length)
    override fun suspend(relPath: String) = inner.suspend(map(relPath))
    override fun hasComplete(location: String, size: Long): Boolean = inner.hasComplete(location, size)
}
