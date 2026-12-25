// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) MWMods

package com.mwmods.transfer.android

import android.net.Uri
import android.text.format.Formatter
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TriStateCheckbox
import androidx.compose.runtime.Composable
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.mwmods.transfer.core.AudioSearch
import com.mwmods.transfer.core.MultiSelection
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/*
 * The music tab of the send screen (UI), the audio browser of Vid2Audio inside the send screen: first the folders that
 * hold audio, with the number of songs in each; a tap opens a folder and shows its songs, each with its own cover
 * (a note when the file has none). The search field at the top searches every song from the folder list and only the
 * open folder from inside it. A tap on the COVER opens the player of Vid2Audio (see AudioPlayer.kt).
 *
 * Ticking is the same as in the photo and video browsers (MediaBrowser.kt), which is the same as in Vid2Audio: a long
 * press on a song starts the ticking mode with it ticked, in the mode a tap ticks / unticks and a long press on another
 * song ticks the whole range up to it; outside the mode a tap on a song ticks it. On the folder list the same gestures
 * tick whole folders ("فتح" opens one while the mode is on). What is ticked goes live into [SendSelection.uris]; ending
 * the mode keeps it. Back ends the mode first, then leaves the folder.
 */

/** The songs the player was opened with (the ones on screen) and the one that was tapped. */
private class PlayRequest(val items: List<AudioItem>, val index: Int)

