// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) MWMods

package com.mwmods.transfer.android

import android.Manifest
import android.content.Context
import android.content.Intent
import android.app.Activity
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.core.FastOutLinearInEasing
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.ui.draw.clipToBounds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.CollectionsBookmark
import androidx.compose.material.icons.filled.DarkMode
import androidx.compose.material.icons.filled.Language
import androidx.compose.material.icons.filled.LightMode
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.QrCodeScanner
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import com.mwmods.transfer.core.GroupKind
import com.mwmods.transfer.core.SessionLink

/*
 * UI = this file (activity, navigation, home), SendScreens.kt (choose what to send),
 * ReceiveScreens.kt (connecting, QR, offer, progress, result), LibraryScreen.kt (what was received),
 * ShareApp.kt (give the app itself to someone who does not have it), AboutSheet.kt (developer info, opened from the
 * home header). Strings are hard-coded Arabic
 * for now; move them to strings.xml and restyle freely.
 */

enum class Screen { HOME, PICK, BROWSER, PICK_BROWSER, LIBRARY, SHARE_APP, SETTINGS, DIAGNOSTICS }

private sealed class NavDestination {
    data class ScreenDest(val screen: Screen) : NavDestination()
    data class TransferDest(val stateKind: String) : NavDestination()
    data object IncomingDest : NavDestination()
    data object SendingMoreDest : NavDestination()
}

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        val splashScreen = installSplashScreen()
        super.onCreate(savedInstanceState)
        // files shared from another app (Files, Gallery...). Not on a re-creation (rotation): it was handled already
        if (savedInstanceState == null) IncomingShare.handle(this, intent)
        // Pre-warm app list in background so opening Send screen is instant and flicker-free
        CoroutineScope(Dispatchers.IO).launch {
            try {
                if (AppCatalogCache.get(false) == null) {
                    val apps = AppCatalog(this@MainActivity).list(false)
                    AppCatalogCache.put(false, apps)
                }
            } catch (_: Exception) {}
        }
        // the saved theme is applied to the window before the first frame, so a dark app never flashes white
        applySystemBars(this, ThemePrefs.resolve(ThemePrefs.load(this), ThemePrefs.systemIsDark(this)))
        setContent {
            var mode by remember { mutableStateOf(ThemePrefs.load(this@MainActivity)) }
            val dark = ThemePrefs.resolve(mode, isSystemInDarkTheme())
            // the button flips what is on screen now: from dark to light, or from light to dark
            val control = remember(dark, mode) {
                ThemeControl(
                    isDark = dark,
                    mode = mode,
                    setMode = { chosen ->
                        mode = chosen
                        ThemePrefs.save(this@MainActivity, chosen)
                    }
                ) {
                    mode = if (dark) ThemeMode.LIGHT else ThemeMode.DARK
                    ThemePrefs.save(this@MainActivity, mode)
                }
            }
            AppTheme(dark) {
                CompositionLocalProvider(
                    LocalLayoutDirection provides appDirection,
                    LocalThemeControl provides control
                ) {
                    Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                        Root(onLeave = { finish() })
                    }
                }
            }
        }
        // The assembling-icon intro, only when the app is opened from its icon (shared files open right away).
        // Added after setContent so it lies over the app, in the colour of the theme chosen inside the app.
        if (savedInstanceState == null && intent?.action == Intent.ACTION_MAIN) {
            val dark = ThemePrefs.resolve(ThemePrefs.load(this), ThemePrefs.systemIsDark(this))
            IntroView.show(this, if (dark) DARK_BACKGROUND else LIGHT_BACKGROUND)
        }
    }

    override fun onResume() {
        super.onResume()
        CrashLog.foreground(true)
        // an app may have been installed meanwhile: game data waiting for it moves now
        DataMover.refresh(this)
    }

    override fun onPause() {
        CrashLog.foreground(false)
        super.onPause()
    }

    /** launchMode=singleTask: a share that arrives while the app is already open comes here. */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        IncomingShare.handle(this, intent)
    }

    override fun onDestroy() {
        // closed for good (not a rotation): the share permission of those Uris ends with the activity, so drop them
        if (isFinishing) IncomingShare.clear()
        super.onDestroy()
    }
}

