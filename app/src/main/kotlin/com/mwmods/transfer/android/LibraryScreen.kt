// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) MWMods

package com.mwmods.transfer.android

import android.Manifest
import android.app.Activity
import android.text.format.Formatter
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.Android
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.FolderSpecial
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.InsertDriveFile
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Movie
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.ScrollableTabRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.mwmods.transfer.core.LibraryEntry
import com.mwmods.transfer.core.LibraryPaths
import com.mwmods.transfer.core.LibraryTab
import com.mwmods.transfer.core.MultiSelection
import com.mwmods.transfer.core.ReceiveCategory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.DateFormat
import java.util.Date
import kotlin.math.abs

internal enum class LibraryUiTab(private val ar: String, private val en: String) {
    ALL("الكل", "All"),
    APPS("تطبيقات", "Apps"),
    VIDEOS("فيديو", "Videos"),
    AUDIO("صوت", "Audio"),
    IMAGES("صور", "Images"),
    DOCS("مستندات", "Documents"),
    FILES("ملفات", "Files");

    val label: String get() = tr(ar, en)
}

private fun tabVectorIcon(tab: LibraryUiTab): ImageVector = when (tab) {
    LibraryUiTab.ALL -> Icons.Default.FolderSpecial
    LibraryUiTab.APPS -> Icons.Default.Android
    LibraryUiTab.VIDEOS -> Icons.Default.Movie
    LibraryUiTab.AUDIO -> Icons.Default.MusicNote
    LibraryUiTab.IMAGES -> Icons.Default.Image
    LibraryUiTab.DOCS -> Icons.Default.Description
    LibraryUiTab.FILES -> Icons.Default.InsertDriveFile
}

private fun categoryVectorIcon(category: ReceiveCategory): ImageVector = when (category) {
    ReceiveCategory.APPS -> Icons.Default.Android
    ReceiveCategory.VIDEOS -> Icons.Default.Movie
    ReceiveCategory.AUDIO -> Icons.Default.MusicNote
    ReceiveCategory.IMAGES -> Icons.Default.Image
    ReceiveCategory.FILES -> Icons.Default.InsertDriveFile
}

private fun categoryColor(category: ReceiveCategory): Color = when (category) {
    ReceiveCategory.APPS -> Color(0xFF10B981)
    ReceiveCategory.VIDEOS -> Color(0xFF8B5CF6)
    ReceiveCategory.AUDIO -> Color(0xFFEC4899)
    ReceiveCategory.IMAGES -> Color(0xFF06B6D4)
    ReceiveCategory.FILES -> Color(0xFF64748B)
}

private fun entriesForTab(index: com.mwmods.transfer.core.LibraryIndex, tab: LibraryUiTab): List<LibraryEntry> = when (tab) {
    LibraryUiTab.ALL -> index.folders() + index.files()
    LibraryUiTab.APPS -> index.of(LibraryTab.APPS)
    LibraryUiTab.VIDEOS -> index.of(LibraryTab.VIDEOS)
    LibraryUiTab.AUDIO -> index.of(LibraryTab.AUDIO)
    LibraryUiTab.IMAGES -> index.of(LibraryTab.IMAGES)
    LibraryUiTab.DOCS -> index.all.filter { DocTypes.isDocument(it.name) }
    LibraryUiTab.FILES -> index.folders() + index.files().filter(::isOtherFile)
}

private fun isOtherFile(entry: LibraryEntry): Boolean =
    entry.category == ReceiveCategory.FILES && !DocTypes.isDocument(entry.name)

private fun searchLibrary(index: com.mwmods.transfer.core.LibraryIndex, tab: LibraryUiTab, query: String): List<LibraryEntry> {
    val q = query.trim().lowercase()
    if (q.isEmpty()) return entriesForTab(index, tab)
    // a search also looks inside the folders, and finds folders by their name
    val files = when (tab) {
        LibraryUiTab.ALL -> index.all
        LibraryUiTab.FILES -> index.all.filter(::isOtherFile)
        else -> entriesForTab(index, tab)
    }
    val folders = if (tab == LibraryUiTab.ALL || tab == LibraryUiTab.FILES) index.allFolders else emptyList()
    return folders.filter { it.name.lowercase().contains(q) } +
        files.filter { it.name.lowercase().contains(q) || it.folder.lowercase().contains(q) }
}

