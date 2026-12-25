// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) MWMods

package com.mwmods.transfer.android

import android.content.Context
import android.net.Uri
import android.text.format.Formatter
import android.util.LruCache
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material3.Icon
import androidx.compose.material.icons.filled.Android
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.Movie
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.Search
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ScrollableTabRow
import androidx.compose.material3.Switch
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.graphics.drawable.toBitmap
import com.mwmods.transfer.core.FileSource
import com.mwmods.transfer.core.GroupKind
import com.mwmods.transfer.core.JavaFileSource
import com.mwmods.transfer.core.SendGroup
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.abs

/**
 * The tabs of the send screen, laid out like the tabs of the Library: one page each, a sideways swipe moves between
 * them. Photos, videos, documents and files are the in-app browsers (they replace the system picker), living inside
 * their tab instead of opening a screen of their own.
 */
internal enum class SendTab(private val ar: String, private val en: String) {
    APPS("تطبيقات", "Apps"),
    IMAGES("صور", "Images"),
    VIDEOS("فيديو", "Videos"),
    AUDIO("موسيقى", "Music"),
    DOCS("مستندات", "Documents"),
    FILES("ملفات", "Files");

    val label: String get() = tr(ar, en)
}

private fun sendTabIcon(tab: SendTab): ImageVector = when (tab) {
    SendTab.APPS -> Icons.Default.Android
    SendTab.IMAGES -> Icons.Default.Image
    SendTab.VIDEOS -> Icons.Default.Movie
    SendTab.AUDIO -> Icons.Default.MusicNote
    SendTab.DOCS -> Icons.Default.Description
    SendTab.FILES -> Icons.Default.Folder
}

/** How many items of each tab are ticked (the badge on the tab). One pass over the ticks. */
private fun sendTabCounts(selection: SendSelection): Map<SendTab, Int> {
    var images = 0
    var videos = 0
    var audio = 0
    var docs = 0
    for (uri in selection.uris) {
        val text = uri.toString()
        when {
            AudioUris.isAudio(text) -> audio++
            text.contains("images", ignoreCase = true) -> images++
            text.contains("video", ignoreCase = true) -> videos++
            DocTypes.isDocument(text) -> docs++
        }
    }
    val pathDocs = selection.paths.count { DocTypes.isDocument(it) }
    val otherUris = (selection.uris.size - images - videos - audio - docs).coerceAtLeast(0)
    return mapOf(
        SendTab.APPS to selection.apps.size,
        SendTab.IMAGES to images,
        SendTab.VIDEOS to videos,
        SendTab.AUDIO to audio,
        SendTab.DOCS to docs + pathDocs,
        SendTab.FILES to (selection.paths.size - pathDocs) + otherUris
    )
}

/** What the user ticked on the send screen. */

internal class SendSelection {
    /** Photos and videos ticked in the in-app gallery (MediaStore content Uris). */
    var uris by mutableStateOf<List<Uri>>(emptyList())
    /** Files and whole folders ticked in the in-app file browser (absolute paths). */
    var paths by mutableStateOf<Set<String>>(emptySet())
    var apps by mutableStateOf<Set<String>>(emptySet())
    /** "package|OBB" or "package|DATA": game files to send along with an app. */
    var extras by mutableStateOf<Set<String>>(emptySet())

    fun clear() {
        uris = emptyList()
        paths = emptySet()
        apps = emptySet()
        extras = emptySet()
    }
}

internal object IconCache {
    private val cache = LruCache<String, ImageBitmap>(80)

    fun peek(pkg: String): ImageBitmap? = cache.get(pkg)

    fun load(context: Context, pkg: String): ImageBitmap? {
        cache.get(pkg)?.let { return it }
        return try {
            val bitmap = context.packageManager.getApplicationIcon(pkg).toBitmap(96, 96).asImageBitmap()
            cache.put(pkg, bitmap)
            bitmap
        } catch (e: Exception) {
            null
        }
    }
}

/**
 * The icon of an app. [embedded] is the icon that came with the offer (base64 PNG): it is what makes the icon show
 * for an app that is not installed on this phone. Without it, the installed app's icon is used; without either, a
 * plain Android icon stands in, so a card never looks empty.
 */