@Composable
private fun AppTheme(dark: Boolean, content: @Composable () -> Unit) {
    val colors = if (dark) {
        darkColorScheme(
            primary = Color(0xFF38BDF8),
            onPrimary = Color(0xFF0B132B),
            primaryContainer = Color(0xFF1E293B),
            onPrimaryContainer = Color(0xFFBAE6FD),
            secondary = Color(0xFF34D399),
            onSecondary = Color(0xFF064E3B),
            secondaryContainer = Color(0xFF132E27),
            onSecondaryContainer = Color(0xFFA7F3D0),
            tertiary = Color(0xFFA78BFA),
            onTertiary = Color(0xFF2E1065),
            tertiaryContainer = Color(0xFF2D1E4A),
            onTertiaryContainer = Color(0xFFDDD6FE),
            background = Color(DARK_BACKGROUND),
            onBackground = Color(0xFFF1F5F9),
            surface = Color(0xFF162032),
            onSurface = Color(0xFFF8FAFC),
            surfaceVariant = Color(0xFF1E293B),
            onSurfaceVariant = Color(0xFF94A3B8),
            outline = Color(0xFF334155),
            outlineVariant = Color(0xFF1E293B)
        )
    } else {
        lightColorScheme(
            primary = Color(0xFF0284C7),
            onPrimary = Color.White,
            primaryContainer = Color(0xFFE0F2FE),
            onPrimaryContainer = Color(0xFF0369A1),
            secondary = Color(0xFF059669),
            onSecondary = Color.White,
            secondaryContainer = Color(0xFFD1FAE5),
            onSecondaryContainer = Color(0xFF047857),
            tertiary = Color(0xFF7C3AED),
            onTertiary = Color.White,
            tertiaryContainer = Color(0xFFEDE9FE),
            onTertiaryContainer = Color(0xFF5B21B6),
            background = Color(LIGHT_BACKGROUND),
            onBackground = Color(0xFF0F172A),
            surface = Color.White,
            onSurface = Color(0xFF0F172A),
            surfaceVariant = Color(0xFFF1F5F9),
            onSurfaceVariant = Color(0xFF475569),
            outline = Color(0xFFCBD5E1),
            outlineVariant = Color(0xFFE2E8F0)
        )
    }
    val activity = LocalContext.current as? Activity
    SideEffect {
        if (activity != null) applySystemBars(activity, dark)
    }
    MaterialTheme(colorScheme = colors, content = content)
}