/** What an open folder shows: its sub-folders, then its files; a search goes through everything inside it. */
private fun searchFolder(index: com.mwmods.transfer.core.LibraryIndex, folder: String, query: String): List<LibraryEntry> {
    val q = query.trim().lowercase()
    if (q.isEmpty()) return index.folders(folder) + index.files(folder)
    return index.allFolders.filter { LibraryPaths.isInside(it.relPath, folder) && it.name.lowercase().contains(q) } +
        index.under(folder).filter { it.name.lowercase().contains(q) }
}

/** "2 مجلد • 15 ملف • 30 MB": the files inside the folders are counted too. */
private fun summaryOf(context: android.content.Context, index: com.mwmods.transfer.core.LibraryIndex, entries: List<LibraryEntry>): String {
    val folders = entries.count { it.isFolder }
    val files = index.expand(entries)
    val start = if (folders > 0) tr("$folders مجلد • ", "$folders folders • ") else ""
    return start + tr("${files.size} ملف • ", "${files.size} files • ") + Formatter.formatFileSize(context, files.sumOf { it.size })
}

private fun groupedEntries(index: com.mwmods.transfer.core.LibraryIndex): List<Triple<String, ImageVector, List<LibraryEntry>>> {
    val list = ArrayList<Triple<String, ImageVector, List<LibraryEntry>>>()
    val folders = index.folders()
    if (folders.isNotEmpty()) list.add(Triple(tr("مجلدات", "Folders"), Icons.Default.Folder, folders))
    val all = index.files()
    val apps = all.filter { it.category == ReceiveCategory.APPS }
    if (apps.isNotEmpty()) list.add(Triple(tr("تطبيقات", "Apps"), Icons.Default.Android, apps))
    val videos = all.filter { it.category == ReceiveCategory.VIDEOS }
    if (videos.isNotEmpty()) list.add(Triple(tr("فيديو", "Videos"), Icons.Default.Movie, videos))
    val audio = all.filter { it.category == ReceiveCategory.AUDIO }
    if (audio.isNotEmpty()) list.add(Triple(tr("صوت", "Audio"), Icons.Default.MusicNote, audio))
    val images = all.filter { it.category == ReceiveCategory.IMAGES }
    if (images.isNotEmpty()) list.add(Triple(tr("صور", "Images"), Icons.Default.Image, images))
    val docs = all.filter { DocTypes.isDocument(it.name) }
    if (docs.isNotEmpty()) list.add(Triple(tr("مستندات", "Documents"), Icons.Default.Description, docs))
    val files = all.filter { it.category == ReceiveCategory.FILES && !DocTypes.isDocument(it.name) }
    if (files.isNotEmpty()) list.add(Triple(tr("ملفات أخرى", "Other files"), Icons.Default.InsertDriveFile, files))
    return list
}

/** An empty selection of library files; a file is identified by its path inside the app folder. */
private fun newLibrarySelection() = MultiSelection<LibraryEntry> { it.relPath }

/**
 * Everything the app received, newest first: an "all" tab (grouped by type) and one tab per type.
 *
 * Several files at once (the same way as the Library of WardTube): a long press on a file, or "تحديد متعدد" in the
 * menu, turns on the ticking mode. A tap ticks / unticks a file, a long press on another file ticks the whole range
 * up to it, and the bar at the bottom shares or deletes everything ticked. Back ends the mode (before it closes the
 * search). The ticks survive a change of tab or search, because [MultiSelection] keeps the files themselves.
 *
 * A sideways swipe on the list moves between the tabs, the way it does in the Library of WardTube: the page follows the
 * finger and fades a little, the tab bar follows at once, and there is no wrap-around at either end. The layout is
 * right-to-left, so a swipe to the right goes to the next tab (the one on the left), the way a page turns. A tap on a
 * tab slides to it as well.
 *
 * The search field is hidden until the magnifier in the top bar is tapped: it slides open and the keyboard comes up;
 * the magnifier again, or Back, closes it and clears the text.
 */