@Composable
internal fun AppIcon(packageName: String, modifier: Modifier = Modifier, embedded: String? = null) {
    val context = LocalContext.current
    val bitmap by produceState<ImageBitmap?>(
        initialValue = AppIcons.peek(embedded) ?: IconCache.peek(packageName), packageName, embedded
    ) {
        if (value == null) {
            value = withContext(Dispatchers.IO) { AppIcons.decode(embedded) ?: IconCache.load(context, packageName) }
        }
    }
    val icon = bitmap
    if (icon != null) {
        Image(bitmap = icon, contentDescription = null, modifier = modifier)
    } else {
        Box(
            modifier.clip(RoundedCornerShape(10.dp)).background(Color(0xFF10B981).copy(alpha = 0.15f)),
            contentAlignment = Alignment.Center
        ) {
            Icon(Icons.Default.Android, contentDescription = null, tint = Color(0xFF10B981), modifier = Modifier.fillMaxSize(0.6f))
        }
    }
}

/** An icon that is already in hand as an image (read from an APK file in the Library). */
@Composable
internal fun EmbeddedAppIcon(embedded: String?, modifier: Modifier = Modifier) {
    AppIcon(packageName = "", modifier = modifier, embedded = embedded)
}

/** Turns the selection into protocol groups. Slow for big folders: call from a background thread. */
internal fun buildSendGroups(context: Context, selection: SendSelection, shownApps: List<InstalledApp>): List<SendGroup> {
    val groups = ArrayList<SendGroup>()
    var nextId = 1

    val fileSources = ArrayList<FileSource>()
    if (selection.uris.isNotEmpty()) fileSources.addAll(UriFileSource.fromUris(context.contentResolver, selection.uris))
    if (selection.paths.isNotEmpty()) {
        fileSources.addAll(PathSources.build(selection.paths, HashSet<String>(fileSources.map { it.relPath })))
    }
    if (fileSources.isNotEmpty()) groups.add(SendGroup(nextId++, GroupKind.FILE, tr("ملفات", "Files"), emptyMap(), fileSources))
    for (app in shownApps.filter { it.packageName in selection.apps }) {
        groups.add(app.toSendGroup(nextId++, context))
        for (area in DataArea.values()) {
            if ("${app.packageName}|${area.name}" in selection.extras) {
                val sources = GameData.sources(context, area, app.packageName)
                if (sources.isNotEmpty()) groups.add(GameData.toSendGroup(nextId++, app, area, sources, context))
            }
        }
    }
    return groups
}

/**
 * For browsers: plain files, and apps that are a single APK (a browser cannot install split APKs).
 * Each file needs a unique, safe download name.
 */
internal fun buildBrowserSources(context: Context, selection: SendSelection, shownApps: List<InstalledApp>): List<FileSource> {
    val sources = ArrayList<FileSource>(UriFileSource.fromUris(context.contentResolver, selection.uris))
    val used = HashSet<String>(sources.map { it.relPath })
    sources.addAll(PathSources.build(selection.paths, used))
    val unsafe = Regex("[\\\\/:*?\"<>|\\u0000-\\u001f]")
    for (app in shownApps.filter { it.packageName in selection.apps && it.apkFiles.size == 1 }) {
        val base = app.label.replace(unsafe, "_").trim().trimStart('.').ifEmpty { app.packageName }.take(150)
        var name = "$base.apk"
        var counter = 1
        while (!used.add(name)) {
            name = "$base (${counter++}).apk"
        }
        sources.add(JavaFileSource(app.apkFiles[0], name))
    }
    return sources
}

/**
 * Everything that must be true before the phone can offer a network: when no Wi-Fi is available the
 * app starts its own hotspot, which needs a permission (and the Location switch on Android 12 and below).
 * Returns the function to call from the "start" button; [onReady] runs once all of that is in place.
 */
