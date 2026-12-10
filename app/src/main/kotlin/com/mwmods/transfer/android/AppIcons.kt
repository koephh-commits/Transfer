// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) MWMods

package com.mwmods.transfer.android

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.drawable.Drawable
import android.net.Uri
import android.util.Base64
import android.util.LruCache
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.core.graphics.drawable.toBitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.zip.ZipInputStream

/**
 * What identifies an app on screen: its name, version and icon. They travel with the app (in the offer), and are
 * also read from the APK itself, so a card looks right even when the app is not installed on this phone.
 */
internal class ApkMeta(
    val packageName: String,
    val label: String,
    val versionName: String?,
    val versionCode: Long,
    /** Base64 PNG, small (see [AppIcons.encode]); null when the APK has no usable icon. */
    val icon: String?
)

internal object AppIcons {
    /** Sent icons: 72 px, and 48 px if that still does not fit (the offer's strings are limited to 64 KB). */
    private val SIZES = intArrayOf(72, 48)
    private const val MAX_BASE64 = 30_000

    private val decoded = LruCache<String, ImageBitmap>(96)

    /** The icon of an installed app, ready to travel in an offer. Null when it cannot be made. */
    fun encodeInstalled(context: Context, packageName: String): String? = try {
        encode(context.packageManager.getApplicationIcon(packageName))
    } catch (e: Exception) {
        null
    }

    fun encode(drawable: Drawable): String? {
        for (size in SIZES) {
            val png = try {
                val out = ByteArrayOutputStream()
                drawable.toBitmap(size, size).compress(Bitmap.CompressFormat.PNG, 100, out)
                out.toByteArray()
            } catch (e: Throwable) {
                return null
            }
            val text = Base64.encodeToString(png, Base64.NO_WRAP)
            if (text.length <= MAX_BASE64) return text
        }
        return null
    }

    fun peek(encoded: String?): ImageBitmap? = if (encoded.isNullOrEmpty()) null else decoded.get(encoded)

    /** Null when [encoded] is absent or not a picture (a corrupt or hostile value never crashes the card). */
    fun decode(encoded: String?): ImageBitmap? {
        if (encoded.isNullOrEmpty() || encoded.length > MAX_BASE64 * 2) return null
        decoded.get(encoded)?.let { return it }
        return try {
            val bytes = Base64.decode(encoded, Base64.DEFAULT)
            val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return null
            if (bitmap.width > 512 || bitmap.height > 512) return null
            val image = bitmap.asImageBitmap()
            decoded.put(encoded, image)
            image
        } catch (e: Throwable) {
            null
        }
    }

    /**
     * Name, version and icon read from an APK file (the file name must end with ".apk" for the system to read it).
     * Null when the file is not a readable APK. Call from a background thread.
     */
    @Suppress("DEPRECATION")
    fun readApk(context: Context, apk: File): ApkMeta? = try {
        val pm = context.packageManager
        val info = pm.getPackageArchiveInfo(apk.path, 0)
        val app = info?.applicationInfo
        if (info == null || app == null) {
            null
        } else {
            // without these the system cannot load the label and the icon from the file
            app.sourceDir = apk.path
            app.publicSourceDir = apk.path
            val label = app.loadLabel(pm).toString().ifBlank { info.packageName }
            val code = if (android.os.Build.VERSION.SDK_INT >= 28) info.longVersionCode else info.versionCode.toLong()
            ApkMeta(info.packageName, label, info.versionName, code, runCatching { encode(app.loadIcon(pm)) }.getOrNull())
        }
    } catch (e: Throwable) {
        null
    }
}

/**
 * The name, version and icon of the apps in the Library. Remembered in small files, so each APK is opened once:
 * [AppLibrary] writes the entry when the app arrives; files that came another way are read when first shown.
 */
internal object ApkMetaStore {
    private val memory = HashMap<String, ApkMeta?>()
    private val lock = Mutex()

    /** Largest file that is read to find its name and icon (it is copied to a private file first). */
    private const val MAX_SCAN_BYTES = 400L * 1024 * 1024

    private fun key(relPath: String, size: Long) = relPath + "|" + size