private val AudioPink = Color(0xFFEC4899)

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun AudioPickerScreen(
    selection: SendSelection,
    onClose: () -> Unit,
    /**
     * true when the picker is a page of the send screen (a tab): no "done" button, no back arrow at the top level, and
     * it only asks for the permission and reads the songs while its tab is the one on screen ([active]).
     */
    embedded: Boolean = false,
    active: Boolean = true
) {
    val context = LocalContext.current
    var granted by remember { mutableStateOf(AudioAccess.granted(context)) }
    var denied by remember { mutableStateOf(false) }
    var asked by remember { mutableStateOf(false) }
    val permissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        granted = ok
        denied = !ok
    }
    var files by remember { mutableStateOf<List<AudioItem>?>(null) }
    var openPath by remember { mutableStateOf<String?>(null) }
    var query by remember { mutableStateOf("") }
    var selecting by remember { mutableStateOf(false) }
    // starts from what the send screen already holds, then every change is written back (see commit)
    var ticks by remember { mutableStateOf(MultiSelection.of<Uri>({ it.toString() }, selection.uris)) }
    // the anchor of a range on the folder list (the ticks themselves keep the anchor of the songs)
    var folderAnchor by remember { mutableStateOf<String?>(null) }
    var playing by remember { mutableStateOf<PlayRequest?>(null) }

    // a tab that is only passed on the way (a tap on a far tab slides through the ones between) must not ask
    LaunchedEffect(active) {
        if (active && !granted && !asked) {
            asked = true
            permissionLauncher.launch(AudioAccess.permission())
        }
    }
    // the ticks follow the send screen: the other tabs and "مسح التحديد" change selection.uris too
    LaunchedEffect(selection.uris) {
        if (ticks.entries() != selection.uris) ticks = MultiSelection.of<Uri>({ it.toString() }, selection.uris)
    }
    // read (again) every time the tab comes on screen, so new songs show up
    LaunchedEffect(granted, active) {
        if (granted && active) files = withContext(Dispatchers.IO) { AudioRepo.load(context) }
    }

    val all = files
    val folders = remember(all) { if (all == null) emptyList() else AudioRepo.folders(all) }
    val currentFolder = if (openPath != null) folders.firstOrNull { it.path == openPath } else null
    // the folder that was open is gone after a re-read (its songs were deleted): back to the list
    LaunchedEffect(all, currentFolder) {
        if (all != null && openPath != null && currentFolder == null) openPath = null
    }

    val normalizedQuery = remember(query) { AudioSearch.normalize(query) }
    val searching = normalizedQuery.isNotEmpty()
    // inside a folder, or searching: the list of songs; otherwise the list of folders
    val showingSongs = currentFolder != null || searching
    val shown: List<AudioItem> = remember(all, currentFolder, normalizedQuery) {
        if (all == null || (currentFolder == null && normalizedQuery.isEmpty())) {
            emptyList()
        } else {
            (currentFolder?.items ?: all).filter { AudioSearch.matches(it.searchKey, normalizedQuery) }
        }
    }
    val selected = remember(selection.uris) { selection.uris.toHashSet() }
    // what "الكل" ticks: the songs on screen, or on the folder list everything
    val visibleUris: List<Uri> = remember(all, shown, showingSongs) {
        if (showingSongs) shown.map { it.uri } else (all?.map { it.uri } ?: emptyList())
    }

    fun back() {
        when {
            selecting -> selecting = false
            openPath != null -> openPath = null
            else -> onClose()
        }
    }
    // embedded: only while there is something to step out of; otherwise Back belongs to the send screen
    BackHandler(enabled = !embedded || (active && (selecting || openPath != null))) { back() }

    fun commit(next: MultiSelection<Uri>) {
        ticks = next
        selection.uris = next.entries()
    }

    fun toggle(uri: Uri) {
        commit(ticks.toggle(uri))
    }

    fun urisOf(folder: AudioFolder): List<Uri> = folder.items.map { it.uri }

    /** A long press on a song: starts the mode with it ticked, or (in the mode) ticks the range up to it. */
    fun onSongLongClick(item: AudioItem) {
        if (selecting) {
            commit(ticks.selectRange(visibleUris, item.uri))
        } else {
            selecting = true
            // a range of one: it also becomes the anchor
            commit(ticks.selectRange(listOf(item.uri), item.uri))
        }
    }

    /** Ticks a whole folder, or unticks it when every song of it is ticked already. */
    fun toggleFolder(folder: AudioFolder) {
        val uris = urisOf(folder)
        folderAnchor = folder.path
        commit(if (ticks.allSelected(uris)) ticks.deselectAll(uris) else ticks.selectAll(uris))
    }

    /** Ticks every folder from the anchor folder to [target]; with no anchor only [target]. */
    fun tickFoldersUpTo(target: AudioFolder) {
        val from = folders.indexOfFirst { it.path == folderAnchor }
        val to = folders.indexOfFirst { it.path == target.path }
        folderAnchor = target.path
        if (to < 0) return
        val first = if (from < 0) to else minOf(from, to)
        val last = if (from < 0) to else maxOf(from, to)
        val uris = ArrayList<Uri>()
        for (i in first..last) uris.addAll(urisOf(folders[i]))
        commit(ticks.selectAll(uris))
    }

    val allSelected = selecting && ticks.allSelected(visibleUris)

    Column(Modifier.fillMaxSize()) {
        PickerToolbar(
            title = currentFolder?.name ?: tr("الموسيقى", "Music"),
            selecting = selecting,
            pickedCount = selection.uris.size,
            canSelectAll = visibleUris.isNotEmpty(),
            allSelected = allSelected,
            canSelect = granted && visibleUris.isNotEmpty(),
            showBack = !embedded || currentFolder != null,
            onBack = { back() },
            onExitSelecting = { selecting = false },
            onStartSelecting = { selecting = true },
            onToggleAll = {
                commit(if (allSelected) ticks.deselectAll(visibleUris) else ticks.selectAll(visibleUris))
            }
        )

        if (granted && all != null && all.isNotEmpty()) {
            AudioSearchField(query = query, onChange = { query = it })
        }

        Box(Modifier.weight(1f).fillMaxWidth()) {
            when {
                !granted -> AccessNeeded(
                    text = tr("لعرض الموسيقى داخل التطبيق يحتاج أندرويد إذنك بقراءتها. التطبيق لا يرفع شيئًا إلى الإنترنت.", "To show music inside the app, Android needs your permission to read it. The app uploads nothing to the internet."),
                    button = tr("السماح", "Allow"),
                    onGrant = { permissionLauncher.launch(AudioAccess.permission()) },
                    onSettings = if (denied) ({ context.startActivity(WifiHelper.appSettingsIntent(context)) }) else null
                )
                all == null -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
                all.isEmpty() -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text(tr("لا توجد ملفات صوتية على هذا الجهاز", "No audio files on this device"))
                }
                showingSongs && shown.isEmpty() -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text(if (searching) tr("لا توجد نتائج مطابقة للبحث", "No results match your search") else tr("لا توجد ملفات صوتية في هذا المجلد", "No audio files in this folder"))
                }
                showingSongs -> SongList(
                    songs = shown,
                    selected = selected,
                    // the folder of each song is shown when songs of several folders are on screen (a search from the list)
                    showFolder = currentFolder == null,
                    onTick = { toggle(it.uri) },
                    onLongClick = { onSongLongClick(it) },
                    onPlay = { index -> playing = PlayRequest(shown, index) }
                )
                else -> FolderList(
                    folders = folders,
                    selected = selected,
                    selecting = selecting,
                    onOpen = { openPath = it.path },
                    onToggle = { toggleFolder(it) },
                    onLongClick = { folder ->
                        if (selecting) {
                            tickFoldersUpTo(folder)
                        } else {
                            selecting = true
                            folderAnchor = folder.path
                            commit(ticks.selectAll(urisOf(folder)))
                        }
                    }
                )
            }
        }

        if (!embedded) {
            Button(onClick = onClose, modifier = Modifier.fillMaxWidth().height(52.dp)) {
                Text(tr("تم (${selection.uris.size} محدد)", "Done (${selection.uris.size} selected)"))
            }
        }
    }

    val request = playing
    if (request != null) {
        AudioPlayerSheet(
            items = request.items,
            startIndex = request.index,
            selected = selected,
            onToggle = { toggle(it.uri) },
            onDismiss = { playing = null }
        )
    }
}

