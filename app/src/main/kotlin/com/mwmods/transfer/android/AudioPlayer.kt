// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) MWMods

package com.mwmods.transfer.android

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.SkipPrevious
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/*
 * The player of the music tab, opened by a tap on the cover of a song (the same player Vid2Audio opens for a song:
 * a sheet with the big cover, the name, a seek bar, previous / play / next). It plays one song at a time with the
 * platform MediaPlayer, so no library is added. Like Vid2Audio it opens paused; "next" / "previous", and the end of a
 * song, move on to the next one of the list and play it. The sheet also has the button that ticks the song for sending.
 */

/**
 * Plays one song. State that the sheet shows is Compose state, written on the main thread only: MediaPlayer calls its
 * listeners on the thread that created it, and [load] is called from the main thread.
 */
internal class AudioPlayerController(context: Context) {
    private val app = context.applicationContext
    private val audioManager = app.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val attributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_MEDIA)
        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
        .build()

    var playing by mutableStateOf(false)
        private set
    var positionMs by mutableIntStateOf(0)
        private set
    var durationMs by mutableIntStateOf(0)
        private set
    var failed by mutableStateOf(false)
        private set

    /** Called when a song has played to its end. */
    var onCompleted: (() -> Unit)? = null

    private var player: MediaPlayer? = null
    private var prepared = false
    private var startWhenReady = false
    private var hasFocus = false

    /** Another app took the sound (a call, another player): stop, do not fight for it. */
    private val focusListener = AudioManager.OnAudioFocusChangeListener { change ->
        if (change == AudioManager.AUDIOFOCUS_LOSS || change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) pause()
    }

    /** Replaces what is loaded with [uri]; it starts by itself when [autoPlay], otherwise it waits for [start]. */
    fun load(uri: Uri, autoPlay: Boolean) {
        releasePlayer()
        failed = false
        playing = false
        positionMs = 0
        durationMs = 0
        startWhenReady = autoPlay
        val p = MediaPlayer()
        player = p
        try {
            p.setAudioAttributes(attributes)
            p.setDataSource(app, uri)
            p.setOnPreparedListener {
                if (player === p) {
                    prepared = true
                    durationMs = p.duration.coerceAtLeast(0)
                    if (startWhenReady) start()
                }
            }
            p.setOnCompletionListener {
                if (player === p) {
                    playing = false
                    positionMs = durationMs
                    abandonFocus()
                    onCompleted?.invoke()
                }
            }
            p.setOnErrorListener { _, _, _ ->
                if (player === p) {
                    failed = true
                    playing = false
                }
                true
            }
            p.prepareAsync()
        } catch (e: Exception) {
            failed = true
            releasePlayer()
        }
    }

    fun start() {
        val p = player ?: return
        if (!prepared) {
            startWhenReady = true
            return
        }
        if (!requestFocus()) return
        // after the end it plays again from the start
        if (durationMs > 0 && positionMs >= durationMs) positionMs = 0
        try {
            p.start()
            playing = true
            startWhenReady = false
        } catch (e: IllegalStateException) {
            failed = true
            playing = false
        }
    }

    fun pause() {
        startWhenReady = false
        val p = player
        if (p != null && prepared) {
            try {
                if (p.isPlaying) p.pause()
                positionMs = p.currentPosition
            } catch (e: IllegalStateException) {
                // already released: nothing to pause
            }
        }
        playing = false
        abandonFocus()
    }

    fun toggle() {
        if (playing) pause() else start()
    }

    fun seekTo(ms: Int) {
        val p = player ?: return
        if (!prepared) return
        val target = ms.coerceIn(0, durationMs.coerceAtLeast(0))
        try {
            p.seekTo(target)
            positionMs = target
        } catch (e: IllegalStateException) {
            // already released
        }
    }

    /** Reads the position while playing (the sheet calls it a few times a second). */
    fun poll() {
        val p = player ?: return
        if (!prepared) return
        try {
            positionMs = p.currentPosition
        } catch (e: IllegalStateException) {
            // already released
        }
    }

    /** Stops for good: frees the player and the sound. */
    fun release() {
        releasePlayer()
        playing = false
        abandonFocus()
        onCompleted = null
    }

    private fun releasePlayer() {
        val p = player
        player = null
        prepared = false
        if (p != null) {
            try {
                p.setOnPreparedListener(null)
                p.setOnCompletionListener(null)
                p.setOnErrorListener(null)
                p.release()
            } catch (e: Exception) {
                // nothing left to free
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun requestFocus(): Boolean {
        if (hasFocus) return true
        val result = audioManager.requestAudioFocus(focusListener, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN)
        hasFocus = result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        return hasFocus
    }

    @Suppress("DEPRECATION")
    private fun abandonFocus() {
        if (hasFocus) {
            audioManager.abandonAudioFocus(focusListener)
            hasFocus = false
        }
    }
}

/**
 * The player sheet for [items] (the songs on screen), starting at [startIndex]. [selected] is what the send screen has
 * ticked, so the button shows the state of the song on screen and [onToggle] ticks / unticks it. Closing it frees the
 * player.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun AudioPlayerSheet(
    items: List<AudioItem>,
    startIndex: Int,
    selected: Set<Uri>,
    onToggle: (AudioItem) -> Unit,
    onDismiss: () -> Unit
) {
    if (items.isEmpty()) {
        LaunchedEffect(Unit) { onDismiss() }
        return
    }

    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val player = remember { AudioPlayerController(context) }
    var index by remember { mutableIntStateOf(startIndex.coerceIn(0, items.lastIndex)) }
    // the first song waits for the play button; the ones reached by next / previous / the end of a song start by themselves
    var autoPlay by remember { mutableStateOf(false) }
    var dragMs by remember { mutableStateOf<Float?>(null) }

    DisposableEffect(player) { onDispose { player.release() } }
    SideEffect {
        player.onCompleted = {
            if (items.size > 1) {
                autoPlay = true
                index = (index + 1) % items.size
            }
        }
    }
    LaunchedEffect(index) { player.load(items[index].uri, autoPlay) }
    LaunchedEffect(player.playing) {
        while (player.playing) {
            player.poll()
            delay(250)
        }
    }

    fun move(step: Int) {
        autoPlay = true
        index = (index + step + items.size) % items.size
    }

    fun close() {
        scope.launch { sheetState.hide() }.invokeOnCompletion { if (!sheetState.isVisible) onDismiss() }
    }

    val current = items[index]
    val picked = current.uri in selected

    ModalBottomSheet(
        onDismissRequest = {
            player.release()
            onDismiss()
        },
        sheetState = sheetState
    ) {
        Column(
            Modifier.fillMaxWidth().padding(horizontal = 20.dp).padding(bottom = 16.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            AudioCover(current, size = 160.dp, px = 512, corner = 16.dp)
            Spacer(Modifier.height(14.dp))
            Text(
                current.name,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.Center
            )
            val place = listOfNotNull(
                if (items.size > 1) "${index + 1} / ${items.size}" else null,
                current.folderName.ifEmpty { AudioFolder.ROOT_NAME }
            ).joinToString(" • ")
            Text(
                place,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Spacer(Modifier.height(8.dp))

            if (player.failed) {
                Text(
                    tr("تعذّر تشغيل هذا الملف", "Couldn’t play this file"),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.error
                )
                Spacer(Modifier.height(8.dp))
            }

            // Time runs left to right whatever the language of the screen, as in the player of Vid2Audio: the seek bar, the
            // times and the three buttons (previous / play / next) keep their places.
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                val total = player.durationMs
                val shownMs = dragMs?.toInt() ?: player.positionMs
                Slider(
                    value = shownMs.coerceIn(0, maxOf(total, 1)).toFloat(),
                    onValueChange = { dragMs = it },
                    onValueChangeFinished = {
                        dragMs?.let { player.seekTo(it.toInt()) }
                        dragMs = null
                    },
                    valueRange = 0f..maxOf(total, 1).toFloat(),
                    enabled = total > 0 && !player.failed,
                    modifier = Modifier.fillMaxWidth()
                )
                Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp)) {
                    Text(formatDuration(shownMs.toLong()), style = MaterialTheme.typography.bodySmall)
                    Spacer(Modifier.weight(1f))
                    Text(formatDuration(total.toLong()), style = MaterialTheme.typography.bodySmall)
                }
                Spacer(Modifier.height(4.dp))
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    IconButton(onClick = { move(-1) }, enabled = items.size > 1, modifier = Modifier.size(52.dp)) {
                        Icon(Icons.Default.SkipPrevious, contentDescription = tr("السابق", "Previous"), modifier = Modifier.size(30.dp))
                    }
                    Spacer(Modifier.size(16.dp))
                    Box(
                        Modifier
                            .size(64.dp)
                            .clip(CircleShape)
                            .background(MaterialTheme.colorScheme.primary)
                            .clickable { player.toggle() },
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            if (player.playing) Icons.Default.Pause else Icons.Default.PlayArrow,
                            contentDescription = if (player.playing) tr("إيقاف مؤقت", "Pause") else tr("تشغيل", "Play"),
                            tint = MaterialTheme.colorScheme.onPrimary,
                            modifier = Modifier.size(34.dp)
                        )
                    }
                    Spacer(Modifier.size(16.dp))
                    IconButton(onClick = { move(1) }, enabled = items.size > 1, modifier = Modifier.size(52.dp)) {
                        Icon(Icons.Default.SkipNext, contentDescription = tr("التالي", "Next"), modifier = Modifier.size(30.dp))
                    }
                }
            }

            Spacer(Modifier.height(16.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { onToggle(current) }, modifier = Modifier.weight(1f)) {
                    Text(if (picked) tr("✓ محدد (إلغاء)", "✓ Selected (undo)") else tr("تحديد للإرسال", "Select to send"))
                }
                OutlinedButton(onClick = { close() }, modifier = Modifier.weight(1f)) { Text(tr("إغلاق", "Close")) }
            }
        }
    }
}