@Composable
private fun Root(onLeave: () -> Unit) {
    val state by TransferSession.state.collectAsState()
    val incoming by IncomingShare.pending.collectAsState()
    var screen by remember { mutableStateOf(Screen.HOME) }
    val backHome: () -> Unit = {
        screen = Screen.HOME
        TransferSession.reset()
    }
    var sendingMore by remember { mutableStateOf(false) }
    val moreSelection = remember { SendSelection() }
    val connected = state is TransferState.Running ||
        state is TransferState.Interrupted ||
        state is TransferState.Finished ||
        state is TransferState.ChooseWhatToReceive
    LaunchedEffect(connected) {
        if (!connected) {
            sendingMore = false
            moreSelection.clear()
        }
    }
    BackHandler(enabled = sendingMore) { sendingMore = false }

    BackHandler(enabled = state is TransferState.Idle && screen != Screen.HOME) {
        screen = when (screen) {
            Screen.PICK_BROWSER -> Screen.BROWSER
            Screen.DIAGNOSTICS -> Screen.SETTINGS
            else -> Screen.HOME
        }
    }
    LaunchedEffect(state) {
        if (state !is TransferState.Idle) IncomingShare.clear()
    }
    BackHandler(enabled = incoming.isNotEmpty() && state is TransferState.Idle) {
        IncomingShare.clear()
        onLeave()
    }
    RequestBasicPermissions()

    val current = state
    val currentDestination = remember(sendingMore, current, incoming.isNotEmpty(), screen) {
        when {
            sendingMore && (current is TransferState.Running || current is TransferState.Finished) ->
                NavDestination.SendingMoreDest
            current !is TransferState.Idle ->
                NavDestination.TransferDest(current::class.java.simpleName)
            incoming.isNotEmpty() ->
                NavDestination.IncomingDest
            else ->
                NavDestination.ScreenDest(screen)
        }
    }

    Box(
        Modifier
            .fillMaxSize(),
        contentAlignment = Alignment.TopCenter
    ) {
        Box(
            Modifier
                .fillMaxSize()
                .widthIn(max = 680.dp)
                .padding(horizontal = 16.dp, vertical = 12.dp)
        ) {
            AnimatedContent(
                targetState = currentDestination,
                modifier = Modifier
                    .fillMaxSize()
                    .clipToBounds(),
                transitionSpec = {
                    val target = targetState
                    val isBack = (target is NavDestination.ScreenDest && target.screen == Screen.HOME)
                    val dir = if (isBack) -1 else 1
                    (fadeIn(animationSpec = tween(220, easing = LinearOutSlowInEasing)) +
                        slideInHorizontally(animationSpec = tween(220, easing = LinearOutSlowInEasing)) { dir * it / 8 })
                        .togetherWith(
                            fadeOut(animationSpec = tween(160, easing = FastOutLinearInEasing)) +
                                slideOutHorizontally(animationSpec = tween(160, easing = FastOutLinearInEasing)) { -dir * it / 10 }
                        )
                        .using(SizeTransform(clip = false))
                },
                label = "screen_transition"
            ) { destination ->
                when (destination) {
                    is NavDestination.SendingMoreDest -> {
                        PickScreen(
                            browser = false,
                            onBack = { sendingMore = false },
                            addMode = true,
                            selection = moreSelection
                        )
                    }
                    is NavDestination.IncomingDest -> {
                        ShareChoiceScreen(
                            shared = incoming,
                            onCancel = {
                                IncomingShare.clear()
                                onLeave()
                            }
                        )
                    }
                    is NavDestination.ScreenDest -> {
                        when (destination.screen) {
                            Screen.HOME -> HomeScreen(
                                onSend = { screen = Screen.PICK },
                                onBrowser = { screen = Screen.BROWSER },
                                onLibrary = { screen = Screen.LIBRARY },
                                onShareApp = { screen = Screen.SHARE_APP },
                                onSettings = { screen = Screen.SETTINGS },
                                onDiagnostics = { screen = Screen.DIAGNOSTICS }
                            )
                            Screen.PICK -> PickScreen(browser = false, onBack = { screen = Screen.HOME })
                            Screen.BROWSER -> BrowserHomeScreen(
                                onBack = { screen = Screen.HOME },
                                onShare = { screen = Screen.PICK_BROWSER },
                                onShareApp = { screen = Screen.SHARE_APP }
                            )
                            Screen.PICK_BROWSER -> PickScreen(browser = true, onBack = { screen = Screen.BROWSER })
                            Screen.LIBRARY -> LibraryScreen(onBack = { screen = Screen.HOME })
                            Screen.SHARE_APP -> ShareAppScreen(onBack = { screen = Screen.HOME })
                            Screen.SETTINGS -> SettingsScreen(
                                onBack = { screen = Screen.HOME },
                                onDiagnostics = { screen = Screen.DIAGNOSTICS }
                            )
                            Screen.DIAGNOSTICS -> DiagnosticsScreen(onBack = { screen = Screen.SETTINGS })
                        }
                    }
                    is NavDestination.TransferDest -> {
                        when (val s = current) {
                            is TransferState.Preparing -> PreparingScreen(s)
                            is TransferState.WaitingForReceiver -> WaitingScreen(s.link)
                            is TransferState.ChooseWhatToReceive -> ChooseScreen(s.offers, s.note)
                            is TransferState.BrowserSharing -> BrowserSharingScreen(s)
                            is TransferState.Running -> RunningScreen(s, onSendMore = { sendingMore = true })
                            is TransferState.Interrupted -> InterruptedScreen(s)
                            is TransferState.Finished ->
                                FinishedScreen(
                                    s,
                                    onDone = backHome,
                                    onSendMore = { sendingMore = true },
                                    onLibrary = {
                                        TransferSession.reset()
                                        screen = Screen.LIBRARY
                                    }
                                )
                            is TransferState.Failed -> FailedScreen(s, onBack = backHome)
                            TransferState.Idle -> Unit
                        }
                    }
                }
            }
        }
    }
}

// ---------------------------------------------------------------------- shared helpers

internal fun startTransfer(context: Context, action: String) {
    val intent = Intent(context, TransferService::class.java).setAction(action)
    ContextCompat.startForegroundService(context, intent)
}

internal fun cancelTransfer(context: Context) {
    context.startService(Intent(context, TransferService::class.java).setAction(TransferService.ACTION_CANCEL))
}