@Composable
internal fun rememberStartGate(onReady: () -> Unit): () -> Unit {
    val context = LocalContext.current
    val latest by rememberUpdatedState(onReady)
    var showLocationDialog by remember { mutableStateOf(false) }
    var permissionsGranted by remember { mutableStateOf(false) }
    // Android 17: the local-network permission is asked once per screen and never blocks (a refusal ends in a clear message)
    var askedLocalNetwork by remember { mutableStateOf(false) }

    val permissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { _ ->
        askedLocalNetwork = true
        val hotspotStillMissing = LocalAddress.find() == null && WifiHelper.missingHotspotPermissions(context).isNotEmpty()
        if (hotspotStillMissing) {
            Toast.makeText(context, tr("الإذن مطلوب لتشغيل الشبكة المؤقتة", "Permission is needed to start the temporary network"), Toast.LENGTH_LONG).show()
        } else {
            permissionsGranted = true
        }
    }

    val attempt: () -> Unit = {
        var ready = true
        val noNetwork = LocalAddress.find() == null
        val ask = LinkedHashSet<String>()
        if (noNetwork) ask.addAll(WifiHelper.missingHotspotPermissions(context))
        if (!askedLocalNetwork) ask.addAll(WifiHelper.missingLocalNetworkPermissions(context))
        if (ask.isNotEmpty()) {
            permissionLauncher.launch(ask.toTypedArray())
            ready = false
        } else if (noNetwork && WifiHelper.needsLocationSwitch() && !WifiHelper.isLocationSwitchOn(context)) {
            showLocationDialog = true
            ready = false
        }
        if (ready) latest()
    }
    val latestAttempt by rememberUpdatedState(attempt)

    LaunchedEffect(permissionsGranted) {
        if (permissionsGranted) {
            permissionsGranted = false
            latestAttempt()
        }
    }

    if (showLocationDialog) {
        AlertDialog(
            onDismissRequest = { showLocationDialog = false },
            title = { Text(tr("تشغيل الموقع", "Turn on location")) },
            text = {
                Text(tr("لإنشاء شبكة مؤقتة بين الجهازين يطلب أندرويد تشغيل خدمة الموقع (GPS). التطبيق لا يستخدم موقعك. شغّلها ثم ارجع واضغط من جديد.", "To create a temporary network between the two devices, Android requires Location (GPS) to be on. The app doesn’t use your location. Turn it on, come back and tap again."))
            },
            confirmButton = {
                TextButton(onClick = {
                    showLocationDialog = false
                    context.startActivity(WifiHelper.locationSettingsIntent())
                }) { Text(tr("فتح الإعدادات", "Open settings")) }
            },
            dismissButton = { TextButton(onClick = { showLocationDialog = false }) { Text(tr("إلغاء", "Cancel")) } }
        )
    }
    return attempt
}