/** The cover of a song, or a note on a tinted square when the file has none. Read off the main thread, cached. */
@Composable
internal fun AudioCover(
    item: AudioItem,
    size: Dp,
    modifier: Modifier = Modifier,
    px: Int = 160,
    corner: Dp = 10.dp
) {
    val context = LocalContext.current
    val bitmap by produceState<ImageBitmap?>(
        initialValue = AudioCovers.peek(item.uri, px)?.asImageBitmap(), item.uri, px
    ) {
        // The same composable is reused for another song (the player's next / previous): produceState keeps the
        // value of the previous key, so it has to be set again here, or the old cover stays on screen, also for a
        // song that has no cover at all (it must fall back to the note).
        value = AudioCovers.peek(item.uri, px)?.asImageBitmap()
        if (value == null) value = AudioCovers.load(context, item.uri, px)?.asImageBitmap()
    }
    Box(
        modifier
            .size(size)
            .clip(RoundedCornerShape(corner))
            .background(AudioPink.copy(alpha = 0.15f)),
        contentAlignment = Alignment.Center
    ) {
        val image = bitmap
        if (image != null) {
            Image(
                bitmap = image,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize()
            )
        } else {
            Icon(Icons.Default.MusicNote, contentDescription = null, tint = AudioPink, modifier = Modifier.size(size * 0.5f))
        }
    }
}

/** "12 ملف" in the right Arabic form (one, two, 3-10, 11-99, the rest), as Vid2Audio writes it. */
private fun songCountText(n: Int): String = when {
    n == 1 -> tr("ملف واحد", "1 file")
    n == 2 -> tr("ملفان", "2 files")
    n % 100 in 3..10 -> tr("$n ملفات", "$n files")
    n % 100 in 11..99 -> tr("$n ملفاً", "$n files")
    else -> tr("$n ملف", "$n files")
}

@Composable
private fun AudioSearchField(query: String, onChange: (String) -> Unit) {
    OutlinedTextField(
        value = query,
        onValueChange = onChange,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 4.dp, vertical = 4.dp),
        placeholder = { Text(tr("بحث باسم الملف…", "Search by file name…"), style = MaterialTheme.typography.bodyMedium) },
        leadingIcon = {
            Icon(Icons.Default.Search, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
        },
        trailingIcon = if (query.isNotEmpty()) {
            {
                IconButton(onClick = { onChange("") }) {
                    Icon(Icons.Default.Clear, contentDescription = tr("مسح", "Clear"))
                }
            }
        } else null,
        singleLine = true,
        shape = RoundedCornerShape(16.dp)
    )
}

