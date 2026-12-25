// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) MWMods

package com.mwmods.transfer.android

import android.net.Uri
import android.text.format.Formatter
import android.widget.VideoView
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import kotlinx.coroutines.delay

/*
 * Full-screen preview opened from the photo / video grid (like SHAREit):
 *  - swipe left / right to move through the album
 *  - photos: pinch to zoom, double tap to zoom in and out
 *  - videos: play / pause and a seek bar
 *  - one tap hides or shows the bars; the circle at the top selects the current item for sending
 */

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun MediaPreview(
    items: List<MediaItem>,
    startIndex: Int,
    selected: Set<Uri>,
    pickedCount: Int,
    onToggle: (MediaItem) -> Unit,
    onDone: () -> Unit,
    onClose: () -> Unit
) {
    val context = LocalContext.current
    val pager = rememberPagerState(initialPage = startIndex.coerceIn(0, items.lastIndex)) { items.size }
    var chrome by remember { mutableStateOf(true) }
    val page = pager.currentPage.coerceIn(0, items.lastIndex)
    val current = items[page]
    val picked = current.uri in selected

    Box(Modifier.fillMaxSize().background(Color.Black)) {
        HorizontalPager(state = pager, modifier = Modifier.fillMaxSize(), key = { items[it].id }) { index ->
            val item = items[index]
            if (item.isVideo) {
                VideoPage(item, active = pager.currentPage == index, chrome = chrome) { chrome = !chrome }
            } else {
                ImagePage(item) { chrome = !chrome }
            }
        }

        if (chrome) {
            Row(
                Modifier.align(Alignment.TopCenter).fillMaxWidth().background(Color.Black.copy(alpha = 0.5f)),
                verticalAlignment = Alignment.CenterVertically
            ) {
                TextButton(onClick = onClose) { Text(tr("رجوع", "Back"), color = Color.White) }
                Text(
                    "${page + 1} / ${items.size}",
                    color = Color.White,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.weight(1f)
                )
                Box(Modifier.size(48.dp).clickable { onToggle(current) }, contentAlignment = Alignment.Center) {
                    Box(
                        Modifier
                            .size(26.dp)
                            .clip(CircleShape)
                            .background(if (picked) MaterialTheme.colorScheme.primary else Color.Transparent)
                            .border(2.dp, Color.White, CircleShape),
                        contentAlignment = Alignment.Center
                    ) {
                        if (picked) Text("✓", color = MaterialTheme.colorScheme.onPrimary, fontSize = 16.sp)
                    }
                }
            }

            Column(
                Modifier.align(Alignment.BottomCenter).fillMaxWidth().background(Color.Black.copy(alpha = 0.5f)).padding(12.dp)
            ) {
                Text(
                    current.name + " • " + Formatter.formatFileSize(context, current.size),
                    color = Color.White,
                    fontSize = 13.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Row(Modifier.fillMaxWidth().padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = { onToggle(current) }, modifier = Modifier.weight(1f)) {
                        Text(if (picked) tr("✓ محدد (إلغاء)", "✓ Selected (undo)") else tr("تحديد", "Select"))
                    }
                    Button(onClick = onDone, modifier = Modifier.weight(1f)) { Text(tr("تم ($pickedCount محدد)", "Done ($pickedCount selected)")) }
                }
            }
        }
    }
}