/**
 * [selection] can be handed in by the caller so that what was ticked survives the screen being closed for a
 * moment (while sending more files during a transfer, an offer from the other phone takes the screen).
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun PickScreen(
    browser: Boolean,
    onBack: () -> Unit,
    addMode: Boolean = false,
    selection: SendSelection = remember { SendSelection() }
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var includeSystem by remember { mutableStateOf(false) }
    val cachedApps = remember(includeSystem) { AppCatalogCache.get(includeSystem) }
    var apps by remember(includeSystem) { mutableStateOf(cachedApps ?: emptyList()) }
    var loading by remember(includeSystem) { mutableStateOf(cachedApps == null) }
    var starting by remember { mutableStateOf(false) }
    var pendingExtra by remember { mutableStateOf<String?>(null) }
    // The pager keeps the page; the tab is the page that is mostly on screen, so the tab bar follows the finger.
    val tabs = remember { SendTab.values() }
    val pagerState = rememberPagerState(initialPage = 0) { tabs.size }
    val tab = tabs[pagerState.currentPage.coerceIn(0, tabs.size - 1)]
    // the full-screen preview of a photo / video is open: the bars and the swipe between tabs make way for it
    var immersive by remember { mutableStateOf(false) }

    LaunchedEffect(includeSystem) {
        val existing = AppCatalogCache.get(includeSystem)
        if (existing != null) {
            apps = existing
            loading = false
        } else {
            loading = true
            val loaded = withContext(Dispatchers.IO) { AppCatalog(context).list(includeSystem) }
            AppCatalogCache.put(includeSystem, loaded)
            apps = loaded
            loading = false
        }
    }
    val shownApps = if (browser) apps.filter { it.apkFiles.size == 1 } else apps

    // Android 11-12: the user grants one game folder at a time
    val grantLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val key = pendingExtra
        pendingExtra = null
        val uri = result.data?.data
        if (key != null && uri != null) {
            val (pkg, areaName) = key.split('|')
            if (SafAccess.persist(context, DataArea.valueOf(areaName), pkg, uri)) {
                selection.extras = selection.extras + key
            } else {
                Toast.makeText(context, tr("لم يتم اختيار المجلد الصحيح", "The correct folder wasn’t selected"), Toast.LENGTH_LONG).show()
            }
        }
    }

    // Android 13+: OBB is read through the "install unknown apps" permission, one switch in the system settings
    var pendingPermissionExtra by remember { mutableStateOf<String?>(null) }
    val permissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        val key = pendingPermissionExtra
        pendingPermissionExtra = null
        if (key != null) {
            if (InstallerObb.hasPermission(context)) {
                selection.extras = selection.extras + key
            } else {
                Toast.makeText(context, tr("لم يُمنح الإذن، لن تُرسل ملفات OBB", "Permission not granted, OBB files won’t be sent"), Toast.LENGTH_LONG).show()
            }
        }
    }

    fun toggleExtra(app: InstalledApp, area: DataArea) {
        val key = "${app.packageName}|${area.name}"
        when {
            key in selection.extras -> selection.extras = selection.extras - key
            InstallerObb.applies(area) && !InstallerObb.hasPermission(context) -> {
                pendingPermissionExtra = key
                Toast.makeText(
                    context,
                    tr("فعّل «السماح من هذا المصدر» ثم ارجع إلى التطبيق لإرسال OBB", "Enable “Allow from this source”, then return to the app to send OBB"),
                    Toast.LENGTH_LONG
                ).show()
                try {
                    permissionLauncher.launch(InstallerObb.settingsIntent(context))
                } catch (e: Exception) {
                    pendingPermissionExtra = null
                }
            }
            !SafAccess.isSafMode() || SafAccess.grantedTree(context, area, app.packageName) != null ->
                selection.extras = selection.extras + key
            else -> {
                pendingExtra = key
                Toast.makeText(context, tr("اختر مجلد «${app.label}» ثم اضغط «استخدام هذا المجلد»", "Choose the “${app.label}” folder, then tap “Use this folder”"), Toast.LENGTH_LONG).show()
                grantLauncher.launch(SafAccess.grantIntent(area, app.packageName))
            }
        }
    }

    fun startSending() {
        starting = true
        scope.launch {
            if (browser) {
                val sources = withContext(Dispatchers.IO) { buildBrowserSources(context, selection, shownApps) }
                starting = false
                if (sources.isEmpty()) {
                    Toast.makeText(context, tr("تعذّر قراءة العناصر المختارة", "Couldn’t read the selected items"), Toast.LENGTH_SHORT).show()
                } else if (addMode) {
                    // the page is already running: just offer these files too
                    TransferSession.addBrowserFiles(sources)
                    Toast.makeText(context, tr("أُضيفت الملفات وستظهر في صفحة المتصفح", "Files added, they will appear on the browser page"), Toast.LENGTH_SHORT).show()
                    onBack()
                } else {
                    TransferSession.pendingBrowserFiles = sources
                    // the other side can send files back too, not only download (each device is still approved first)
                    TransferSession.pendingBrowserUploads = true
                    startTransfer(context, TransferService.ACTION_BROWSER)
                }
            } else {
                val groups = withContext(Dispatchers.IO) { buildSendGroups(context, selection, shownApps) }
                starting = false
                val wantedExtras = selection.extras.count { it.substringBefore('|') in selection.apps }
                val readExtras = groups.count { it.kind == GroupKind.OBB || it.kind == GroupKind.APP_DATA }
                if (readExtras < wantedExtras) {
                    // typical on Android 13+ right after the permission was given: the system switches over on the
                    // next start of the app
                    Toast.makeText(
                        context,
                        tr("تعذّرت قراءة بعض ملفات OBB أو البيانات. إن منحت الإذن للتو فأغلق التطبيق تماماً وافتحه من جديد", "Couldn’t read some OBB or data files. If you just granted permission, close the app completely and open it again"),
                        Toast.LENGTH_LONG
                    ).show()
                }
                if (groups.isEmpty()) {
                    Toast.makeText(context, tr("تعذّر قراءة العناصر المختارة", "Couldn’t read the selected items"), Toast.LENGTH_SHORT).show()
                } else if (addMode) {
                    // already connected: the batch is queued; it starts now, or right after the transfer in progress
                    val busy = TransferSession.state.value is TransferState.Running
                    TransferSession.sendMore(groups)
                    selection.clear()
                    Toast.makeText(
                        context,
                        if (busy) tr("أُضيفت إلى قائمة الانتظار وستُرسل بعد انتهاء العملية الحالية", "Added to the queue, will be sent after the current transfer") else tr("بانتظار قبول الجهاز الآخر…", "Waiting for the other device to accept…"),
                        Toast.LENGTH_SHORT
                    ).show()
                    onBack()
                } else {
                    TransferSession.pendingSend = groups
                    startTransfer(context, TransferService.ACTION_SEND)
                }
            }
        }
    }

    val gate = rememberStartGate { startSending() }

    val counts = remember(selection.uris, selection.paths, selection.apps) { sendTabCounts(selection) }

    Column(Modifier.fillMaxSize()) {
        if (!immersive) {
            // --- Top Navigation Bar ---
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                androidx.compose.material3.IconButton(onClick = onBack) {
                    androidx.compose.material3.Icon(
                        imageVector = androidx.compose.material.icons.Icons.AutoMirrored.Filled.ArrowBack,
                        contentDescription = tr("رجوع", "Back")
                    )
                }
                Spacer(Modifier.width(4.dp))
                Text(
                    if (addMode) tr("إرسال ملفات إضافية", "Send more files") else if (browser) tr("مشاركة عبر المتصفح", "Share via browser") else tr("اختر ما تريد إرساله", "Choose what to send"),
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold
                )
            }

            // Active transfer status (if adding files during an ongoing transfer)
            if (addMode && !browser) SessionStatusBar()

            Spacer(Modifier.height(4.dp))

            // --- Category tabs, the same as the Library's: they scroll, and the tab bar follows the swipe ---
            ScrollableTabRow(
                selectedTabIndex = tab.ordinal,
                edgePadding = 12.dp,
                containerColor = Color.Transparent,
                contentColor = MaterialTheme.colorScheme.primary
            ) {
                for (t in tabs) {
                    val count = counts[t] ?: 0
                    Tab(
                        selected = t == tab,
                        onClick = { scope.launch { pagerState.animateScrollToPage(t.ordinal) } },
                        text = {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(sendTabIcon(t), contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(6.dp))
                                Text(t.label, fontWeight = if (t == tab) FontWeight.Bold else FontWeight.Normal)
                                if (count > 0) {
                                    Spacer(Modifier.width(4.dp))
                                    Box(
                                        Modifier
                                            .clip(CircleShape)
                                            .background(
                                                if (t == tab) MaterialTheme.colorScheme.primary
                                                else MaterialTheme.colorScheme.surfaceVariant
                                            )
                                            .padding(horizontal = 6.dp, vertical = 2.dp)
                                    ) {
                                        Text(
                                            "$count",
                                            fontSize = 11.sp,
                                            color = if (t == tab) MaterialTheme.colorScheme.onPrimary
                                            else MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                }
                            }
                        }
                    )
                }
            }

            Spacer(Modifier.height(8.dp))
        }

        // One page per tab; a swipe moves between them. The pages stay alive (what is open in an album or a folder is
        // kept when you come back), but only the page that is settled on screen asks for permissions or reads files.
        HorizontalPager(
            state = pagerState,
            modifier = Modifier.weight(1f).fillMaxWidth(),
            userScrollEnabled = !immersive,
            beyondViewportPageCount = tabs.size
        ) { page ->
            val pageTab = tabs[page]
            val pageActive = pagerState.settledPage == page
            Box(
                Modifier
                    .fillMaxSize()
                    .graphicsLayer {
                        // the further a page is from the middle, the fainter it is (as in the Library)
                        val away = abs((pagerState.currentPage - page) + pagerState.currentPageOffsetFraction)
                        alpha = 1f - 0.65f * away.coerceIn(0f, 1f)
                    }
            ) {
                when (pageTab) {
                    SendTab.APPS -> AppsTab(
                        apps = shownApps,
                        loading = loading,
                        selection = selection,
                        includeSystem = includeSystem,
                        browser = browser,
                        onIncludeSystem = { includeSystem = it },
                        onToggleExtra = { app, area -> toggleExtra(app, area) }
                    )
                    SendTab.IMAGES -> MediaPickerScreen(
                        MediaKind.IMAGES, selection, onClose = {},
                        embedded = true, active = pageActive, onImmersive = { immersive = it }
                    )
                    SendTab.VIDEOS -> MediaPickerScreen(
                        MediaKind.VIDEOS, selection, onClose = {},
                        embedded = true, active = pageActive, onImmersive = { immersive = it }
                    )
                    SendTab.AUDIO -> AudioPickerScreen(
                        selection, onClose = {}, embedded = true, active = pageActive
                    )
                    SendTab.DOCS -> FileBrowserScreen(
                        selection, allowFolders = !browser, initialFilter = FileCategoryFilter.DOCUMENTS,
                        onClose = {}, embedded = true, active = pageActive
                    )
                    SendTab.FILES -> FileBrowserScreen(
                        selection, allowFolders = !browser, initialFilter = FileCategoryFilter.ALL,
                        onClose = {}, embedded = true, active = pageActive
                    )
                }
            }
        }

        if (!immersive) {
            // --- Modern Floating Bottom Action Dock ---
            val count = selection.uris.size + selection.paths.size + selection.apps.size
            androidx.compose.material3.Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp),
                color = MaterialTheme.colorScheme.surface,
                tonalElevation = 3.dp,
                shadowElevation = 8.dp
            ) {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            if (count == 0) tr("لم يتم تحديد عناصر", "Nothing selected") else tr("تم تحديد $count عنصر", "$count items selected"),
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                            color = if (count > 0) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        if (count > 0) {
                            androidx.compose.material3.TextButton(
                                onClick = { selection.clear() },
                                modifier = Modifier.height(28.dp)
                            ) {
                                Text(tr("مسح التحديد", "Clear selection"), style = MaterialTheme.typography.labelMedium)
                            }
                        }
                    }

                    Button(
                        onClick = { if (addMode) startSending() else gate() },
                        enabled = count > 0 && !starting,
                        modifier = Modifier.height(50.dp),
                        shape = RoundedCornerShape(16.dp)
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                if (starting) tr("جارٍ التحضير…", "Preparing…")
                                else if (addMode && browser) tr("إضافة ($count)", "Add ($count)")
                                else if (browser) tr("مشاركة ($count)", "Share ($count)")
                                else tr("إرسال الآن ($count)", "Send now ($count)"),
                                fontSize = 15.sp,
                                fontWeight = FontWeight.Bold
                            )
                            Spacer(Modifier.width(8.dp))
                            androidx.compose.material3.Icon(
                                imageVector = androidx.compose.material.icons.Icons.AutoMirrored.Filled.Send,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp)
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun AppsTab(
    apps: List<InstalledApp>,
    loading: Boolean,
    selection: SendSelection,
    includeSystem: Boolean,
    browser: Boolean,
    onIncludeSystem: (Boolean) -> Unit,
    onToggleExtra: (InstalledApp, DataArea) -> Unit
) {
    val context = LocalContext.current
    var searchQuery by remember { mutableStateOf("") }

    val filteredApps = remember(apps, searchQuery) {
        if (searchQuery.isBlank()) apps
        else apps.filter {
            it.label.contains(searchQuery, ignoreCase = true) ||
                it.packageName.contains(searchQuery, ignoreCase = true)
        }
    }

    Column(Modifier.fillMaxSize()) {
        // App search bar
        androidx.compose.material3.OutlinedTextField(
            value = searchQuery,
            onValueChange = { searchQuery = it },
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 4.dp),
            placeholder = { Text(tr("بحث عن تطبيق بالاسم…", "Search apps by name…"), style = MaterialTheme.typography.bodyMedium) },
            leadingIcon = {
                androidx.compose.material3.Icon(
                    imageVector = androidx.compose.material.icons.Icons.Default.Search,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
            },
            trailingIcon = if (searchQuery.isNotEmpty()) {
                {
                    androidx.compose.material3.IconButton(onClick = { searchQuery = "" }) {
                        androidx.compose.material3.Icon(
                            imageVector = androidx.compose.material.icons.Icons.Default.Clear,
                            contentDescription = tr("مسح", "Clear")
                        )
                    }
                }
            } else null,
            singleLine = true,
            shape = RoundedCornerShape(16.dp)
        )

        // System apps toggle
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 4.dp)
        ) {
            Switch(checked = includeSystem, onCheckedChange = onIncludeSystem)
            Spacer(Modifier.width(10.dp))
            Text(tr("إظهار تطبيقات النظام", "Show system apps"), style = MaterialTheme.typography.bodySmall)
            Spacer(Modifier.weight(1f))
            Text(
                tr("${filteredApps.size} تطبيق", "${filteredApps.size} apps"),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }

        if (browser) {
            Box(
                Modifier
                    .fillMaxWidth()
                    .padding(vertical = 4.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f))
                    .padding(8.dp)
            ) {
                Text(
                    tr("التطبيقات المقسّمة (Split APKs) لا تظهر لأن المتصفح لا يستطيع تثبيتها.", "Split APK apps are hidden because the browser can’t install them."),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        if (loading) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
        } else {
            LazyColumn(
                Modifier.fillMaxSize(),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                items(filteredApps, key = { it.packageName }) { app ->
                    val checked = app.packageName in selection.apps
                    androidx.compose.material3.Card(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(16.dp))
                            .clickable {
                                selection.apps =
                                    if (checked) selection.apps - app.packageName else selection.apps + app.packageName
                            },
                        shape = RoundedCornerShape(16.dp),
                        colors = androidx.compose.material3.CardDefaults.cardColors(
                            containerColor = if (checked) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.35f)
                            else MaterialTheme.colorScheme.surface
                        ),
                        border = androidx.compose.foundation.BorderStroke(
                            1.dp,
                            if (checked) MaterialTheme.colorScheme.primary.copy(alpha = 0.5f)
                            else MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
                        )
                    ) {
                        Column(Modifier.fillMaxWidth().padding(12.dp)) {
                            Row(
                                Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                AppIcon(app.packageName, Modifier.size(44.dp))
                                Spacer(Modifier.width(12.dp))
                                Column(Modifier.weight(1f)) {
                                    Text(
                                        app.label,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        fontWeight = FontWeight.Bold,
                                        style = MaterialTheme.typography.bodyLarge
                                    )
                                    Spacer(Modifier.height(2.dp))
                                    Text(
                                        Formatter.formatFileSize(context, app.sizeBytes),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                                Checkbox(checked = checked, onCheckedChange = null)
                            }
                            if (checked && !browser && GameData.supportedAny()) {
                                ExtrasRow(app, selection, onToggleExtra)
                            }
                        }
                    }
                }
            }
        }
    }
}

/** What [GameData.hasContent] answered for one game folder; [hasContent] null = it cannot be known. */
private class ExtraCheck(val hasContent: Boolean?)