/**
 * The folders that hold audio. Outside the ticking mode a tap opens one. In the mode a tap ticks / unticks the whole
 * folder (the box shows all / some / none of its songs ticked), a long press ticks the folders up to it, and "فتح" opens one.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun FolderList(
    folders: List<AudioFolder>,
    selected: Set<Uri>,
    selecting: Boolean,
    onOpen: (AudioFolder) -> Unit,
    onToggle: (AudioFolder) -> Unit,
    onLongClick: (AudioFolder) -> Unit
) {
    LazyColumn(Modifier.fillMaxSize()) {
        items(folders, key = { it.path }) { folder ->
            val picked = if (selected.isEmpty()) 0 else folder.items.count { it.uri in selected }
            val full = picked > 0 && picked == folder.items.size
            Row(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(if (selecting && full) pickedTint() else Color.Transparent)
                    .combinedClickable(
                        onClick = { if (selecting) onToggle(folder) else onOpen(folder) },
                        onLongClick = { onLongClick(folder) }
                    )
                    .padding(vertical = 8.dp, horizontal = 4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    Modifier
                        .size(52.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(AudioPink.copy(alpha = 0.15f)),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(Icons.Default.Folder, contentDescription = null, tint = AudioPink, modifier = Modifier.size(28.dp))
                }
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(folder.name, maxLines = 1, overflow = TextOverflow.Ellipsis, fontWeight = FontWeight.Bold)
                    if (folder.path.isNotEmpty()) {
                        Text(
                            folder.path,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    Text(
                        if (picked > 0) tr("${songCountText(folder.items.size)} • محدد $picked", "${songCountText(folder.items.size)} • $picked selected") else songCountText(folder.items.size),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                if (selecting) {
                    TextButton(onClick = { onOpen(folder) }) { Text(tr("فتح", "Open")) }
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
 * The songs of a folder (or of a search). A tap on the row ticks the song; a tap on its cover opens the player; a long
 * press on either starts the ticking mode, or in the mode ticks the range up to it.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun SongList(
    songs: List<AudioItem>,
    selected: Set<Uri>,
    showFolder: Boolean,
    onTick: (AudioItem) -> Unit,
    onLongClick: (AudioItem) -> Unit,
    onPlay: (Int) -> Unit
) {
    val context = LocalContext.current
    LazyColumn(Modifier.fillMaxSize()) {
        itemsIndexed(songs, key = { _, song -> song.key }) { index, song ->
            val picked = song.uri in selected
            Row(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(if (picked) pickedTint() else Color.Transparent)
                    .combinedClickable(onClick = { onTick(song) }, onLongClick = { onLongClick(song) })
                    .padding(vertical = 6.dp, horizontal = 4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                // the cover: its own tap plays, and it has to pass the long press on to the same action as the row
                Box(Modifier.combinedClickable(onClick = { onPlay(index) }, onLongClick = { onLongClick(song) })) {
                    AudioCover(song, size = 52.dp)
                    Box(
                        Modifier
                            .align(Alignment.BottomEnd)
                            .padding(3.dp)
                            .size(20.dp)
                            .clip(CircleShape)
                            .background(Color.Black.copy(alpha = 0.55f)),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(Icons.Default.PlayArrow, contentDescription = tr("تشغيل", "Play"), tint = Color.White, modifier = Modifier.size(14.dp))
                    }
                }
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(song.name, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    val parts = ArrayList<String>(3)
                    if (song.durationMs > 0) parts.add(formatDuration(song.durationMs))
                    if (song.size > 0) parts.add(Formatter.formatShortFileSize(context, song.size))
                    if (showFolder && song.folderName.isNotEmpty()) parts.add(song.folderName)
                    if (parts.isNotEmpty()) {
                        Text(
                            parts.joinToString(" • "),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
                // only shows the state: the tap is handled by the whole row
                Checkbox(checked = picked, onCheckedChange = null, modifier = Modifier.padding(end = 4.dp))
            }
        }
    }
}