@OptIn(ExperimentalComposeUiApi::class, ExperimentalFoundationApi::class)
@Composable
internal fun LibraryScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val keyboard = LocalSoftwareKeyboardController.current
    val focusManager = LocalFocusManager.current

    var refresh by remember { mutableStateOf(0) }
    val tabs = remember { LibraryUiTab.values() }
    // the pager keeps the page (and survives a rotation); the tab is the page that is mostly on screen, so it follows the
    // finger while swiping, like the chips of WardTube's Library
    val pagerState = rememberPagerState(initialPage = 0) { tabs.size }
    val tab = tabs[pagerState.currentPage.coerceIn(0, tabs.size - 1)]
    var query by rememberSaveable { mutableStateOf("") }
    var searchOpen by rememberSaveable { mutableStateOf(false) }
    // the keyboard comes up only when the user opened the search, not when it is restored after a rotation
    var focusSearch by remember { mutableStateOf(false) }
    var selecting by rememberSaveable { mutableStateOf(false) }
    var selection by remember { mutableStateOf(newLibrarySelection()) }
    var deleting by remember { mutableStateOf<List<LibraryEntry>>(emptyList()) }
    // the folder that is open (its path inside the app folder); null = the tabs
    var openFolder by rememberSaveable { mutableStateOf<String?>(null) }
    val tabsState = rememberSaveableStateHolder()
    // the delete that is running (it may be waiting for the answer of a system dialog); only one at a time
    var deleteRun by remember { mutableStateOf<DeleteRun?>(null) }

    // keeps the previous list on screen while it reloads
    val content by produceState<LibraryContent?>(initialValue = null, refresh) {
        value = withContext(Dispatchers.IO) { LibraryRepo.load(context) }
    }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { refresh++ }
    // the system's own question before it deletes files this app does not own (Android 10+)
    val systemDelete = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { result ->
        deleteRun?.onSystemResult(result.resultCode == Activity.RESULT_OK)
    }

    val loaded = content
    val index = loaded?.index
    val hasFiles = loaded != null && !loaded.needsPermission &&
        (loaded.index.all.isNotEmpty() || loaded.index.allFolders.isNotEmpty())

    // The files on screen, in the order they are drawn: a range of ticks follows this order.
    val order: List<LibraryEntry> = remember(index, tab, query, openFolder) {
        val folder = openFolder
        when {
            index == null -> emptyList()
            folder != null -> searchFolder(index, folder, query)
            tab == LibraryUiTab.ALL && query.isBlank() -> groupedEntries(index).flatMap { it.third }
            else -> searchLibrary(index, tab, query)
        }
    }

    fun closeSearch() {
        searchOpen = false
        query = ""
        keyboard?.hide()
        focusManager.clearFocus()
    }

    fun exitSelection() {
        selecting = false
        selection = newLibrarySelection()
    }

    fun openEntry(entry: LibraryEntry) {
        if (entry.isFolder) {
            if (searchOpen) closeSearch()
            openFolder = entry.relPath
        } else {
            loaded?.itemOf(entry)?.let { LibraryActions.open(context, it) }
        }
    }

    fun goUp() {
        openFolder = openFolder?.let { LibraryPaths.containerOf(it).ifEmpty { null } }
    }

    fun shareEntries(entries: List<LibraryEntry>) {
        val items = loaded?.itemsOf(entries).orEmpty()
        if (items.isEmpty()) {
            Toast.makeText(context, tr("المجلد فارغ", "Folder is empty"), Toast.LENGTH_SHORT).show()
        } else {
            LibraryActions.shareMany(context, items)
        }
    }

    fun onRowClick(entry: LibraryEntry) {
        if (selecting) selection = selection.toggle(entry) else openEntry(entry)
    }

    /** Starts the ticking mode with this file ticked; while selecting, ticks the range up to it. */
    fun onRowLongClick(entry: LibraryEntry) {
        if (selecting) {
            selection = selection.selectRange(order, entry)
        } else {
            selecting = true
            selection = selection.toggle(entry)
        }
    }

    // a ticked file that is gone (deleted elsewhere) cannot be shared or deleted any more
    LaunchedEffect(content) {
        content?.let { c ->
            selection = selection.retainOnly((c.index.all + c.index.allFolders).mapTo(HashSet()) { it.relPath })
            // the open folder is gone: go up to the nearest one that is still there
            while (openFolder?.let { c.index.folder(it) == null } == true) goUp()
        }
    }
    // nothing left in the library: the search and the ticking mode have nothing to work on
    LaunchedEffect(hasFiles, loaded == null) {
        if (loaded != null && !hasFiles) {
            if (searchOpen) closeSearch()
            if (selecting) exitSelection()
        }
    }

    // registered in this order on purpose: the last one registered is asked first, so Back ends the ticking mode
    // before it closes the search, and both before it leaves the screen
    BackHandler(enabled = openFolder != null) { goUp() }
    BackHandler(enabled = searchOpen) { closeSearch() }
    BackHandler(enabled = selecting) { exitSelection() }

    Column(Modifier.fillMaxSize()) {
        LibraryToolbar(
            selecting = selecting,
            selectedCount = selection.count,
            fileCount = index?.count(LibraryTab.ALL) ?: 0,
            hasFiles = hasFiles,
            searchOpen = searchOpen,
            allSelected = selection.allSelected(order),
            folderName = openFolder?.substringAfterLast('/'),
            onNavigate = {
                when {
                    selecting -> exitSelection()
                    searchOpen -> closeSearch()
                    openFolder != null -> goUp()
                    else -> onBack()
                }
            },
            onToggleSearch = {
                if (searchOpen) {
                    closeSearch()
                } else {
                    focusSearch = true
                    searchOpen = true
                }
            },
            onToggleAll = {
                selection = if (selection.allSelected(order)) selection.deselectAll(order) else selection.selectAll(order)
            },
            onToggleSelecting = {
                if (selecting) {
                    exitSelection()
                } else {
                    selecting = true
                }
            },
            onRefresh = { refresh++ }
        )

        // Hidden until the magnifier is tapped; slides open under the top bar.
        AnimatedVisibility(
            visible = searchOpen && hasFiles,
            enter = expandVertically(animationSpec = tween(200)) + fadeIn(animationSpec = tween(200)),
            exit = shrinkVertically(animationSpec = tween(200)) + fadeOut(animationSpec = tween(200))
        ) {
            val focusRequester = remember { FocusRequester() }
            LaunchedEffect(Unit) {
                if (focusSearch) {
                    delay(60)   // the field must be on screen before the keyboard can attach to it
                    runCatching { focusRequester.requestFocus() }
                    keyboard?.show()
                }
            }
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                singleLine = true,
                shape = RoundedCornerShape(28.dp),
                placeholder = { Text(tr("بحث باسم الملف", "Search by file name")) },
                leadingIcon = {
                    Icon(
                        imageVector = Icons.Default.Search,
                        contentDescription = tr("بحث", "Search"),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(20.dp)
                    )
                },
                trailingIcon = if (query.isNotEmpty()) {
                    {
                        IconButton(onClick = { query = "" }) {
                            Icon(
                                imageVector = Icons.Default.Close,
                                contentDescription = tr("مسح النص", "Clear text"),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(20.dp)
                            )
                        }
                    }
                } else null,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = {
                    keyboard?.hide()
                    focusManager.clearFocus()
                }),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 4.dp, bottom = 4.dp)
                    .focusRequester(focusRequester)
            )
        }

        when {
            loaded == null -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                CircularProgressIndicator()
            }
            loaded.needsPermission -> Column(
                Modifier.fillMaxSize(),
                verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text(
                    tr("اسمح للتطبيق بالوصول إلى التخزين ليعرض الملفات المستلمة", "Allow storage access so the app can show received files"),
                    textAlign = TextAlign.Center
                )
                Button(
                    onClick = { permission.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE) },
                    modifier = Modifier.padding(top = 16.dp)
                ) { Text(tr("السماح", "Allow")) }
            }
            else -> {
                val libraryIndex = loaded.index
                val renderRow: @Composable (LibraryEntry) -> Unit = { entry ->
                    LibraryRow(
                        entry = entry,
                        item = loaded.itemOf(entry),
                        selecting = selecting,
                        selected = selection.isSelected(entry),
                        onClick = { onRowClick(entry) },
                        onLongClick = { onRowLongClick(entry) },
                        onOpen = { openEntry(entry) },
                        onShare = { shareEntries(listOf(entry)) },
                        onDelete = { deleting = listOf(entry) }
                    )
                }

                val folderPath = openFolder
                if (folderPath != null) {
                    val rows = remember(libraryIndex, folderPath, query) { searchFolder(libraryIndex, folderPath, query) }
                    Text(
                        summaryOf(context, libraryIndex, rows),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 8.dp, bottom = 4.dp, start = 8.dp)
                    )
                    if (rows.isEmpty()) {
                        Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                            Text(
                                if (query.isNotBlank()) tr("لا توجد نتائج لهذا البحث", "No results for this search") else tr("المجلد فارغ", "Folder is empty"),
                                textAlign = TextAlign.Center,
                                modifier = Modifier.padding(24.dp)
                            )
                        }
                    } else {
                        // a new list for each folder, so that every folder opens at its top
                        key(folderPath) {
                            LazyColumn(Modifier.weight(1f).fillMaxWidth().padding(horizontal = 6.dp)) {
                                items(rows, key = { it.relPath }) { entry -> renderRow(entry) }
                            }
                        }
                    }
                } else {
                    // keeps the scroll position of the tabs while a folder is open
                    tabsState.SaveableStateProvider("tabs") {
                    ScrollableTabRow(
                        selectedTabIndex = tab.ordinal,
                        edgePadding = 12.dp,
                        containerColor = Color.Transparent,
                        contentColor = MaterialTheme.colorScheme.primary
                    ) {
                        for (t in LibraryUiTab.values()) {
                            val count = entriesForTab(libraryIndex, t).size
                            Tab(
                                selected = t == tab,
                                onClick = { scope.launch { pagerState.animateScrollToPage(t.ordinal) } },
                                text = {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Icon(tabVectorIcon(t), contentDescription = null, modifier = Modifier.size(16.dp))
                                        Spacer(Modifier.width(6.dp))
                                        Text(t.label, fontWeight = if (t == tab) FontWeight.Bold else FontWeight.Normal)
                                        if (count > 0) {
                                            Spacer(Modifier.width(4.dp))
                                            Box(
                                                Modifier
                                                    .clip(CircleShape)
                                                    .background(if (t == tab) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceVariant)
                                                    .padding(horizontal = 6.dp, vertical = 2.dp)
                                            ) {
                                                Text(
                                                    "$count",
                                                    fontSize = 11.sp,
                                                    color = if (t == tab) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurfaceVariant
                                                )
                                            }
                                        }
                                    }
                                }
                            )
                        }
                    }
                    if (hasFiles) {
                        Text(
                            summaryOf(context, libraryIndex, entriesForTab(libraryIndex, tab)),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(top = 8.dp, bottom = 4.dp, start = 8.dp)
                        )
                    }

                    // One page per tab; a swipe moves between them (see the doc of this screen).
                    HorizontalPager(
                        state = pagerState,
                        modifier = Modifier.weight(1f).fillMaxWidth()
                    ) { page ->
                        val pageTab = tabs[page]
                        val pageShown = remember(libraryIndex, pageTab, query) { searchLibrary(libraryIndex, pageTab, query) }
                        val pageGrouped = pageTab == LibraryUiTab.ALL && query.isBlank()
                        Box(
                            Modifier
                                .fillMaxSize()
                                .graphicsLayer {
                                    // the further a page is from the middle, the fainter it is (WardTube does the same)
                                    val away = abs((pagerState.currentPage - page) + pagerState.currentPageOffsetFraction)
                                    alpha = 1f - 0.65f * away.coerceIn(0f, 1f)
                                }
                        ) {
                            if (pageShown.isEmpty()) {
                                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                                    Text(
                                        if (libraryIndex.all.isEmpty() && libraryIndex.allFolders.isEmpty()) {
                                            tr("لم تستلم أي ملفات بعد.\nكل ما تستلمه سيظهر هنا مرتبًا حسب النوع.", "You haven’t received any files yet.\nEverything you receive appears here, sorted by type.")
                                        } else if (query.isNotBlank()) {
                                            tr("لا توجد نتائج لهذا البحث", "No results for this search")
                                        } else {
                                            tr("لا توجد ملفات في هذا القسم", "No files in this section")
                                        },
                                        textAlign = TextAlign.Center,
                                        modifier = Modifier.padding(24.dp)
                                    )
                                }
                            } else {
                                LazyColumn(Modifier.fillMaxSize().padding(horizontal = 6.dp)) {
                                    if (pageGrouped) {
                                        for ((title, vectorIcon, list) in groupedEntries(libraryIndex)) {
                                            item(key = "header-$title") {
                                                Row(
                                                    modifier = Modifier
                                                        .fillMaxWidth()
                                                        .padding(top = 16.dp, bottom = 6.dp, start = 6.dp),
                                                    verticalAlignment = Alignment.CenterVertically
                                                ) {
                                                    Box(
                                                        modifier = Modifier
                                                            .size(28.dp)
                                                            .clip(CircleShape)
                                                            .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.12f)),
                                                        contentAlignment = Alignment.Center
                                                    ) {
                                                        Icon(
                                                            imageVector = vectorIcon,
                                                            contentDescription = null,
                                                            tint = MaterialTheme.colorScheme.primary,
                                                            modifier = Modifier.size(16.dp)
                                                        )
                                                    }
                                                    Spacer(Modifier.width(8.dp))
                                                    Text(
                                                        title,
                                                        fontWeight = FontWeight.Bold,
                                                        style = MaterialTheme.typography.titleMedium
                                                    )
                                                    Spacer(Modifier.width(6.dp))
                                                    Text(
                                                        "(${list.size})",
                                                        style = MaterialTheme.typography.bodySmall,
                                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                                    )
                                                }
                                            }
                                            items(list, key = { it.relPath }) { entry -> renderRow(entry) }
                                        }
                                    } else {
                                        items(pageShown, key = { it.relPath }) { entry -> renderRow(entry) }
                                    }
                                }
                            }
                        }
                    }
                    }
                }
            }
        }

        // Shown while files are ticked: share or delete all of them.
        AnimatedVisibility(visible = selecting && !selection.isEmpty) {
            Surface(Modifier.fillMaxWidth(), shadowElevation = 8.dp, tonalElevation = 2.dp) {
                Row(
                    Modifier.padding(horizontal = 4.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedButton(
                        onClick = { shareEntries(selection.entries()) },
                        modifier = Modifier.weight(1f)
                    ) { Text(tr("مشاركة (", "Share (") + selection.count + ")") }
                    Button(
                        onClick = { deleting = selection.entries() },
                        modifier = Modifier.weight(1f),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = MaterialTheme.colorScheme.error,
                            contentColor = MaterialTheme.colorScheme.onError
                        )
                    ) { Text(tr("حذف (", "Delete (") + selection.count + ")") }
                }
            }
        }
    }

    if (deleting.isNotEmpty()) {
        val entries = deleting
        val items = loaded?.itemsOf(entries).orEmpty()
        val folderPaths = entries.filter { it.isFolder }.map { it.relPath }
        val single = entries.singleOrNull()
        AlertDialog(
            onDismissRequest = { deleting = emptyList() },
            title = {
                Text(
                    when {
                        single == null -> tr("حذف العناصر المحددة؟", "Delete selected items?")
                        single.isFolder -> tr("حذف المجلد؟", "Delete folder?")
                        else -> tr("حذف الملف؟", "Delete file?")
                    }
                )
            },
            text = {
                Text(
                    when {
                        single != null && !single.isFolder -> tr("سيُحذف «", "“") + single.name + tr("» من هاتفك نهائيًا.", "” will be permanently deleted from your phone.")
                        single != null && items.isEmpty() -> tr("سيُحذف المجلد الفارغ «", "The empty folder will be deleted: “") + single.name + tr("».", "”.")
                        single != null -> tr("سيُحذف المجلد «", "The folder “") + single.name + tr("» وكل ما فيه (", "” and everything in it (") + items.size + tr(" ملف) من هاتفك نهائيًا.", " files) will be permanently deleted from your phone.")
                        folderPaths.isNotEmpty() ->
                            tr("ستُحذف العناصر المحددة مع كل ما في المجلدات (", "The selected items and everything inside the folders will be deleted (") + items.size + tr(" ملف) من هاتفك نهائيًا.", " files) will be permanently deleted from your phone.")
                        else -> tr("سيُحذف ", "This will permanently delete ") + items.size + tr(" ملف من هاتفك نهائيًا ولا يمكن استرجاعها.", " files from your phone. This can’t be undone.")
                    }
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    deleting = emptyList()
                    // one delete at a time: a second confirmation while the system dialog is open is ignored
                    if (deleteRun == null) {
                        val total = items.size
                        val newRun = DeleteRun(
                            context = context,
                            items = items,
                            scope = scope,
                            askUser = { sender -> systemDelete.launch(IntentSenderRequest.Builder(sender).build()) },
                            onFinished = { done, failed ->
                                scope.launch {
                                    var foldersLeft = 0
                                    // after a "no" to the system's question nothing at all is touched
                                    if (folderPaths.isNotEmpty() && (total == 0 || done > 0)) {
                                        foldersLeft = withContext(Dispatchers.IO) {
                                            LibraryRepo.removeEmptyFolders(context, folderPaths)
                                        }
                                    }
                                    deleteRun = null
                                    // files the user said no to count as neither: then there is nothing to report
                                    val message = when {
                                        total == 0 && foldersLeft == 0 -> tr("تم حذف المجلد", "Folder deleted")
                                        total == 0 -> tr("تعذّر حذف المجلد", "Couldn’t delete the folder")
                                        done == 0 && failed == 0 -> null
                                        failed == 0 && done == 1 -> tr("تم حذف الملف", "File deleted")
                                        failed == 0 -> tr("تم حذف ", "Deleted ") + done + tr(" ملف", " files")
                                        done == 0 && total == 1 -> tr("تعذّر حذف الملف", "Couldn’t delete the file")
                                        done == 0 -> tr("تعذّر حذف الملفات", "Couldn’t delete the files")
                                        else -> tr("حُذف ", "Deleted ") + done + tr(" وتعذّر حذف ", ", couldn’t delete ") + failed
                                    }
                                    if (message != null) Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
                                    // some files are gone: the ticking mode has done its job
                                    if ((done > 0 || total == 0) && selecting) exitSelection()
                                    refresh++
                                }
                            }
                        )
                        deleteRun = newRun
                        newRun.start()
                    }
                }) { Text(tr("حذف", "Delete")) }
            },
            dismissButton = { TextButton(onClick = { deleting = emptyList() }) { Text(tr("إلغاء", "Cancel")) } }
        )
    }
}

