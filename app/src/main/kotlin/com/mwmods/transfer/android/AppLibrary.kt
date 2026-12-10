// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) MWMods

package com.mwmods.transfer.android

import android.content.Context
import com.mwmods.transfer.core.FileSink
import java.io.FileInputStream
import java.io.OutputStream
import java.util.concurrent.Executors
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Apps that arrive through the app-to-app transfer are installed from a private folder that is cleared at the
 * next transfer. So that they also show in the Library, a copy goes to Download/<app name>/Apps:
 *   one APK            -> "<name>.apk"   (opens in the system installer)
 *   base + split APKs  -> "<name>.apks"  (a zip of all of them; the Library installs it in one session)
 * The copy runs in the background, one app after the other.
 */
internal object AppLibrary {
    private val io = Executors.newSingleThreadExecutor()

    fun saveAsync(context: Context, apps: List<ReceivedApp>) {
        if (apps.isEmpty()) return
        val app = context.applicationContext
        io.execute {
            val sink = AndroidDestinationResolver(app).downloadsSink() ?: return@execute
            for (received in apps) {
                runCatching { save(app, sink, received) }
            }
        }
    }

    private fun save(context: Context, sink: FileSink, app: ReceivedApp) {
        val files = app.apkFiles.filter { it.isFile }
        if (files.isEmpty()) return
        val name = safeName(app.label.ifBlank { app.packageName })
        val meta = ApkMeta(app.packageName, app.label.ifBlank { app.packageName }, app.versionName, app.versionCode, app.icon)
        if (files.size == 1) {
            val path = "Apps/$name.apk"
            try {
                sink.open(path).use { out ->
                    FileInputStream(files[0]).use { input -> input.copyTo(out, BUFFER) }
                }
            } catch (e: Exception) {
                sink.discard(path)
                throw e
            }
            // the name, version and icon are remembered next to the file, so the Library shows them without opening it
            ApkMetaStore.put(context, path, files[0].length(), meta)
        } else {
            val path = "Apps/$name.apks"
            var written = 0L
            try {
                // the APKs are compressed already: the zip only gathers them
                val counted = CountingOutput(sink.open(path))
                ZipOutputStream(counted).use { zip ->
                    zip.setLevel(Deflater.NO_COMPRESSION)
                    for (file in files) {
                        zip.putNextEntry(ZipEntry(file.name))
                        FileInputStream(file).use { input -> input.copyTo(zip, BUFFER) }
                        zip.closeEntry()
                    }
                }
                written = counted.count
            } catch (e: Exception) {
                sink.discard(path)
                throw e
            }
            ApkMetaStore.put(context, path, written, meta)
        }
    }

    private class CountingOutput(private val out: OutputStream) : OutputStream() {
        var count = 0L
            private set

        override fun write(b: Int) {
            out.write(b)
            count++
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            out.write(b, off, len)
            count += len
        }

        override fun flush() = out.flush()
        override fun close() = out.close()
    }

    private fun safeName(raw: String): String {
        val clean = raw.replace(Regex("[\\\\/:*?\"<>|\\u0000]"), " ").trim().trimEnd('.', ' ').take(80)
        return clean.ifEmpty { "app" }
    }

    private const val BUFFER = 256 * 1024
}

/** An app file the Library can install: one APK, or an archive of APKs. */
internal fun isAppFile(fileName: String): Boolean =
    fileName.substringAfterLast('.', "").lowercase() == "apk" || isAppArchive(fileName)

/** The archive formats the Library installs itself (a zip holding the APKs). */
internal fun isAppArchive(fileName: String): Boolean {
    val ext = fileName.substringAfterLast('.', "").lowercase()
    return ext == "apks" || ext == "xapk" || ext == "apkm"
}