    private fun fileFor(context: Context, key: String): File {
        val hash = MessageDigest.getInstance("SHA-1").digest(key.toByteArray()).joinToString("") { "%02x".format(it) }
        return File(File(context.filesDir, "apk-meta"), "$hash.json")
    }

    fun put(context: Context, relPath: String, size: Long, meta: ApkMeta) {
        val k = key(relPath, size)
        synchronized(memory) { memory[k] = meta }
        runCatching {
            val file = fileFor(context, k)
            file.parentFile?.mkdirs()
            val json = JSONObject()
                .put("p", meta.packageName)
                .put("l", meta.label)
                .put("v", meta.versionName ?: JSONObject.NULL)
                .put("c", meta.versionCode)
                .put("i", meta.icon ?: JSONObject.NULL)
            file.writeText(json.toString())
        }
    }

    private fun load(context: Context, k: String): ApkMeta? = try {
        val file = fileFor(context, k)
        if (!file.isFile) {
            null
        } else {
            val json = JSONObject(file.readText())
            ApkMeta(
                json.getString("p"), json.getString("l"),
                if (json.isNull("v")) null else json.getString("v"),
                json.getLong("c"),
                if (json.isNull("i")) null else json.getString("i")
            )
        }
    } catch (e: Exception) {
        null
    }

    /** What is known without opening anything. */
    fun cached(relPath: String, size: Long): ApkMeta? = synchronized(memory) { memory[key(relPath, size)] }

    /**
     * The meta of one library file: remembered, or read from the file (one file at a time, so scrolling a long list
     * does not copy many big files at once).
     */
    suspend fun metaOf(context: Context, item: LibraryItem): ApkMeta? {
        val k = key(item.entry.relPath, item.entry.size)
        synchronized(memory) { if (memory.containsKey(k)) return memory[k] }
        return withContext(Dispatchers.IO) {
            lock.withLock {
                synchronized(memory) { if (memory.containsKey(k)) return@withLock memory[k] }
                val found = load(context, k) ?: scan(context, item)
                if (found != null) put(context, item.entry.relPath, item.entry.size, found)
                synchronized(memory) { memory[k] = found }
                found
            }
        }
    }

    /** Opens the file (or the base APK inside an .apks) and reads its name and icon. */
    private fun scan(context: Context, item: LibraryItem): ApkMeta? {
        if (item.entry.size > MAX_SCAN_BYTES) return null
        val app = context.applicationContext
        val tmp = File(app.cacheDir, "meta-scan.apk")
        return try {
            val archive = isAppArchive(item.entry.name)
            val ok = if (archive) copyBaseApk(app, item.uri, tmp) else copyWhole(app, item.uri, tmp)
            if (ok) AppIcons.readApk(app, tmp) else null
        } catch (e: Throwable) {
            null
        } finally {
            tmp.delete()
        }
    }

    private fun copyWhole(context: Context, uri: Uri, to: File): Boolean {
        val input = context.contentResolver.openInputStream(uri) ?: return false
        input.use { i -> FileOutputStream(to).use { o -> i.copyTo(o, 128 * 1024) } }
        return true
    }

    /** The main APK of a zip of APKs: "base.apk" if there is one, otherwise the first one that is not a "config" split. */
    private fun copyBaseApk(context: Context, uri: Uri, to: File): Boolean {
        val input = context.contentResolver.openInputStream(uri) ?: return false
        return ZipInputStream(input).use { zip ->
            var fallback = false
            while (true) {
                val entry = zip.nextEntry ?: break
                val name = entry.name.substringAfterLast('/')
                if (entry.isDirectory || !name.endsWith(".apk", ignoreCase = true)) continue
                val isBase = name.equals("base.apk", true)
                val isConfig = name.startsWith("config.", true) || name.startsWith("split_", true)
                if (isBase || (!isConfig && !fallback)) {
                    FileOutputStream(to).use { out -> zip.copyTo(out, 128 * 1024) }
                    if (isBase) return@use true
                    fallback = true   // keep looking for base.apk, which wins if it comes later in the archive
                }
            }
            fallback
        }
    }
}
