// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) MWMods

package com.mwmods.transfer.android

import android.Manifest
import android.content.ContentResolver
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.util.LruCache
import android.util.Size
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

/*
 * In-app photo / video browser: data layer. No Compose in this file.
 * Items come from MediaStore as content:// Uris, so they flow through the existing
 * SendSelection.uris -> UriFileSource path unchanged (name, size, streaming).
 */

internal enum class MediaKind(
    private val ar: String,
    private val en: String,
    private val emptyAr: String,
    private val emptyEn: String
) {
    IMAGES("الصور", "Pictures", "لا توجد صور على هذا الجهاز", "No pictures on this device"),
    VIDEOS("الفيديو", "Videos", "لا توجد مقاطع فيديو على هذا الجهاز", "No videos on this device");

    val label: String get() = tr(ar, en)
    val emptyText: String get() = tr(emptyAr, emptyEn)
}

internal class MediaItem(
    val uri: Uri,
    val id: Long,
    val name: String,
    val size: Long,
    val durationMs: Long,
    val bucketId: Long,
    val bucketName: String,
    val isVideo: Boolean
)

/** A folder of media (MediaStore "bucket"); [MediaRepo.ALL_KEY] is the virtual album with everything. */
internal class MediaAlbum(val key: Long, val name: String, val items: List<MediaItem>)

internal object MediaAccess {
    /** Android 13+ asks per media type; older versions use the single storage permission. */
    fun permissionFor(kind: MediaKind): String = when {
        Build.VERSION.SDK_INT >= 33 ->
            if (kind == MediaKind.VIDEOS) "android.permission.READ_MEDIA_VIDEO" else "android.permission.READ_MEDIA_IMAGES"
        else -> Manifest.permission.READ_EXTERNAL_STORAGE
    }

    fun granted(context: Context, kind: MediaKind): Boolean =
        ContextCompat.checkSelfPermission(context, permissionFor(kind)) == PackageManager.PERMISSION_GRANTED
}

internal object MediaRepo {
    const val ALL_KEY = Long.MIN_VALUE

    // MediaStore column names (stable since API 1; spelled out so no inherited-constant lookups are needed)
    private const val C_ID = "_id"
    private const val C_NAME = "_display_name"
    private const val C_SIZE = "_size"
    private const val C_MODIFIED = "date_modified"
    private const val C_BUCKET_ID = "bucket_id"
    private const val C_BUCKET_NAME = "bucket_display_name"
    private const val C_DURATION = "duration"
    private val UNNAMED: String get() = tr("بدون اسم", "Unnamed")

    /** Newest first. Slow on big libraries: call from a background thread. Returns albums, "all" first. */
    fun load(context: Context, kind: MediaKind): List<MediaAlbum> {
        val video = kind == MediaKind.VIDEOS
        val base = if (video) MediaStore.Video.Media.EXTERNAL_CONTENT_URI else MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        val projection = if (video) {
            arrayOf(C_ID, C_NAME, C_SIZE, C_BUCKET_ID, C_BUCKET_NAME, C_DURATION)
        } else {
            arrayOf(C_ID, C_NAME, C_SIZE, C_BUCKET_ID, C_BUCKET_NAME)
        }

        val cursor = try {
            context.contentResolver.query(base, projection, null, null, "$C_MODIFIED DESC")
        } catch (e: SecurityException) {
            null
        }
        if (cursor == null) return emptyList()

        val items = ArrayList<MediaItem>()
        cursor.use { c ->
            val iId = c.getColumnIndexOrThrow(C_ID)
            val iName = c.getColumnIndexOrThrow(C_NAME)
            val iSize = c.getColumnIndexOrThrow(C_SIZE)
            val iBucketId = c.getColumnIndexOrThrow(C_BUCKET_ID)
            val iBucketName = c.getColumnIndexOrThrow(C_BUCKET_NAME)
            val iDuration = if (video) c.getColumnIndexOrThrow(C_DURATION) else -1
            while (c.moveToNext()) {
                val size = if (c.isNull(iSize)) 0L else c.getLong(iSize)
                if (size <= 0L) continue   // empty or half-written rows
                val id = c.getLong(iId)
                items.add(
                    MediaItem(
                        uri = ContentUris.withAppendedId(base, id),
                        id = id,
                        name = if (c.isNull(iName)) "" else c.getString(iName),
                        size = size,
                        durationMs = if (iDuration >= 0 && !c.isNull(iDuration)) c.getLong(iDuration) else 0L,
                        bucketId = if (c.isNull(iBucketId)) 0L else c.getLong(iBucketId),
                        bucketName = if (c.isNull(iBucketName)) UNNAMED else c.getString(iBucketName),
                        isVideo = video
                    )
                )
            }
        }
        if (items.isEmpty()) return emptyList()

        val byBucket = LinkedHashMap<Long, MutableList<MediaItem>>()
        for (item in items) byBucket.getOrPut(item.bucketId) { ArrayList() }.add(item)

        val albums = ArrayList<MediaAlbum>()
        albums.add(MediaAlbum(ALL_KEY, if (video) tr("كل الفيديوهات", "All videos") else tr("كل الصور", "All pictures"), items))
        for ((bucketId, list) in byBucket) albums.add(MediaAlbum(bucketId, list[0].bucketName, list))
        return albums
    }
}

/**
 * Thumbnails for the grid. Small bitmaps in a byte-sized LruCache, and at most three decodes at a
 * time so scrolling fast on a 2 GB phone cannot exhaust memory.
 */
