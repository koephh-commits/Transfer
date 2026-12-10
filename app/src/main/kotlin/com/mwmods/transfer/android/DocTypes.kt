// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) MWMods

package com.mwmods.transfer.android

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Archive
import androidx.compose.material.icons.filled.Article
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.InsertDriveFile
import androidx.compose.material.icons.filled.Movie
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.PictureAsPdf
import androidx.compose.material.icons.filled.Android
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector

/**
 * Categorization and vector icons for files, especially documents (PDF, Office, Text, etc.).
 */
internal object DocTypes {

    private val pdfExt = setOf("pdf")
    private val wordExt = setOf("doc", "docx", "odt", "rtf")
    private val sheetExt = setOf("xls", "xlsx", "csv", "ods")
    private val presExt = setOf("ppt", "pptx", "odp")
    private val textExt = setOf("txt", "md", "log", "json", "xml", "html", "htm")
    private val bookExt = setOf("epub", "mobi", "djvu", "cbr", "cbz")

    val docExtensions = pdfExt + wordExt + sheetExt + presExt + textExt + bookExt

    private val imageExt = setOf("jpg", "jpeg", "png", "gif", "webp", "bmp", "heic", "heif", "svg", "dng")
    private val videoExt = setOf("mp4", "mkv", "avi", "mov", "wmv", "flv", "webm", "3gp", "m4v", "mpeg", "ts")
    private val audioExt = setOf("mp3", "m4a", "aac", "wav", "flac", "ogg", "opus", "wma", "amr", "m4b")
    private val archiveExt = setOf("zip", "rar", "7z", "tar", "gz", "bz2", "xz")
    private val appExt = setOf("apk", "xapk", "apks", "apkm")

    fun isDocument(fileName: String): Boolean {
        val ext = fileName.substringAfterLast('.', "").lowercase()
        return ext in docExtensions
    }

    fun isMedia(fileName: String): Boolean {
        val ext = fileName.substringAfterLast('.', "").lowercase()
        return ext in imageExt || ext in videoExt || ext in audioExt
    }

    fun isArchive(fileName: String): Boolean {
        val ext = fileName.substringAfterLast('.', "").lowercase()
        return ext in archiveExt || ext in appExt
    }

    /**
     * Returns an appropriate Material Vector icon for the given file or directory.
     */
    fun vectorIconFor(fileName: String, isDir: Boolean): ImageVector {
        if (isDir) return Icons.Filled.Folder
        val ext = fileName.substringAfterLast('.', "").lowercase()
        return when {
            ext in pdfExt -> Icons.Filled.PictureAsPdf
            ext in wordExt -> Icons.Filled.Description
            ext in sheetExt -> Icons.Filled.Article
            ext in presExt -> Icons.Filled.Description
            ext in textExt || ext in bookExt -> Icons.Filled.Description
            ext in imageExt -> Icons.Filled.Image
            ext in videoExt -> Icons.Filled.Movie
            ext in audioExt -> Icons.Filled.MusicNote
            ext in appExt -> Icons.Filled.Android
            ext in archiveExt -> Icons.Filled.Archive
            else -> Icons.Filled.InsertDriveFile
        }
    }

    /**
     * Returns a modern thematic accent color for the vector icon badge.
     */
    fun colorFor(fileName: String, isDir: Boolean): Color {
        if (isDir) return Color(0xFFF59E0B) // Amber
        val ext = fileName.substringAfterLast('.', "").lowercase()
        return when {
            ext in pdfExt -> Color(0xFFEF4444)     // Crimson Red for PDF
            ext in wordExt -> Color(0xFF2563EB)    // Royal Blue for Word
            ext in sheetExt -> Color(0xFF10B981)   // Emerald Green for Excel
            ext in presExt -> Color(0xFFF97316)    // Orange for PowerPoint
            ext in textExt -> Color(0xFF6B7280)    // Slate Gray for Text
            ext in bookExt -> Color(0xFF8B5CF6)    // Purple for eBooks
            ext in imageExt -> Color(0xFF06B6D4)   // Cyan for Images
            ext in videoExt -> Color(0xFF8B5CF6)   // Violet for Video
            ext in audioExt -> Color(0xFFEC4899)   // Pink for Audio
            ext in appExt -> Color(0xFF10B981)     // Green for APK
            ext in archiveExt -> Color(0xFF6366F1) // Indigo for Archives
            else -> Color(0xFF64748B)              // Neutral slate
        }
    }
}
