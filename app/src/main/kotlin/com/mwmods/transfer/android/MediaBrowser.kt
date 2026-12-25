// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) MWMods

package com.mwmods.transfer.android

import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TriStateCheckbox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.mwmods.transfer.core.MultiSelection
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/*
 * In-app photo / video browser (UI): albums, then a thumbnail grid with multi-select.
 * Never opens the system picker. Ticking items adds their Uris to SendSelection.uris live.
 */

@Composable
internal fun MediaThumb(item: MediaItem, modifier: Modifier = Modifier, contentScale: ContentScale = ContentScale.Crop) {
    val context = LocalContext.current
    val key = item.uri.toString()
    val bitmap by produceState<ImageBitmap?>(initialValue = Thumbs.peek(key)?.asImageBitmap(), key) {
        if (value == null) value = Thumbs.load(context, item)?.asImageBitmap()
    }
    val image = bitmap
    if (image != null) {
        Image(bitmap = image, contentDescription = null, contentScale = contentScale, modifier = modifier)
    } else {
        Box(modifier.background(MaterialTheme.colorScheme.surfaceVariant))
    }
}

/** Centered explanation with a button; used when a permission is missing. */
@Composable
internal fun AccessNeeded(text: String, button: String, onGrant: () -> Unit, onSettings: (() -> Unit)? = null) {
    Column(
        Modifier.fillMaxSize().padding(24.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(text, textAlign = TextAlign.Center)
        Spacer(Modifier.height(16.dp))
        Button(onClick = onGrant) { Text(button) }
        if (onSettings != null) {
            Spacer(Modifier.height(8.dp))
            TextButton(onClick = onSettings) { Text(tr("فتح إعدادات التطبيق", "Open app settings")) }
        }
    }
}

internal fun formatDuration(ms: Long): String {
    val total = ms / 1000
    val h = total / 3600
    val m = (total % 3600) / 60
    val s = total % 60
    return if (h > 0) String.format(Locale.US, "%d:%02d:%02d", h, m, s) else String.format(Locale.US, "%d:%02d", m, s)
}

/**
 * The photo / video browser, with the same multi-select as the library: a long press on a picture starts the ticking
 * mode with it ticked, in the mode a tap ticks / unticks, a long press on another picture ticks the whole range up
 * to it, and the top bar shows the count and "الكل". Outside the mode a tap opens the preview, and the circle in the
 * corner ticks one picture, as before. On the album list the same gestures tick whole albums ("فتح" opens one while
 * the mode is on). Back ends the mode first. What is ticked goes live into [SendSelection.uris]; ending the mode
 * keeps it (see PickerSelection.kt).
 */
@Composable
internal fun MediaPickerScreen(
    kind: MediaKind,
    selection: SendSelection,
    onClose: () -> Unit,
    /**
     * true when the picker is a page of the send screen (a tab, like the Library's): it has no "done" button (the
     * send screen has its own dock), no back arrow at the top level, and it only asks for the permission and reads
     * the albums while its tab is the one on screen ([active]).
     */
    embedded: Boolean = false,
    active: Boolean = true,
    /** Embedded only: tells the send screen that the full-screen preview is open, so it hides its bars and the swipe between tabs. */
    onImmersive: (Boolean) -> Unit = {}
) {
    val context = LocalContext.current
    var granted by remember { mutableStateOf(MediaAccess.granted(context, kind)) }
    var denied by remember { mutableStateOf(false) }
    var asked by remember { mutableStateOf(false) }
    val permissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        granted = ok
        denied = !ok
    }
    var albums by remember { mutableStateOf<List<MediaAlbum>?>(null) }
    var openKey by remember { mutableStateOf<Long?>(null) }
    var previewAt by remember { mutableStateOf<Int?>(null) }
    var selecting by remember { mutableStateOf(false) }
    // starts from what the send screen already holds, then every change is written back (see commit)
    var ticks by remember { mutableStateOf(MultiSelection.of<Uri>({ it.toString() }, selection.uris)) }
    // the anchor of a range on the album list (the ticks themselves keep the anchor of the pictures)
    var albumAnchor by remember { mutableStateOf<Long?>(null) }

    // a tab that is only passed on the way (a tap on a far tab slides through the ones between) must not ask
    LaunchedEffect(active) {
        if (active && !granted && !asked) {
            asked = true
            permissionLauncher.launch(MediaAccess.permissionFor(kind))
        }
    }
    // the ticks follow the send screen: the other tab (photos <-> videos) and "مسح التحديد" change selection.uris too
    LaunchedEffect(selection.uris) {
        if (ticks.entries() != selection.uris) ticks = MultiSelection.of<Uri>({ it.toString() }, selection.uris)
    }
    // read (again) every time the tab comes on screen, so new pictures show up
    LaunchedEffect(granted, active) {
        if (granted && active) {
            if (!embedded) albums = null
            albums = withContext(Dispatchers.IO) { MediaRepo.load(context, kind) }
        }
    }

    val list = albums
    val current = if (list != null && openKey != null) list.firstOrNull { it.key == openKey } else null
    val selected = remember(selection.uris) { selection.uris.toHashSet() }
    // what "الكل" ticks: the pictures of the open album, or on the album list everything
    val visibleUris: List<Uri> = remember(list, current) {
        when {
            current != null -> current.items.map { it.uri }
            list != null -> list.flatMap { album -> album.items.map { it.uri } }.distinct()
            else -> emptyList()
        }
    }

    fun back() {
        when {
            previewAt != null -> previewAt = null
            selecting -> selecting = false
            openKey != null -> openKey = null
            else -> onClose()
        }
    }
    // embedded: only while there is something to step out of; otherwise Back belongs to the send screen
    BackHandler(enabled = !embedded || (active && (previewAt != null || selecting || openKey != null))) { back() }
    val previewing = previewAt != null
    LaunchedEffect(previewing, active) { if (embedded && active) onImmersive(previewing) }
    DisposableEffect(Unit) { onDispose { if (embedded) onImmersive(false) } }

    fun commit(next: MultiSelection<Uri>) {
        ticks = next
        selection.uris = next.entries()
    }

    fun toggle(uri: Uri) {
        commit(ticks.toggle(uri))
    }

    /** Starts the mode with this picture ticked (a range of one: it also becomes the anchor). */
    fun startSelectingAt(item: MediaItem) {
        selecting = true
        commit(ticks.selectRange(listOf(item.uri), item.uri))
    }

    fun urisOf(album: MediaAlbum): List<Uri> = album.items.map { it.uri }

    /** Ticks a whole album, or unticks it when every picture of it is ticked already. */
    fun toggleAlbum(album: MediaAlbum) {
        val uris = urisOf(album)
        albumAnchor = album.key
        commit(if (ticks.allSelected(uris)) ticks.deselectAll(uris) else ticks.selectAll(uris))
    }

    /** Ticks every album from the anchor album to [target]; with no anchor only [target]. */
    fun tickAlbumsUpTo(all: List<MediaAlbum>, target: MediaAlbum) {
        val from = all.indexOfFirst { it.key == albumAnchor }
        val to = all.indexOfFirst { it.key == target.key }
        albumAnchor = target.key
        if (to < 0) return
        val uris = ArrayList<Uri>()
        val first = if (from < 0) to else minOf(from, to)
        val last = if (from < 0) to else maxOf(from, to)
        for (i in first..last) uris.addAll(urisOf(all[i]))
        commit(ticks.selectAll(uris))
    }

    val previewIndex = previewAt
    if (current != null && previewIndex != null && previewIndex in current.items.indices) {
        MediaPreview(
            items = current.items,
            startIndex = previewIndex,
            selected = selected,
            pickedCount = selection.uris.size,
            onToggle = { toggle(it.uri) },
            onDone = { if (embedded) previewAt = null else onClose() },
            onClose = { previewAt = null }
        )
        return
    }

    val allSelected = selecting && ticks.allSelected(visibleUris)

    Column(Modifier.fillMaxSize()) {
        PickerToolbar(
            title = current?.name ?: kind.label,
            selecting = selecting,
            pickedCount = selection.uris.size,
            canSelectAll = visibleUris.isNotEmpty(),
            allSelected = allSelected,
            canSelect = granted && visibleUris.isNotEmpty(),
            showBack = !embedded || current != null,
            onBack = { back() },
            onExitSelecting = { selecting = false },
            onStartSelecting = { selecting = true },
            onToggleAll = {
                commit(if (allSelected) ticks.deselectAll(visibleUris) else ticks.selectAll(visibleUris))
            }
        )

        Box(Modifier.weight(1f).fillMaxWidth()) {
            when {
                !granted -> AccessNeeded(
                    text = tr("لعرض ${kind.label} داخل التطبيق يحتاج أندرويد إذنك بقراءتها. التطبيق لا يرفع شيئًا إلى الإنترنت.", "To show ${kind.label} inside the app, Android needs your permission to read them. The app uploads nothing to the internet."),
                    button = tr("السماح", "Allow"),
                    onGrant = { permissionLauncher.launch(MediaAccess.permissionFor(kind)) },
                    onSettings = if (denied) ({ context.startActivity(WifiHelper.appSettingsIntent(context)) }) else null
                )
                list == null -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
                list.isEmpty() -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { Text(kind.emptyText) }
                current == null -> AlbumList(
                    albums = list,
                    selected = selected,
                    selecting = selecting,
                    onOpen = { openKey = it.key },
                    onToggle = { toggleAlbum(it) },
                    onLongClick = { album ->
                        if (selecting) {
                            tickAlbumsUpTo(list, album)
                        } else {
                            selecting = true
                            albumAnchor = album.key
                            commit(ticks.selectAll(urisOf(album)))
                        }
                    }
                )
                else -> MediaGrid(
                    album = current,
                    selected = selected,
                    selecting = selecting,
                    onToggle = { toggle(it.uri) },
                    onPreview = { previewAt = it },
                    onLongClick = { item ->
                        if (selecting) commit(ticks.selectRange(urisOf(current), item.uri)) else startSelectingAt(item)
                    }
                )
            }
        }

        if (!embedded) {
            Button(onClick = onClose, modifier = Modifier.fillMaxWidth().height(52.dp)) {
                Text(tr("تم (${selection.uris.size} محدد)", "Done (${selection.uris.size} selected)"), fontSize = 18.sp)
            }
        }
    }
}