/** The answers so far, so that a row drawn again (tick, scroll) starts from the last one and does not jump. */
private val extraChecks = mutableMapOf<String, ExtraCheck>()

/** "+ OBB" / "+ بيانات" for a ticked app, shown only when the folder has something to send. */
@Composable
private fun ExtrasRow(app: InstalledApp, selection: SendSelection, onToggle: (InstalledApp, DataArea) -> Unit) {
    val context = LocalContext.current
    val shown = ArrayList<DataArea>()
    for (area in DataArea.values().filter { GameData.supported(it) }) {
        val id = "${app.packageName}|${area.name}"
        val check = produceState(initialValue = extraChecks[id], app.packageName, area) {
            val answer = withContext(Dispatchers.IO) { ExtraCheck(GameData.hasContent(context, area, app.packageName)) }
            extraChecks[id] = answer
            value = answer
        }.value
        // nothing is drawn before the answer is in: a box that shows and then goes makes the list jump
        if (check != null && check.hasContent != false) shown.add(area)
    }
    if (shown.isEmpty()) return   // and no empty space either, the card keeps its height

    Row(
        Modifier.padding(start = 56.dp, top = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        for (area in shown) {
            val key = "${app.packageName}|${area.name}"
            val selected = key in selection.extras
            Box(
                Modifier
                    .clip(RoundedCornerShape(10.dp))
                    .background(
                        if (selected) MaterialTheme.colorScheme.primary.copy(alpha = 0.2f)
                        else MaterialTheme.colorScheme.surfaceVariant
                    )
                    .clickable { onToggle(app, area) }
                    .padding(horizontal = 10.dp, vertical = 6.dp)
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(
                        checked = selected,
                        onCheckedChange = null,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(
                        "+ ${area.label}",
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
                        color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    }
}