/** A photo that fits the screen; pinch or double tap to zoom. A single finger only pans while zoomed in, so the pager can still swipe. */
@Composable
private fun ImagePage(item: MediaItem, onTap: () -> Unit) {
    val context = LocalContext.current
    val bitmap by produceState<ImageBitmap?>(initialValue = null, item.uri) {
        value = FullImage.load(context, item)?.asImageBitmap()
    }
    var scale by remember { mutableFloatStateOf(1f) }
    var offset by remember { mutableStateOf(Offset.Zero) }
    var box by remember { mutableStateOf(IntSize.Zero) }

    Box(
        Modifier
            .fillMaxSize()
            .onSizeChanged { box = it }
            .pointerInput(Unit) {
                detectTapGestures(
                    onTap = { onTap() },
                    onDoubleTap = {
                        if (scale > 1f) {
                            scale = 1f
                            offset = Offset.Zero
                        } else {
                            scale = 2.5f
                        }
                    }
                )
            }
            .pointerInput(Unit) {
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false)
                    do {
                        val event = awaitPointerEvent()
                        val fingers = event.changes.count { it.pressed }
                        if (fingers >= 2 || scale > 1f) {
                            val zoom = event.calculateZoom()
                            val pan = event.calculatePan()
                            val newScale = (scale * zoom).coerceIn(1f, 6f)
                            val maxX = box.width * (newScale - 1f) / 2f
                            val maxY = box.height * (newScale - 1f) / 2f
                            offset = if (newScale <= 1f) {
                                Offset.Zero
                            } else {
                                Offset(
                                    (offset.x + pan.x).coerceIn(-maxX, maxX),
                                    (offset.y + pan.y).coerceIn(-maxY, maxY)
                                )
                            }
                            scale = newScale
                            event.changes.forEach { if (it.positionChanged()) it.consume() }
                        }
                    } while (event.changes.any { it.pressed })
                }
            },
        contentAlignment = Alignment.Center
    ) {
        val image = bitmap
        if (image == null) {
            CircularProgressIndicator(color = Color.White)
        } else {
            Image(
                bitmap = image,
                contentDescription = null,
                contentScale = ContentScale.Fit,
                modifier = Modifier
                    .fillMaxSize()
                    .graphicsLayer(scaleX = scale, scaleY = scale, translationX = offset.x, translationY = offset.y)
            )
        }
    }
}

/**
 * A video: its thumbnail until the first play, then a VideoView. Only the page on screen holds a
 * player, and leaving the page stops it.
 */
@Composable
private fun VideoPage(item: MediaItem, active: Boolean, chrome: Boolean, onTap: () -> Unit) {
    val holder = remember { arrayOfNulls<VideoView>(1) }
    var started by remember { mutableStateOf(false) }
    var playing by remember { mutableStateOf(false) }
    var totalMs by remember { mutableIntStateOf(0) }
    var position by remember { mutableIntStateOf(0) }

    fun toggle() {
        val player = holder[0] ?: return
        if (player.isPlaying) {
            player.pause()
            playing = false
        } else {
            player.start()
            playing = true
            started = true
        }
    }

    LaunchedEffect(playing) {
        while (playing) {
            holder[0]?.let { position = it.currentPosition }
            delay(250)
        }
    }

    Box(
        Modifier.fillMaxSize().pointerInput(Unit) { detectTapGestures(onTap = { onTap() }) },
        contentAlignment = Alignment.Center
    ) {
        if (active) {
            AndroidView(
                modifier = Modifier.fillMaxSize(),
                factory = { ctx ->
                    VideoView(ctx).apply {
                        keepScreenOn = true
                        setOnPreparedListener { mp -> totalMs = mp.duration }
                        setOnCompletionListener {
                            playing = false
                            position = 0
                        }
                        setVideoURI(item.uri)
                        holder[0] = this
                    }
                }
            )
            DisposableEffect(Unit) {
                onDispose {
                    holder[0]?.stopPlayback()
                    holder[0] = null
                    playing = false
                }
            }
        }

        if (!started) MediaThumb(item, Modifier.fillMaxSize(), ContentScale.Fit)

        if (active && !playing) {
            Box(
                Modifier
                    .size(72.dp)
                    .clip(CircleShape)
                    .background(Color.Black.copy(alpha = 0.55f))
                    .clickable { toggle() },
                contentAlignment = Alignment.Center
            ) {
                Text("▶", color = Color.White, fontSize = 32.sp)
            }
        }

        if (active) {
            Row(
                Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .padding(start = 12.dp, end = 12.dp, bottom = if (chrome) 120.dp else 16.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                TextButton(onClick = { toggle() }) {
                    Text(if (playing) "❚❚" else "▶", color = Color.White, fontSize = 22.sp)
                }
                Text(formatDuration(position.toLong()), color = Color.White, fontSize = 12.sp)
                Slider(
                    value = position.coerceIn(0, maxOf(totalMs, 1)).toFloat(),
                    onValueChange = {
                        position = it.toInt()
                        holder[0]?.seekTo(it.toInt())
                    },
                    valueRange = 0f..maxOf(totalMs, 1).toFloat(),
                    modifier = Modifier.weight(1f).padding(horizontal = 8.dp)
                )
                Text(formatDuration(totalMs.toLong()), color = Color.White, fontSize = 12.sp)
            }
        }
    }
}
