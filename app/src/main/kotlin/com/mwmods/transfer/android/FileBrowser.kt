// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) MWMods

package com.mwmods.transfer.android

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Intent
import android.os.Build
import android.provider.Settings
import android.text.format.Formatter
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Archive
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.FileDownload
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.Movie
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.PhoneAndroid
import androidx.compose.material.icons.filled.SdCard
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.mwmods.transfer.core.MultiSelection
import com.mwmods.transfer.core.PathPicks
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/*
 * In-app file browser (UI): storage roots, folders, files, with tick boxes.
 * Never opens the system picker. Ticked paths go to SendSelection.paths; a ticked folder is sent
 * whole (not offered when sharing through a web browser, where every file needs a flat name).
 *
 * Multi-select like the library (see PickerSelection.kt), with folders ticked like files:
 *   - a long press on a file or folder starts the ticking mode with it ticked;
 *   - in the mode a tap ticks / unticks a file or a folder ("فتح" opens a folder), a long press on another row ticks
 *     the whole range up to it (folders included), and "الكل" ticks every file and folder on screen;
 *   - outside the mode a tap on a folder opens it and a tap on a file ticks it, as before;
 *   - a ticked folder is sent whole, so what is inside it shows as included and cannot be ticked again, and ticking
 *     a folder drops the ticks of what was already ticked inside it (the count stays honest).
 */

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun FileBrowserScreen(
    selection: SendSelection,
    allowFolders: Boolean,
    initialFilter: FileCategoryFilter = FileCategoryFilter.ALL,
    onClose: () -> Unit,
    /** true when this is a page (tab) of the send screen: no "done" button, no back arrow at the top level (see MediaPickerScreen). */
    embedded: Boolean = false,
    active: Boolean = true
) {
    val context = LocalContext.current
    var access by remember { mutableStateOf(FileAccess.hasAccess(context)) }
    var denied by remember { mutableStateOf(false) }
    var asked by remember { mutableStateOf(false) }
    var currentFilter by remember { mutableStateOf(initialFilter) }

    // Android 11+: the "All files access" switch lives in system Settings; we only learn the result on return
    val settingsLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        access = FileAccess.hasAccess(context)
    }
    val permissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        access = ok || FileAccess.hasAccess(context)
        denied = !access
    }

    fun requestAccess() {
        if (Build.VERSION.SDK_INT >= 30) {
            try {
                settingsLauncher.launch(FileAccess.allFilesIntent(context))
            } catch (e: ActivityNotFoundException) {
                settingsLauncher.launch(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
            }
        } else {
            permissionLauncher.launch(Manifest.permission.READ_EXTERNAL_STORAGE)
        }
    }

    val volumes = remember { FileAccess.volumes(context) }
    val shortcuts = remember { FileAccess.shortcuts() }
    var dir by remember { mutableStateOf<File?>(null) }          // null = the list of storage places
    var entries by remember { mutableStateOf<List<File>>(emptyList()) }
    var unreadable by remember { mutableStateOf(false) }
    var loading by remember { mutableStateOf(false) }
    var selecting by remember { mutableStateOf(false) }
    // starts from what the send screen already holds, then every change is written back (see commit)
    var ticks by remember { mutableStateOf(MultiSelection.of<String>({ it }, selection.paths)) }
    // the folder this page opens in (the documents tab opens in Documents): the system Back leaves the tab from there
    var home by remember { mutableStateOf<File?>(null) }

    LaunchedEffect(active) {
        if (active && !access && !asked && Build.VERSION.SDK_INT < 30) {
            asked = true
            permissionLauncher.launch(Manifest.permission.READ_EXTERNAL_STORAGE)
        }
    }
    // the ticks follow the send screen: the other tab (documents <-> files) and "مسح التحديد" change selection.paths too
    LaunchedEffect(selection.paths) {
        if (ticks.entries().toSet() != selection.paths) ticks = MultiSelection.of<String>({ it }, selection.paths)
    }
    LaunchedEffect(Unit) {
        if (initialFilter == FileCategoryFilter.DOCUMENTS && dir == null) {
            val docs = shortcuts.firstOrNull { it.label == tr("المستندات", "Documents") || it.dir.name.equals("Documents", ignoreCase = true) }
            if (docs != null) {
                dir = docs.dir
                home = docs.dir
            }
        }
    }

    LaunchedEffect(dir, access, currentFilter) {
        val target = dir
        if (!access || target == null) {
            entries = emptyList()
            unreadable = false
            return@LaunchedEffect
        }
        loading = true
        val listed = withContext(Dispatchers.IO) { FileAccess.list(target, currentFilter) }
        entries = listed ?: emptyList()
        unreadable = listed == null
        loading = false
    }

    fun goUp() {
        val current = dir ?: return
        val parent = current.parentFile
        val atRoot = volumes.any { it.dir.absolutePath == current.absolutePath }
        dir = if (atRoot || parent == null) null else parent
    }
    // Back ends the ticking mode first, then goes up a folder, then closes
    // embedded: only while there is something to step out of; otherwise Back belongs to the send screen
    BackHandler(enabled = !embedded || (active && (selecting || (dir != null && dir != home)))) {
        if (selecting) selecting = false else if (dir != null) goUp() else onClose()
    }

    /** Writes the ticks back to the send screen. What lies inside a ticked folder goes with the folder: its tick is dropped. */
    fun commit(next: MultiSelection<String>) {
        val tidy = next.retainOnly(PathPicks.withoutCovered(next.entries()).toHashSet())
        ticks = tidy
        selection.paths = tidy.entries().toSet()
    }

    // a ticked folder that holds the folder on screen (or is it): everything here is sent already
    val shownDir = dir
    val covering: String? = remember(shownDir, selection.paths) {
        if (shownDir == null) null else PathPicks.folderCovering(shownDir.absolutePath, selection.paths)
    }
    // what a range and "الكل" tick: the rows on screen in display order, folders only when they can be sent
    val selectable: List<String> = remember(entries, allowFolders, covering) {
        if (covering != null) emptyList() else entries.filter { !it.isDirectory || allowFolders }.map { it.absolutePath }
    }
    val filePaths = remember(entries) { entries.filter { it.isFile }.map { it.absolutePath } }
    val dateFormat = remember { SimpleDateFormat("yyyy/MM/dd HH:mm", Locale.US) }

    fun onRowClick(file: File) {
        if (file.isDirectory) {
            // in the mode a tap ticks the folder (when it can be sent); its "فتح" button opens it
            if (selecting && allowFolders && covering == null) commit(ticks.toggle(file.absolutePath)) else dir = file
        } else if (covering == null) {
            commit(ticks.toggle(file.absolutePath))
        }
    }

    /** Starts the mode with this row ticked; while selecting, ticks the range up to it. */
    fun onRowLongClick(file: File) {
        if (covering != null) return
        if (file.isDirectory && !allowFolders) return
        val path = file.absolutePath
        if (selecting) {
            commit(ticks.selectRange(selectable, path))
        } else {
            selecting = true
            // a range of one: ticks it (it stays ticked if it was) and makes it the anchor
            commit(ticks.selectRange(listOf(path), path))
        }
    }

    val allSelected = selecting && ticks.allSelected(selectable)
    val filesAction: PickerMenuAction? =
        if (access && shownDir != null && covering == null && filePaths.isNotEmpty()) {
            val allFiles = ticks.allSelected(filePaths)
            PickerMenuAction(if (allFiles) tr("إلغاء الملفات", "Cancel files") else tr("تحديد الملفات", "Select files")) {
                commit(if (allFiles) ticks.deselectAll(filePaths) else ticks.selectAll(filePaths))
            }
        } else {
            null
        }

    Column(Modifier.fillMaxSize()) {
        PickerToolbar(
            title = tr("الملفات", "Files"),
            selecting = selecting,
            pickedCount = selection.uris.size + selection.paths.size,
            canSelectAll = selectable.isNotEmpty(),
            allSelected = allSelected,
            canSelect = access && shownDir != null,
            showBack = !embedded || shownDir != null,
            onBack = { if (dir != null) goUp() else onClose() },
            onExitSelecting = { selecting = false },
            onStartSelecting = { selecting = true },
            onToggleAll = {
                commit(if (allSelected) ticks.deselectAll(selectable) else ticks.selectAll(selectable))
            },
            extraAction = filesAction
        )
        if (access) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 2.dp)
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                for (f in FileCategoryFilter.entries) {
                    val selected = currentFilter == f
                    FilterChip(
                        selected = selected,
                        onClick = { currentFilter = f },
                        label = { Text(f.label, fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal) },
                        leadingIcon = {
                            when (f) {
                                FileCategoryFilter.ALL -> Icon(Icons.Default.Folder, null, Modifier.size(16.dp))
                                FileCategoryFilter.DOCUMENTS -> Icon(Icons.Default.Description, null, Modifier.size(16.dp))
                                FileCategoryFilter.MEDIA -> Icon(Icons.Default.Image, null, Modifier.size(16.dp))
                                FileCategoryFilter.ARCHIVES -> Icon(Icons.Default.Archive, null, Modifier.size(16.dp))
                            }
                        }
                    )
                }
            }
            Text(
                dir?.absolutePath ?: tr("اختر مكان التخزين", "Choose storage"),
                style = MaterialTheme.typography.bodySmall.copy(textDirection = TextDirection.Ltr),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 4.dp)
            )
        }

        Box(Modifier.weight(1f).fillMaxWidth()) {
            val shown = dir
            when {
                !access -> AccessNeeded(
                    text = if (Build.VERSION.SDK_INT >= 30) {
                        tr("لعرض ملفات الجهاز داخل التطبيق يحتاج أندرويد تفعيل «الوصول إلى كل الملفات». ستُفتح صفحة إعدادات: فعّل المفتاح لهذا التطبيق ثم ارجع.", "To show device files inside the app, Android needs “All files access”. A settings page will open: turn on the switch for this app, then come back.")
                    } else {
                        tr("لعرض ملفات الجهاز داخل التطبيق يحتاج أندرويد إذنك بقراءة التخزين.", "To show device files inside the app, Android needs your permission to read storage.")
                    },
                    button = if (Build.VERSION.SDK_INT >= 30) tr("فتح الإعدادات", "Open settings") else tr("السماح", "Allow"),
                    onGrant = { requestAccess() },
                    onSettings = if (denied) ({ context.startActivity(WifiHelper.appSettingsIntent(context)) }) else null
                )
                shown == null -> LazyColumn(Modifier.fillMaxSize().padding(horizontal = 12.dp)) {
                    items(volumes, key = { "v" + it.dir.absolutePath }) { root ->
                        val isPrimary = root.dir == volumes[0].dir
                        PlaceRow(
                            imageVector = if (isPrimary) Icons.Default.PhoneAndroid else Icons.Default.SdCard,
                            iconTint = if (isPrimary) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.tertiary,
                            label = root.label
                        ) { dir = root.dir }
                    }
                    if (shortcuts.isNotEmpty()) {
                        item(key = "shortcuts-title") {
                            Text(
                                tr("اختصارات سريعة", "Quick shortcuts"),
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier.padding(top = 16.dp, bottom = 8.dp, start = 4.dp)
                            )
                        }
                        items(shortcuts, key = { "s" + it.dir.absolutePath }) { place ->
                            val (icon, tint) = when (place.label) {
                                tr("المستندات", "Documents") -> Icons.Default.Description to Color(0xFFEF4444)
                                tr("التنزيلات", "Downloads") -> Icons.Default.FileDownload to Color(0xFF2563EB)
                                tr("الصور", "Pictures") -> Icons.Default.Image to Color(0xFF06B6D4)
                                tr("الكاميرا", "Camera") -> Icons.Default.Image to Color(0xFF10B981)
                                tr("الأفلام", "Movies") -> Icons.Default.Movie to Color(0xFF8B5CF6)
                                tr("الموسيقى", "Music") -> Icons.Default.MusicNote to Color(0xFFEC4899)
                                else -> Icons.Default.Folder to Color(0xFFF59E0B)
                            }
                            PlaceRow(
                                imageVector = icon,
                                iconTint = tint,
                                label = place.label
                            ) { dir = place.dir }
                        }
                    }
                }
                loading -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
                unreadable -> Box(Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
                    Text(tr("تعذّر قراءة هذا المجلد. أندرويد يمنع الوصول إلى بعض المجلدات مثل بيانات التطبيقات الأخرى.", "Couldn’t read this folder. Android blocks some folders, such as other apps’ data."), textAlign = TextAlign.Center)
                }
                entries.isEmpty() -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text(
                        if (currentFilter == FileCategoryFilter.DOCUMENTS) tr("لا توجد مستندات في هذا المجلد", "No documents in this folder") else tr("المجلد فارغ", "Folder is empty"),
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                else -> LazyColumn(Modifier.fillMaxSize().padding(horizontal = 8.dp)) {
                    items(entries, key = { it.absolutePath }) { file ->
                        val isDir = file.isDirectory
                        val path = file.absolutePath
                        val modified = remember(path) { dateFormat.format(Date(file.lastModified())) }
                        val picked = covering != null || path in selection.paths
                        val details = if (isDir) modified else Formatter.formatFileSize(context, file.length()) + " • " + modified
                        val subtitle = if (covering != null) details + tr(" • ضمن مجلد محدد", " • inside a selected folder") else details
                        val vectorIcon = DocTypes.vectorIconFor(file.name, isDir)
                        val iconColor = DocTypes.colorFor(file.name, isDir)

                        Row(
                            Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .background(if (picked) pickedTint() else Color.Transparent)
                                .combinedClickable(
                                    onClick = { onRowClick(file) },
                                    onLongClick = { onRowLongClick(file) }
                                )
                                .padding(vertical = 8.dp, horizontal = 6.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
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
                            Spacer(Modifier.width(12.dp))
                            Column(Modifier.weight(1f)) {
                                Text(file.name, maxLines = 1, overflow = TextOverflow.Ellipsis, fontWeight = FontWeight.Medium)
                                Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            if (isDir && selecting && allowFolders && covering == null) {
                                TextButton(onClick = { dir = file }) { Text(tr("فتح", "Open")) }
                            }
                            if (!isDir || allowFolders) {
                                Checkbox(
                                    checked = picked,
                                    onCheckedChange = { commit(ticks.toggle(path)) },
                                    enabled = covering == null
                                )
                            }
                        }
                    }
                }
            }
        }

        if (!embedded) {
            Button(onClick = onClose, modifier = Modifier.fillMaxWidth().height(52.dp)) {
                Text(tr("تم (${selection.uris.size + selection.paths.size} محدد)", "Done (${selection.uris.size + selection.paths.size} selected)"), fontSize = 18.sp)
            }
        }
    }
}

@Composable
private fun PlaceRow(
    imageVector: ImageVector,
    iconTint: Color = MaterialTheme.colorScheme.primary,
    label: String,
    onClick: () -> Unit
) {
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .clickable(onClick = onClick)
            .padding(vertical = 10.dp, horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .size(44.dp)
                .clip(RoundedCornerShape(12.dp))
                .background(iconTint.copy(alpha = 0.12f)),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = imageVector,
                contentDescription = null,
                tint = iconTint,
                modifier = Modifier.size(24.dp)
            )
        }
        Spacer(Modifier.width(14.dp))
        Text(label, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Medium, modifier = Modifier.weight(1f))
    }
}