/**
 * The albums. Outside the ticking mode a tap opens one. In the mode a tap ticks / unticks the whole album (the box
 * shows all / some / none of its pictures ticked), a long press ticks the albums up to it, and "فتح" opens one.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun AlbumList(
    albums: List<MediaAlbum>,
    selected: Set<Uri>,
    selecting: Boolean,
    onOpen: (MediaAlbum) -> Unit,
    onToggle: (MediaAlbum) -> Unit,
    onLongClick: (MediaAlbum) -> Unit
) {
    LazyColumn(Modifier.fillMaxSize()) {
        items(albums, key = { it.key }) { album ->
            val picked = if (selected.isEmpty()) 0 else album.items.count { it.uri in selected }
            val full = picked > 0 && picked == album.items.size
            Row(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(if (selecting && full) pickedTint() else Color.Transparent)
                    .combinedClickable(
                        onClick = { if (selecting) onToggle(album) else onOpen(album) },
                        onLongClick = { onLongClick(album) }
                    )
                    .padding(vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                MediaThumb(album.items[0], Modifier.size(64.dp).clip(RoundedCornerShape(8.dp)))
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(album.name, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(
                        if (picked > 0) tr("${album.items.size} • محدد $picked", "${album.items.size} • $picked selected") else "${album.items.size}",
                        style = MaterialTheme.typography.bodySmall
                    )
                }
                if (selecting) {
                    TextButton(onClick = { onOpen(album) }) { Text(tr("فتح", "Open")) }
                    // only shows the state: the tap is handled by the whole row
                    TriStateCheckbox(
                        state = when {
                            full -> ToggleableState.On
                            picked > 0 -> ToggleableState.Indeterminate
                            else -> ToggleableState.Off
                        },
                        onClick = null,
                        modifier = Modifier.padding(end = 12.dp)
                    )
                }
            }
        }
    }
}

/**
 * The pictures of an album. Outside the ticking mode a tap opens the preview and the circle in the corner ticks the
 * picture. In the mode a tap ticks / unticks, a long press ticks the range up to the pressed picture, and a small
 * magnifier in the other corner opens the preview.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun MediaGrid(
    album: MediaAlbum,
    selected: Set<Uri>,
    selecting: Boolean,
    onToggle: (MediaItem) -> Unit,
    onPreview: (Int) -> Unit,
    onLongClick: (MediaItem) -> Unit
) {
    LazyVerticalGrid(
        columns = GridCells.Adaptive(96.dp),
        modifier = Modifier.fillMaxSize(),
        horizontalArrangement = Arrangement.spacedBy(3.dp),
        verticalArrangement = Arrangement.spacedBy(3.dp)
    ) {
        itemsIndexed(album.items, key = { _, item -> item.id }) { index, item ->
            val isPicked = item.uri in selected
            Box(
                Modifier
                    .aspectRatio(1f)
                    .combinedClickable(
                        onClick = { if (selecting) onToggle(item) else onPreview(index) },
                        onLongClick = { onLongClick(item) }
                    )
            ) {
                MediaThumb(item, Modifier.fillMaxSize())
                if (isPicked) Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.35f)))
                Box(
                    Modifier.align(Alignment.TopStart).size(40.dp).clickable { onToggle(item) },
                    contentAlignment = Alignment.Center
                ) {
                    Box(
                        Modifier
                            .size(22.dp)
                            .clip(CircleShape)
                            .background(if (isPicked) MaterialTheme.colorScheme.primary else Color.Black.copy(alpha = 0.35f))
                            .border(1.5.dp, Color.White, CircleShape),
                        contentAlignment = Alignment.Center
                    ) {
                        if (isPicked) Text("✓", color = MaterialTheme.colorScheme.onPrimary, fontSize = 14.sp)
                    }
                }
                if (selecting) {
                    Box(
                        Modifier.align(Alignment.TopEnd).size(40.dp).clickable { onPreview(index) },
                        contentAlignment = Alignment.Center
                    ) {
                        Box(
                            Modifier.size(24.dp).clip(CircleShape).background(Color.Black.copy(alpha = 0.45f)),
                            contentAlignment = Alignment.Center
                        ) { Text("🔍", fontSize = 12.sp) }
                    }
                }
                if (item.isVideo) {
                    Text(
                        formatDuration(item.durationMs),
                        color = Color.White,
                        fontSize = 11.sp,
                        modifier = Modifier
                            .align(Alignment.BottomEnd)
                            .padding(4.dp)
                            .background(Color.Black.copy(alpha = 0.55f), RoundedCornerShape(4.dp))
                            .padding(horizontal = 4.dp, vertical = 1.dp)
                    )
                }
            }
        }
    }
}