internal object Thumbs {
    private const val THUMB_PX = 256

    private val cache = object : LruCache<String, Bitmap>(cacheKb()) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount / 1024
    }
    private val gate = Semaphore(3)

    private fun cacheKb(): Int = (Runtime.getRuntime().maxMemory() / 1024 / 8).toInt().coerceIn(4 * 1024, 48 * 1024)

    fun peek(key: String): Bitmap? = cache.get(key)

    suspend fun load(context: Context, item: MediaItem): Bitmap? {
        val key = item.uri.toString()
        cache.get(key)?.let { return it }
        val app = context.applicationContext
        val bitmap = gate.withPermit { withContext(Dispatchers.IO) { render(app, item) } }
        if (bitmap != null) cache.put(key, bitmap)
        return bitmap
    }

    private fun render(context: Context, item: MediaItem): Bitmap? {
        val resolver = context.contentResolver
        var bitmap: Bitmap? = try {
            if (Build.VERSION.SDK_INT >= 29) systemThumb(resolver, item) else legacyThumb(resolver, item)
        } catch (e: Throwable) {
            null
        }
        if (bitmap == null) {
            bitmap = try {
                if (item.isVideo) videoFrame(context, item.uri) else decodeSampled(resolver, item.uri)
            } catch (e: Throwable) {
                null
            }
        }
        return bitmap?.let { shrink(it) }
    }

    @RequiresApi(29)
    private fun systemThumb(resolver: ContentResolver, item: MediaItem): Bitmap? =
        resolver.loadThumbnail(item.uri, Size(THUMB_PX, THUMB_PX), null)

    @Suppress("DEPRECATION")
    private fun legacyThumb(resolver: ContentResolver, item: MediaItem): Bitmap? =
        if (item.isVideo) {
            MediaStore.Video.Thumbnails.getThumbnail(resolver, item.id, MediaStore.Video.Thumbnails.MINI_KIND, null)
        } else {
            MediaStore.Images.Thumbnails.getThumbnail(resolver, item.id, MediaStore.Images.Thumbnails.MINI_KIND, null)
        }

    private fun videoFrame(context: Context, uri: Uri): Bitmap? {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(context, uri)
            retriever.getFrameAtTime(1_000_000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                ?: retriever.getFrameAtTime(0L)
        } finally {
            try {
                retriever.release()
            } catch (e: Exception) {
                // nothing left to free
            }
        }
    }

    private fun decodeSampled(resolver: ContentResolver, uri: Uri): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (bounds.outWidth / (sample * 2) >= THUMB_PX && bounds.outHeight / (sample * 2) >= THUMB_PX) sample *= 2
        val options = BitmapFactory.Options().apply { inSampleSize = sample }
        return resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, options) }
    }

    /** The system hands back up to 512 px; keep them small so many fit in the cache. */
    private fun shrink(src: Bitmap): Bitmap {
        val longest = maxOf(src.width, src.height)
        if (longest <= THUMB_PX) return src
        val scale = THUMB_PX.toFloat() / longest
        val w = (src.width * scale).toInt().coerceAtLeast(1)
        val h = (src.height * scale).toInt().coerceAtLeast(1)
        return Bitmap.createScaledBitmap(src, w, h, true)
    }
}

/**
 * Large decode for the preview screen (the grid only needs 256 px thumbnails). Capped at 2048 px on
 * the long side so a 50 MP photo cannot exhaust memory; EXIF rotation is applied.
 */
internal object FullImage {
    private const val MAX_PX = 2048

    suspend fun load(context: Context, item: MediaItem): Bitmap? = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        try {
            if (Build.VERSION.SDK_INT >= 28) decodeModern(app.contentResolver, item.uri) else decodeLegacy(app, item.uri)
        } catch (e: Throwable) {
            try {
                decodeLegacy(app, item.uri)
            } catch (e2: Throwable) {
                null
            }
        }
    }

    /** ImageDecoder applies the EXIF rotation by itself. */
    @RequiresApi(28)
    private fun decodeModern(resolver: ContentResolver, uri: Uri): Bitmap {
        val source = ImageDecoder.createSource(resolver, uri)
        return ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
            val longest = maxOf(info.size.width, info.size.height)
            if (longest > MAX_PX) {
                val scale = MAX_PX.toFloat() / longest
                decoder.setTargetSize(
                    (info.size.width * scale).toInt().coerceAtLeast(1),
                    (info.size.height * scale).toInt().coerceAtLeast(1)
                )
            }
        }
    }

    private fun decodeLegacy(context: Context, uri: Uri): Bitmap? {
        val resolver = context.contentResolver
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        val longest = maxOf(bounds.outWidth, bounds.outHeight)
        var sample = 1
        while (longest / sample > MAX_PX) sample *= 2
        val options = BitmapFactory.Options().apply { inSampleSize = sample }
        val raw = resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, options) } ?: return null
        val degrees = orientationOf(resolver, uri)
        if (degrees == 0) return raw
        val matrix = Matrix().apply { postRotate(degrees.toFloat()) }
        return Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, matrix, true)
    }

    /** MediaStore keeps the rotation of a photo in the "orientation" column (0, 90, 180, 270). */
    private fun orientationOf(resolver: ContentResolver, uri: Uri): Int = try {
        resolver.query(uri, arrayOf("orientation"), null, null, null)?.use { c ->
            if (c.moveToFirst() && !c.isNull(0)) c.getInt(0) else 0
        } ?: 0
    } catch (e: Throwable) {
        0
    }
}