internal fun kindEmoji(kind: GroupKind): String = when (kind) {
    GroupKind.FILE -> "📄"
    GroupKind.APP -> "📱"
    GroupKind.APP_DATA -> "🗂️"
    GroupKind.OBB -> "🎮"
}

internal fun kindLabel(kind: GroupKind): String = when (kind) {
    GroupKind.FILE -> tr("ملفات", "Files")
    GroupKind.APP -> tr("تطبيق", "App")
    GroupKind.APP_DATA -> tr("بيانات تطبيق", "App data")
    GroupKind.OBB -> "OBB"
}

@Composable
private fun RequestBasicPermissions() {
    val context = LocalContext.current
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { }
    LaunchedEffect(Unit) {
        val wanted = ArrayList<String>()
        if (Build.VERSION.SDK_INT <= 29) wanted.add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        if (Build.VERSION.SDK_INT >= 33) wanted.add("android.permission.POST_NOTIFICATIONS")
        wanted.addAll(WifiHelper.localNetworkPermissions())   // Android 17+: without it every socket to the other phone fails
        val missing = wanted.filter {
            ContextCompat.checkSelfPermission(context, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) launcher.launch(missing.toTypedArray())
    }
}

/** A modern elevated rounded card-button used for primary action flows. */
@Composable
internal fun BigAction(
    emoji: String = "",
    imageVector: ImageVector? = null,
    title: String,
    subtitle: String,
    background: Color,
    content: Color,
    onClick: () -> Unit
) {
    androidx.compose.material3.Card(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(24.dp))
            .clickable(onClick = onClick),
        shape = RoundedCornerShape(24.dp),
        colors = androidx.compose.material3.CardDefaults.cardColors(containerColor = background),
        elevation = androidx.compose.material3.CardDefaults.cardElevation(defaultElevation = 3.dp, pressedElevation = 6.dp)
    ) {
        Row(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp, vertical = 20.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                Modifier
                    .size(54.dp)
                    .clip(CircleShape)
                    .background(content.copy(alpha = 0.16f)),
                contentAlignment = Alignment.Center
            ) {
                if (imageVector != null) {
                    androidx.compose.material3.Icon(
                        imageVector = imageVector,
                        contentDescription = null,
                        tint = content,
                        modifier = Modifier.size(28.dp)
                    )
                } else {
                    Text(emoji, fontSize = 28.sp)
                }
            }
            Spacer(Modifier.width(16.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    title,
                    color = content,
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold
                )
                Spacer(Modifier.height(3.dp))
                Text(
                    subtitle,
                    color = content.copy(alpha = 0.88f),
                    style = MaterialTheme.typography.bodyMedium
                )
            }
            Box(
                Modifier
                    .size(36.dp)
                    .clip(CircleShape)
                    .background(content.copy(alpha = 0.14f)),
                contentAlignment = Alignment.Center
            ) {
                androidx.compose.material3.Icon(
                    imageVector = androidx.compose.material.icons.Icons.AutoMirrored.Filled.ArrowForward,
                    contentDescription = null,
                    tint = content,
                    modifier = Modifier.size(18.dp)
                )
            }
        }
    }
}

/** A sleek half-width card-button for secondary quick actions. */
@Composable
internal fun SmallAction(
    emoji: String = "",
    imageVector: ImageVector? = null,
    title: String,
    subtitle: String,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    androidx.compose.material3.Card(
        modifier = modifier
            .clip(RoundedCornerShape(20.dp))
            .clickable(onClick = onClick),
        shape = RoundedCornerShape(20.dp),
        colors = androidx.compose.material3.CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = androidx.compose.foundation.BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.7f)),
        elevation = androidx.compose.material3.CardDefaults.cardElevation(defaultElevation = 1.dp, pressedElevation = 4.dp)
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 18.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Box(
                Modifier
                    .size(48.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.1f)),
                contentAlignment = Alignment.Center
            ) {
                if (imageVector != null) {
                    androidx.compose.material3.Icon(
                        imageVector = imageVector,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(26.dp)
                    )
                } else {
                    Text(emoji, fontSize = 24.sp)
                }
            }
            Spacer(Modifier.height(10.dp))
            Text(
                title,
                color = MaterialTheme.colorScheme.onSurface,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                textAlign = TextAlign.Center
            )
            Spacer(Modifier.height(2.dp))
            Text(
                subtitle,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall,
                textAlign = TextAlign.Center
            )
        }
    }
}