/**
 * The top bar: back, the title with a line under it, the magnifier, and the menu. While ticking, the back button
 * becomes a cross that ends the mode, the title counts the ticked files, and "الكل" ticks everything on screen.
 */
@Composable
private fun LibraryToolbar(
    selecting: Boolean,
    selectedCount: Int,
    fileCount: Int,
    hasFiles: Boolean,
    searchOpen: Boolean,
    allSelected: Boolean,
    folderName: String?,
    onNavigate: () -> Unit,
    onToggleSearch: () -> Unit,
    onToggleAll: () -> Unit,
    onToggleSelecting: () -> Unit,
    onRefresh: () -> Unit
) {
    var menu by remember { mutableStateOf(false) }
    val title = when {
        !selecting -> folderName ?: tr("المكتبة", "Library")
        selectedCount == 0 -> tr("اختر ملفات", "Select files")
        else -> tr("$selectedCount محدد", "$selectedCount selected")
    }
    val subtitle = when {
        selecting -> tr("اضغط مطولًا لتحديد نطاق", "Long-press to select a range")
        folderName != null -> null   // the line under the bar counts what the folder holds
        fileCount > 0 -> tr("$fileCount ملف", "$fileCount files")
        else -> null
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        if (selecting) {
            ToolbarButton(tr("إنهاء التحديد", "Finish selection"), onClick = onNavigate) {
                Icon(Icons.Default.Close, contentDescription = tr("إنهاء التحديد", "Finish selection"), modifier = Modifier.size(22.dp))
            }
        } else {
            ToolbarButton(tr("رجوع", "Back"), onClick = onNavigate) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = tr("رجوع", "Back"), modifier = Modifier.size(24.dp))
            }
        }
        Column(Modifier.weight(1f).padding(horizontal = 4.dp)) {
            Text(
                title,
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            if (subtitle != null) {
                Text(
                    subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
        if (selecting && hasFiles) {
            TextButton(onClick = onToggleAll) { Text(if (allSelected) tr("إلغاء الكل", "Deselect all") else tr("الكل", "All")) }
        }
        if (hasFiles) {
            ToolbarButton(tr("بحث", "Search"), highlighted = searchOpen, onClick = onToggleSearch) {
                Icon(Icons.Default.Search, contentDescription = tr("بحث", "Search"), modifier = Modifier.size(22.dp))
            }
        }
        Box {
            ToolbarButton(tr("المزيد", "More"), onClick = { menu = true }) {
                Icon(Icons.Default.MoreVert, contentDescription = tr("المزيد", "More"), modifier = Modifier.size(24.dp))
            }
            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                if (hasFiles) {
                    DropdownMenuItem(
                        text = { Text(if (selecting) tr("إنهاء التحديد", "Finish selection") else tr("تحديد متعدد", "Multi-select")) },
                        onClick = { menu = false; onToggleSelecting() }
                    )
                }
                DropdownMenuItem(text = { Text(tr("تحديث", "Update")) }, onClick = { menu = false; onRefresh() })
            }
        }
    }
}

/** A round 44dp button for the top bar (also used by the top bar of the pickers, see PickerSelection.kt). */
@Composable
internal fun ToolbarButton(
    description: String,
    modifier: Modifier = Modifier,
    highlighted: Boolean = false,
    onClick: () -> Unit,
    content: @Composable () -> Unit
) {
    Box(
        modifier
            .size(44.dp)
            .clip(CircleShape)
            .background(if (highlighted) MaterialTheme.colorScheme.primary.copy(alpha = 0.12f) else Color.Transparent)
            .clickable(onClick = onClick)
            .semantics { contentDescription = description },
        contentAlignment = Alignment.Center
    ) { content() }
}

/**
 * One received file. While [selecting], a check box replaces the menu button, a tap ticks the file instead of opening
 * it, and a ticked row is tinted.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun LibraryRow(
    entry: LibraryEntry,
    item: LibraryItem?,
    selecting: Boolean,
    selected: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    onOpen: () -> Unit,
    onShare: () -> Unit,
    onDelete: () -> Unit
) {
    val context = LocalContext.current
    var menu by remember { mutableStateOf(false) }

    // An app file shows the app's own name, version and icon (they are read from the file once, then remembered),
    // and a button that follows its install: install -> installing -> open, or try again with the reason.
    val holdsApp = item != null && isAppFile(entry.name)
    val appMeta by produceState<ApkMeta?>(initialValue = ApkMetaStore.cached(entry.relPath, entry.size), entry.relPath, entry.size) {
        if (holdsApp && item != null && value == null) value = ApkMetaStore.metaOf(context, item)
    }
    val app = appMeta
    val (appAction, appState) = rememberAppAction(app?.packageName.orEmpty(), app?.versionCode ?: 0L)
    val installApp = { if (item != null) LibraryActions.install(context, item, app?.packageName) }
    val rowClick: () -> Unit =
        if (!selecting && app != null && appAction == AppAction.OPEN) {
            { AppStatus.open(context, app.packageName) }
        } else {
            onClick
        }

    val details = if (entry.isFolder && entry.fileCount == 0) {
        tr("مجلد فارغ", "Empty folder")
    } else buildString {
        if (entry.isFolder) append(entry.fileCount).append(tr(" ملف • ", " files • "))
        app?.versionName?.takeIf { it.isNotBlank() }?.let { append(tr("الإصدار ", "Version ")).append(it).append(" • ") }
        append(Formatter.formatFileSize(context, entry.size))
        if (entry.modified > 0) append(" • ").append(DateFormat.getDateInstance(DateFormat.MEDIUM).format(Date(entry.modified)))
        if (entry.folder.isNotEmpty()) append(" • ").append(entry.folder)
    }
    val isDoc = !entry.isFolder && DocTypes.isDocument(entry.name)
    val vectorIcon = when {
        entry.isFolder -> Icons.Default.Folder
        isDoc -> DocTypes.vectorIconFor(entry.name, false)
        else -> categoryVectorIcon(entry.category)
    }
    val iconColor = when {
        entry.isFolder -> Color(0xFFF59E0B)
        isDoc -> DocTypes.colorFor(entry.name, false)
        else -> categoryColor(entry.category)
    }

    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(if (selected) MaterialTheme.colorScheme.primary.copy(alpha = 0.14f) else Color.Transparent)
            .combinedClickable(onClick = rowClick, onLongClick = onLongClick)
            .padding(vertical = 8.dp, horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (app != null) {
            AppIcon(app.packageName, Modifier.size(42.dp), embedded = app.icon)
        } else {
            Box(
                modifier = Modifier
                    .size(42.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(iconColor.copy(alpha = 0.14f)),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = vectorIcon,
                    contentDescription = null,
                    tint = iconColor,
                    modifier = Modifier.size(22.dp)
                )
            }
        }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(app?.label ?: entry.name, maxLines = 1, overflow = TextOverflow.Ellipsis, fontWeight = FontWeight.Medium)
            Text(details, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (appState is InstallState.Failed) {
                Text(
                    appState.reason,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.error,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            } else if (appState is InstallState.Installed) {
                Text(tr("تم التثبيت بنجاح", "Installed successfully"), style = MaterialTheme.typography.labelSmall, color = Color(0xFF10B981))
            }
        }
        if (selecting) {
            Checkbox(checked = selected, onCheckedChange = null, modifier = Modifier.padding(horizontal = 8.dp))
        } else {
            if (app != null) {
                AppActionButton(
                    appAction,
                    onClick = {
                        when (appAction) {
                            AppAction.OPEN -> AppStatus.open(context, app.packageName)
                            AppAction.INSTALLING -> Unit
                            else -> installApp()
                        }
                    }
                )
            }
            Box {
                IconButton(onClick = { menu = true }) {
                    Icon(
                        imageVector = Icons.Default.MoreVert,
                        contentDescription = tr("خيارات", "Options"),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(20.dp)
                    )
                }
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    DropdownMenuItem(
                        text = { Text(if (app != null) tr("تثبيت", "Install") else tr("فتح", "Open")) },
                        leadingIcon = { Icon(Icons.AutoMirrored.Filled.OpenInNew, null, Modifier.size(20.dp)) },
                        onClick = { menu = false; onOpen() }
                    )
                    DropdownMenuItem(
                        text = { Text(tr("مشاركة", "Share")) },
                        leadingIcon = { Icon(Icons.Default.Share, null, Modifier.size(20.dp)) },
                        onClick = { menu = false; onShare() }
                    )
                    DropdownMenuItem(
                        text = { Text(tr("حذف", "Delete")) },
                        leadingIcon = { Icon(Icons.Default.Delete, null, Modifier.size(20.dp)) },
                        onClick = { menu = false; onDelete() }
                    )
                }
            }
        }
    }
}