// ---------------------------------------------------------------------- home

@Composable
internal fun HomeScreen(
    onSend: () -> Unit,
    onBrowser: () -> Unit,
    onLibrary: () -> Unit,
    onShareApp: () -> Unit,
    onSettings: () -> Unit,
    onDiagnostics: () -> Unit
) {
    val context = LocalContext.current
    var pendingLink by remember { mutableStateOf<SessionLink?>(null) }
    var showAbout by rememberSaveable { mutableStateOf(false) }
    // the app ended abruptly last time: a card says so, with the way to see why
    var showCrashNote by remember { mutableStateOf(CrashLog.hasUnseen(context)) }

    fun startReceiveNow(link: SessionLink) {
        TransferSession.pendingReceive = link
        startTransfer(context, TransferService.ACTION_RECEIVE)
    }

    // Android 17: without the local-network permission the connection to the sender fails with EACCES,
    // so it is asked for before the receive starts; the receive goes on whatever the answer is
    var receiveAfterPermission by remember { mutableStateOf<SessionLink?>(null) }
    val localNetworkLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        receiveAfterPermission?.let { startReceiveNow(it) }
        receiveAfterPermission = null
    }

    fun beginReceive(link: SessionLink) {
        val missing = WifiHelper.missingLocalNetworkPermissions(context)
        if (missing.isEmpty()) {
            startReceiveNow(link)
        } else {
            receiveAfterPermission = link
            localNetworkLauncher.launch(missing.toTypedArray())
        }
    }

    val wifiPanel = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        pendingLink?.let { beginReceive(it) }
        pendingLink = null
    }

    val scanner = rememberLauncherForActivityResult(ScanContract()) { result ->
        val text = result.contents
        if (text != null) {
            val link = SessionLink.parse(text)
            when {
                link == null ->
                    Toast.makeText(context, tr("هذا ليس رمز اتصال صالحاً", "This is not a valid connection code"), Toast.LENGTH_SHORT).show()
                link.wifi != null && !WifiHelper.isWifiOn(context) && !WifiHelper.enableSilentlyIfAllowed(context) -> {
                    pendingLink = link
                    wifiPanel.launch(WifiHelper.wifiPanelIntent())
                }
                else -> beginReceive(link)
            }
        }
    }

    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(top = 16.dp, bottom = 24.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        // --- Top Bar Header with App Identity and Theme Toggle ---
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    Modifier
                        .size(46.dp)
                        .clip(RoundedCornerShape(14.dp))
                        .background(
                            androidx.compose.ui.graphics.Brush.linearGradient(
                                listOf(Color(0xFF0284C7), Color(0xFF2563EB))
                            )
                        ),
                    contentAlignment = Alignment.Center
                ) {
                    Text("⚡", fontSize = 22.sp)
                }
                Spacer(Modifier.width(12.dp))
                Column {
                    Text(
                        tr("نقل سريع", "Transfer"),
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onBackground
                    )
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(
                            Modifier
                                .size(7.dp)
                                .clip(CircleShape)
                                .background(Color(0xFF10B981))
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(
                            tr("مباشر بدون إنترنت", "Direct, no internet"),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                }
            }

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                SettingsButton(onClick = onSettings)
                AboutButton(onClick = { showAbout = true })
                ThemeToggleButton()
            }
        }

        if (showAbout) AboutSheet(onDismiss = { showAbout = false })

        Spacer(Modifier.height(24.dp))

        if (showCrashNote) {
            CrashBanner(
                onOpen = onDiagnostics,
                onDismiss = {
                    CrashLog.markSeen(context)
                    showCrashNote = false
                }
            )
            Spacer(Modifier.height(12.dp))
        }

        // --- Pending Game/OBB Data Banner ---
        PendingDataPanel(Modifier.padding(bottom = 12.dp))

        // --- Hero Primary Action 1: Send (إرسال) ---
        androidx.compose.material3.Card(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(26.dp))
                .clickable(onClick = onSend),
            shape = RoundedCornerShape(26.dp),
            colors = androidx.compose.material3.CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.primary
            ),
            elevation = androidx.compose.material3.CardDefaults.cardElevation(defaultElevation = 4.dp, pressedElevation = 8.dp)
        ) {
            Box(
                Modifier
                    .fillMaxWidth()
                    .background(
                        androidx.compose.ui.graphics.Brush.horizontalGradient(
                            listOf(Color(0xFF0284C7), Color(0xFF2563EB))
                        )
                    )
                    .padding(horizontal = 22.dp, vertical = 22.dp)
            ) {
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(
                        Modifier
                            .size(58.dp)
                            .clip(CircleShape)
                            .background(Color.White.copy(alpha = 0.2f)),
                        contentAlignment = Alignment.Center
                    ) {
                        androidx.compose.material3.Icon(
                            imageVector = androidx.compose.material.icons.Icons.AutoMirrored.Filled.Send,
                            contentDescription = null,
                            tint = Color.White,
                            modifier = Modifier.size(30.dp)
                        )
                    }
                    Spacer(Modifier.width(18.dp))
                    Column(Modifier.weight(1f)) {
                        Text(
                            tr("إرسال ملفات", "Send files"),
                            color = Color.White,
                            style = MaterialTheme.typography.headlineSmall,
                            fontWeight = FontWeight.Bold
                        )
                        Spacer(Modifier.height(4.dp))
                        Text(
                            tr("تطبيقات، ألعاب مع OBB، صور ومجلدات", "Apps, games with OBB, photos and folders"),
                            color = Color.White.copy(alpha = 0.9f),
                            style = MaterialTheme.typography.bodyMedium
                        )
                    }
                    Box(
                        Modifier
                            .clip(RoundedCornerShape(12.dp))
                            .background(Color.White.copy(alpha = 0.25f))
                            .padding(horizontal = 12.dp, vertical = 6.dp)
                    ) {
                        Text(
                            tr("إرسال 🚀", "Send 🚀"),
                            color = Color.White,
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }
            }
        }

        Spacer(Modifier.height(14.dp))

        // --- Hero Primary Action 2: Receive (استلام) ---
        androidx.compose.material3.Card(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(26.dp))
                .clickable {
                    scanner.launch(
                        ScanOptions()
                            .setDesiredBarcodeFormats(listOf("QR_CODE"))
                            .setPrompt(tr("وجّه الكاميرا نحو الرمز المعروض على جهاز المرسل", "Point the camera at the code on the sender's phone"))
                            .setBeepEnabled(false)
                    )
                },
            shape = RoundedCornerShape(26.dp),
            colors = androidx.compose.material3.CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.secondary
            ),
            elevation = androidx.compose.material3.CardDefaults.cardElevation(defaultElevation = 4.dp, pressedElevation = 8.dp)
        ) {
            Box(
                Modifier
                    .fillMaxWidth()
                    .background(
                        androidx.compose.ui.graphics.Brush.horizontalGradient(
                            listOf(Color(0xFF059669), Color(0xFF10B981))
                        )
                    )
                    .padding(horizontal = 22.dp, vertical = 22.dp)
            ) {
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(
                        Modifier
                            .size(58.dp)
                            .clip(CircleShape)
                            .background(Color.White.copy(alpha = 0.2f)),
                        contentAlignment = Alignment.Center
                    ) {
                        androidx.compose.material3.Icon(
                            imageVector = androidx.compose.material.icons.Icons.Default.QrCodeScanner,
                            contentDescription = null,
                            tint = Color.White,
                            modifier = Modifier.size(30.dp)
                        )
                    }
                    Spacer(Modifier.width(18.dp))
                    Column(Modifier.weight(1f)) {
                        Text(
                            tr("استلام ملفات", "Receive files"),
                            color = Color.White,
                            style = MaterialTheme.typography.headlineSmall,
                            fontWeight = FontWeight.Bold
                        )
                        Spacer(Modifier.height(4.dp))
                        Text(
                            tr("امسح رمز QR للاتصال الفوري والتلقائي", "Scan the QR code to connect instantly"),
                            color = Color.White.copy(alpha = 0.9f),
                            style = MaterialTheme.typography.bodyMedium
                        )
                    }
                    Box(
                        Modifier
                            .clip(RoundedCornerShape(12.dp))
                            .background(Color.White.copy(alpha = 0.25f))
                            .padding(horizontal = 12.dp, vertical = 6.dp)
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            androidx.compose.material3.Icon(
                                imageVector = androidx.compose.material.icons.Icons.Default.QrCodeScanner,
                                contentDescription = null,
                                tint = Color.White,
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(Modifier.width(6.dp))
                            Text(
                                tr("مسح QR", "Scan QR"),
                                color = Color.White,
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }
                }
            }
        }

        Spacer(Modifier.height(16.dp))

        // --- Secondary Quick Actions Row ---
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            SmallAction(
                imageVector = androidx.compose.material.icons.Icons.Default.CollectionsBookmark,
                title = tr("المكتبة", "Library"),
                subtitle = tr("الملفات المستلمة", "Received files"),
                modifier = Modifier.weight(1f),
                onClick = onLibrary
            )
            SmallAction(
                imageVector = androidx.compose.material.icons.Icons.Default.Share,
                title = tr("مشاركة التطبيق", "Share the app"),
                subtitle = tr("متصفح أو بلوتوث", "Browser or Bluetooth"),
                modifier = Modifier.weight(1f),
                onClick = onShareApp
            )
        }

        Spacer(Modifier.height(16.dp))

        // --- Web Browser Transfer Banner ---
        androidx.compose.material3.Card(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(20.dp))
                .clickable(onClick = onBrowser),
            shape = RoundedCornerShape(20.dp),
            colors = androidx.compose.material3.CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.surface
            ),
            border = androidx.compose.foundation.BorderStroke(
                1.dp,
                MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.8f)
            ),
            elevation = androidx.compose.material3.CardDefaults.cardElevation(defaultElevation = 1.dp)
        ) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 18.dp, vertical = 16.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    Modifier
                        .size(46.dp)
                        .clip(CircleShape)
                        .background(Color(0xFF7C3AED).copy(alpha = 0.12f)),
                    contentAlignment = Alignment.Center
                ) {
                    androidx.compose.material3.Icon(
                        imageVector = androidx.compose.material.icons.Icons.Default.Language,
                        contentDescription = null,
                        tint = Color(0xFF8B5CF6),
                        modifier = Modifier.size(24.dp)
                    )
                }
                Spacer(Modifier.width(14.dp))
                Column(Modifier.weight(1f)) {
                    Text(
                        tr("مشاركة عبر متصفح الويب", "Share through a web browser"),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Spacer(Modifier.height(2.dp))
                    Text(
                        tr("الطرف الآخر ليس لديه التطبيق؟ شارك الملفات معه فوراً", "They do not have the app? Share files with them right away"),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                androidx.compose.material3.Icon(
                    imageVector = androidx.compose.material.icons.Icons.AutoMirrored.Filled.ArrowForward,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(18.dp)
                )
            }
        }

        Spacer(Modifier.height(24.dp))

        // --- Trust & Privacy Footer ---
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center
        ) {
            androidx.compose.material3.Icon(
                imageVector = androidx.compose.material.icons.Icons.Default.Lock,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                modifier = Modifier.size(14.dp)
            )
            Spacer(Modifier.width(6.dp))
            Text(
                tr("اتصال مشفّر مباشر • بدون قيود حجم • خصوصية تامة", "Encrypted direct link • No size limit • Private"),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f)
            )
        }
    }
}

/** The sleek theme switch button: changes between dark and light themes smoothly. */
@Composable
internal fun ThemeToggleButton(modifier: Modifier = Modifier) {
    val theme = LocalThemeControl.current
    val label = if (theme.isDark) tr("الوضع الفاتح", "Light mode") else tr("الوضع الداكن", "Dark mode")
    androidx.compose.material3.Surface(
        modifier = modifier
            .size(42.dp)
            .clip(CircleShape)
            .clickable(onClick = theme.toggle)
            .semantics { contentDescription = label },
        shape = CircleShape,
        color = MaterialTheme.colorScheme.surfaceVariant,
        tonalElevation = 2.dp
    ) {
        Box(contentAlignment = Alignment.Center) {
            if (theme.isDark) {
                androidx.compose.material3.Icon(
                    imageVector = androidx.compose.material.icons.Icons.Default.LightMode,
                    contentDescription = label,
                    tint = Color(0xFFFBBF24),
                    modifier = Modifier.size(20.dp)
                )
            } else {
                androidx.compose.material3.Icon(
                    imageVector = androidx.compose.material.icons.Icons.Default.DarkMode,
                    contentDescription = label,
                    tint = Color(0xFF3B82F6),
                    modifier = Modifier.size(20.dp)
                )
            }
        }
    }
}
