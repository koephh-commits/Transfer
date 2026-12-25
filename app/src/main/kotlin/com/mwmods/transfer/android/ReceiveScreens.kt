// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) MWMods

package com.mwmods.transfer.android

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.text.format.Formatter
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.CollectionsBookmark
import androidx.compose.material.icons.filled.FileDownload
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material.icons.filled.Wifi
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.mwmods.transfer.core.BatchItem
import com.mwmods.transfer.core.BatchPlan
import com.mwmods.transfer.core.DataAccessPolicy
import com.mwmods.transfer.core.GroupKind
import com.mwmods.transfer.core.GroupOffer
import com.mwmods.transfer.core.Meta
import com.mwmods.transfer.core.ReceiveCategory
import com.mwmods.transfer.core.SessionLink
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

// ---------------------------------------------------------------------- connecting

@Composable
internal fun PreparingScreen(s: TransferState.Preparing) {
    val context = LocalContext.current
    val transition = rememberInfiniteTransition(label = "radar")
    val pulse1 by transition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween<Float>(durationMillis = 2000, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "pulse1"
    )
    val pulse2 by transition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween<Float>(durationMillis = 2000, delayMillis = 1000, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "pulse2"
    )
    val primaryColor = MaterialTheme.colorScheme.primary

    Column(
        Modifier
            .fillMaxSize()
            .padding(24.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        // Radar Pulse Visual
        Box(
            modifier = Modifier.size(160.dp),
            contentAlignment = Alignment.Center
        ) {
            androidx.compose.foundation.Canvas(modifier = Modifier.fillMaxSize()) {
                val center = this.center
                val maxRadius = size.minDimension / 2f
                // Wave 1
                drawCircle(
                    color = primaryColor.copy(alpha = (1f - pulse1).coerceIn(0f, 0.4f)),
                    radius = maxRadius * pulse1,
                    center = center
                )
                // Wave 2
                drawCircle(
                    color = primaryColor.copy(alpha = (1f - pulse2).coerceIn(0f, 0.4f)),
                    radius = maxRadius * pulse2,
                    center = center
                )
            }
            Box(
                Modifier
                    .size(76.dp)
                    .clip(androidx.compose.foundation.shape.CircleShape)
                    .background(
                        androidx.compose.ui.graphics.Brush.linearGradient(
                            listOf(MaterialTheme.colorScheme.primary, MaterialTheme.colorScheme.secondary)
                        )
                    ),
                contentAlignment = Alignment.Center
            ) {
                androidx.compose.material3.Icon(
                    imageVector = androidx.compose.material.icons.Icons.Default.Wifi,
                    contentDescription = null,
                    tint = Color.White,
                    modifier = Modifier.size(38.dp)
                )
            }
        }

        Spacer(Modifier.height(28.dp))

        androidx.compose.material3.Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(20.dp),
            colors = androidx.compose.material3.CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.surface
            ),
            border = androidx.compose.foundation.BorderStroke(
                1.dp,
                MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.7f)
            )
        ) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .padding(20.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text(
                    s.message,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    textAlign = TextAlign.Center,
                    color = MaterialTheme.colorScheme.onSurface
                )
                if (s.tip != null) {
                    Spacer(Modifier.height(8.dp))
                    Text(
                        s.tip,
                        style = MaterialTheme.typography.bodyMedium,
                        textAlign = TextAlign.Center,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }

        Spacer(Modifier.height(32.dp))
        OutlinedButton(
            onClick = { cancelTransfer(context) },
            modifier = Modifier.fillMaxWidth().height(50.dp),
            shape = RoundedCornerShape(16.dp)
        ) {
            Text(tr("إلغاء العملية", "Cancel transfer"), style = MaterialTheme.typography.titleSmall)
        }
    }
}

@Composable
internal fun WaitingScreen(link: SessionLink) {
    val context = LocalContext.current
    val qr = remember(link) { QrCodes.render(link.toUri()).asImageBitmap() }

    Column(
        Modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        // Status header
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .clip(RoundedCornerShape(16.dp))
                .background(MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.7f))
                .padding(horizontal = 16.dp, vertical = 8.dp)
        ) {
            Box(
                Modifier
                    .size(8.dp)
                    .clip(androidx.compose.foundation.shape.CircleShape)
                    .background(MaterialTheme.colorScheme.primary)
            )
            Spacer(Modifier.width(8.dp))
            Text(
                tr("جاهز للإرسال • امسح الرمز للاتصال", "Ready to send • Scan the code to connect"),
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onPrimaryContainer
            )
        }
        AutoReceiveNote()

        Spacer(Modifier.height(16.dp))

        // Framed QR Card
        androidx.compose.material3.Card(
            shape = RoundedCornerShape(24.dp),
            colors = androidx.compose.material3.CardDefaults.cardColors(containerColor = Color.White),
            elevation = androidx.compose.material3.CardDefaults.cardElevation(defaultElevation = 6.dp),
            border = androidx.compose.foundation.BorderStroke(2.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.3f))
        ) {
            Box(Modifier.padding(14.dp), contentAlignment = Alignment.Center) {
                Image(
                    bitmap = qr,
                    contentDescription = "QR Code",
                    modifier = Modifier.size(230.dp)
                )
            }
        }

        Spacer(Modifier.height(16.dp))

        // Steps instructions card
        androidx.compose.material3.Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(18.dp),
            colors = androidx.compose.material3.CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.surface
            ),
            border = androidx.compose.foundation.BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f))
        ) {
            Column(Modifier.padding(16.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        Modifier
                            .size(24.dp)
                            .clip(androidx.compose.foundation.shape.CircleShape)
                            .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.15f)),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(tr("١", "1"), fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary, fontSize = 13.sp)
                    }
                    Spacer(Modifier.width(10.dp))
                    Text(tr("على الهاتف الآخر، افتح التطبيق", "On the other phone, open the app"), style = MaterialTheme.typography.bodyMedium)
                }
                Spacer(Modifier.height(8.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        Modifier
                            .size(24.dp)
                            .clip(androidx.compose.foundation.shape.CircleShape)
                            .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.15f)),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(tr("٢", "2"), fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary, fontSize = 13.sp)
                    }
                    Spacer(Modifier.width(10.dp))
                    Text(tr("اضغط على زر «استلام ملفات»", "Tap “Receive files”"), style = MaterialTheme.typography.bodyMedium)
                }
                Spacer(Modifier.height(8.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        Modifier
                            .size(24.dp)
                            .clip(androidx.compose.foundation.shape.CircleShape)
                            .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.15f)),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(tr("٣", "3"), fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary, fontSize = 13.sp)
                    }
                    Spacer(Modifier.width(10.dp))
                    Text(tr("وجّه الكاميرا نحو الرمز للاتصال والبدء فوراً", "Point the camera at the code to connect and start right away"), style = MaterialTheme.typography.bodyMedium)
                }

                val wifi = link.wifi
                if (wifi != null) {
                    Spacer(Modifier.height(12.dp))
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f))
                            .padding(10.dp)
                    ) {
                        Text(
                            tr("شبكة مؤقتة «${wifi.ssid}» — سيتصل بها الجهاز تلقائياً", "Temporary network “${wifi.ssid}” — the device will join it automatically"),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            textAlign = TextAlign.Center,
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                }
            }
        }

        Spacer(Modifier.height(16.dp))

        OutlinedButton(
            onClick = { cancelTransfer(context) },
            modifier = Modifier.fillMaxWidth().height(48.dp),
            shape = RoundedCornerShape(14.dp)
        ) {
            Text(tr("إلغاء", "Cancel"))
        }
    }
}

// ---------------------------------------------------------------------- what to receive

private fun isDataKind(kind: GroupKind) = kind == GroupKind.APP_DATA || kind == GroupKind.OBB

private fun isInstalled(context: Context, pkg: String): Boolean = try {
    context.packageManager.getPackageInfo(pkg, 0)
    true
} catch (e: PackageManager.NameNotFoundException) {
    false
}

private fun needsGrant(context: Context, offer: GroupOffer): Boolean {
    if (!SafAccess.isSafMode() || !isDataKind(offer.kind)) return false
    val area = DataArea.of(offer.kind) ?: return false
    val pkg = offer.meta[Meta.PACKAGE].orEmpty()
    // an app that is not installed has no folder to grant yet: its data waits and moves after the install
    if (!isInstalled(context, pkg)) return false
    return SafAccess.grantedTree(context, area, pkg) == null
}

/** Android 13+: OBB is written through the "install unknown apps" permission, and it is not allowed yet. */
private fun needsInstallPermission(context: Context, offer: GroupOffer): Boolean {
    val area = DataArea.of(offer.kind) ?: return false
    return InstallerObb.applies(area) && !InstallerObb.hasPermission(context)
}

/**
 * Before the transfer starts, asks for what the ticked game-data groups need:
 *  Android 13+  : the "install unknown apps" switch, once for all OBB groups
 *  Android 11-12: the folder grant of each group, one by one
 * A group whose folder is not granted is dropped from the answer; OBB without the permission is kept: it waits
 * in the app's own folder and moves after the permission (see PendingData.kt).
 */
private class GrantFlow(
    private val context: Context,
    private val chosen: List<GroupOffer>,
    private val launch: (Intent) -> Unit,
    private val done: (List<Int>) -> Unit
) {
    private val queue = ArrayDeque(chosen.filter { needsGrant(context, it) })
    private val dropped = HashSet<Int>()
    private var current: GroupOffer? = null
    private var installPermissionAsked = false
    private var waitingForInstallPermission = false

    fun start() = next()

    fun onResult(uri: Uri?) {
        if (waitingForInstallPermission) {
            waitingForInstallPermission = false
            if (!InstallerObb.hasPermission(context)) {
                Toast.makeText(
                    context,
                    tr("لم يُمنح الإذن، ستُحفظ ملفات OBB وتُنقل بعد منحه (من الشاشة الرئيسية)", "Permission not granted, OBB files will be saved and moved after you grant it (from the home screen)"),
                    Toast.LENGTH_LONG
                ).show()
            }
            next()
            return
        }
        val group = current
        current = null
        if (group != null) {
            val area = DataArea.of(group.kind)
            val pkg = group.meta[Meta.PACKAGE].orEmpty()
            val granted = uri != null && area != null && SafAccess.persist(context, area, pkg, uri)
            if (!granted) {
                // not lost: the data waits, and moves once the folder is granted (button on the home screen)
                Toast.makeText(
                    context,
                    tr("لم يُمنح مجلد «${group.title}»، ستُحفظ البيانات وتُنقل بعد منح الإذن", "Folder “${group.title}” not granted, the data will be saved and moved after you grant access"),
                    Toast.LENGTH_LONG
                ).show()
            }
        }
        next()
    }

    private fun next() {
        if (!installPermissionAsked && chosen.any { needsInstallPermission(context, it) }) {
            installPermissionAsked = true
            waitingForInstallPermission = true
            Toast.makeText(
                context,
                tr("فعّل «السماح من هذا المصدر» ثم ارجع إلى التطبيق (لازم لحفظ ملفات OBB)", "Enable “Allow from this source”, then return to the app (needed to save OBB files)"),
                Toast.LENGTH_LONG
            ).show()
            try {
                launch(InstallerObb.settingsIntent(context))
            } catch (e: Exception) {
                waitingForInstallPermission = false
                next()
            }
            return
        }
        val group = queue.removeFirstOrNull()
        if (group == null) {
            done(chosen.map { it.id }.filter { it !in dropped })
            return
        }
        val area = DataArea.of(group.kind)
        if (area == null) {
            dropped.add(group.id)
            next()
            return
        }
        current = group
        Toast.makeText(
            context,
            tr("اختر المجلد الظاهر ثم اضغط «استخدام هذا المجلد» (يجب أن يكون التطبيق مثبّتاً)", "Choose the folder shown, then tap “Use this folder” (the app must be installed)"),
            Toast.LENGTH_LONG
        ).show()
        launch(SafAccess.grantIntent(area, group.meta[Meta.PACKAGE].orEmpty()))
    }
}

@Composable
internal fun ChooseScreen(offers: List<GroupOffer>, note: String? = null) {
    val context = LocalContext.current
    fun unavailable(o: GroupOffer) = isDataKind(o.kind) && !DataAccessPolicy.isSupported(Build.VERSION.SDK_INT, o.kind)
    fun waitsForInstall(o: GroupOffer) =
        SafAccess.isSafMode() && isDataKind(o.kind) && !isInstalled(context, o.meta[Meta.PACKAGE].orEmpty())

    var selected by remember(offers) {
        mutableStateOf(offers.filter { !unavailable(it) }.map { it.id }.toSet())
    }
    var flow by remember { mutableStateOf<GrantFlow?>(null) }
    val grantLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        flow?.onResult(result.data?.data)
    }
    val chosenBytes = offers.filter { it.id in selected }.sumOf { it.totalBytes }
    val allSelected = selected.size == offers.count { !unavailable(it) }

    Column(Modifier.fillMaxSize()) {
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        imageVector = Icons.Default.FileDownload,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(24.dp)
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(tr("عرض ملفات واردة", "Incoming files"), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                }
                Spacer(Modifier.height(2.dp))
                Text(
                    tr("المجموع: ${offers.size} عناصر • ${Formatter.formatFileSize(context, chosenBytes)}", "Total: ${offers.size} items • ${Formatter.formatFileSize(context, chosenBytes)}"),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary
                )
            }
            androidx.compose.material3.TextButton(
                onClick = {
                    selected = if (allSelected) emptySet() else offers.filter { !unavailable(it) }.map { it.id }.toSet()
                }
            ) {
                Text(if (allSelected) tr("إلغاء التحديد", "Deselect") else tr("تحديد الكل", "Select all"))
            }
        }

        if (note != null) {
            // why the screen is here although "receive by itself" is on (settings)
            Spacer(Modifier.height(8.dp))
            Text(
                note,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.35f))
                    .padding(10.dp)
            )
        }

        Spacer(Modifier.height(10.dp))

        LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(offers, key = { it.id }) { offer ->
                val disabled = unavailable(offer)
                val checked = offer.id in selected
                androidx.compose.material3.Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(16.dp))
                        .clickable(enabled = !disabled) {
                            selected = if (checked) selected - offer.id else selected + offer.id
                        },
                    shape = RoundedCornerShape(16.dp),
                    colors = androidx.compose.material3.CardDefaults.cardColors(
                        containerColor = if (checked) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.35f)
                        else MaterialTheme.colorScheme.surface
                    ),
                    border = androidx.compose.foundation.BorderStroke(
                        1.dp,
                        if (checked) MaterialTheme.colorScheme.primary.copy(alpha = 0.5f)
                        else MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f)
                    )
                ) {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .padding(14.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        val appPackage = offer.meta[Meta.PACKAGE]
                        if (appPackage != null && (offer.kind == GroupKind.APP || isDataKind(offer.kind))) {
                            // the icon came with the offer, so it shows even when the app is not installed here
                            AppIcon(appPackage, Modifier.size(44.dp), embedded = offer.meta[Meta.ICON])
                        } else {
                            Box(
                                Modifier
                                    .size(44.dp)
                                    .clip(androidx.compose.foundation.shape.CircleShape)
                                    .background(MaterialTheme.colorScheme.surfaceVariant),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(kindEmoji(offer.kind), fontSize = 22.sp)
                            }
                        }
                        Spacer(Modifier.width(12.dp))
                        Column(Modifier.weight(1f)) {
                            Text(
                                offer.meta[Meta.LABEL]?.takeIf { it.isNotBlank() && offer.kind == GroupKind.APP } ?: offer.title,
                                fontWeight = FontWeight.Bold,
                                style = MaterialTheme.typography.bodyLarge
                            )
                            Spacer(Modifier.height(2.dp))
                            val version = offer.meta[Meta.VERSION_NAME]?.takeIf { it.isNotBlank() && offer.kind == GroupKind.APP }
                            Text(
                                kindLabel(offer.kind) + (if (version != null) tr(" • الإصدار $version", " • Version $version") else "") +
                                    tr(" • ${offer.files.size} ملف • ", " • ${offer.files.size} files • ") + Formatter.formatFileSize(context, offer.totalBytes),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            when {
                                disabled -> Text(
                                    tr("غير مدعوم على أندرويد 13 وما فوق", "Not supported on Android 13 and above"),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.error
                                )
                                needsInstallPermission(context, offer) -> Text(
                                    tr("يحتاج إذن تثبيت لحفظ OBB", "Needs install permission to save OBB"),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.primary
                                )
                                waitsForInstall(offer) -> Text(
                                    tr("يُنقل تلقائياً بعد تثبيت التطبيق", "Moves automatically after the app is installed"),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.secondary
                                )
                            }
                        }
                        Checkbox(checked = checked && !disabled, onCheckedChange = null, enabled = !disabled)
                    }
                }
            }
        }

        Spacer(Modifier.height(12.dp))

        Button(
            enabled = selected.isNotEmpty(),
            modifier = Modifier.fillMaxWidth().height(54.dp),
            shape = RoundedCornerShape(16.dp),
            onClick = {
                val chosen = offers.filter { it.id in selected }
                val grants = GrantFlow(
                    context = context,
                    chosen = chosen,
                    launch = { intent -> grantLauncher.launch(intent) },
                    done = { ids -> TransferSession.accept(ids) }
                )
                flow = grants
                grants.start()
            }
        ) {
            Text(tr("استلام الملفات (${Formatter.formatFileSize(context, chosenBytes)})", "Receive files (${Formatter.formatFileSize(context, chosenBytes)})"), fontSize = 16.sp, fontWeight = FontWeight.Bold)
        }
        Spacer(Modifier.height(8.dp))
        OutlinedButton(
            onClick = { TransferSession.accept(emptyList()) },
            modifier = Modifier.fillMaxWidth().height(48.dp),
            shape = RoundedCornerShape(16.dp)
        ) {
            Text(tr("رفض العرض", "Decline"))
        }
    }
}

// ---------------------------------------------------------------------- progress

private fun formatEta(seconds: Long): String = when {
    seconds < 0 -> "…"
    seconds < 60 -> tr("$seconds ثانية", "$seconds s")
    seconds < 3600 -> tr("${seconds / 60} دقيقة", "${seconds / 60} min")
    else -> tr("${seconds / 3600} ساعة و${(seconds % 3600) / 60} دقيقة", "${seconds / 3600} h ${(seconds % 3600) / 60} min")
}

/**
 * The screen of a transfer in progress. Once both phones know what is moving (after the receiver accepted), it is the
 * list: the main bar on top, then every file with its own progress line and a button to cancel that one file. Until
 * the list is known (connecting, waiting for the other phone to accept) the plain screen with one big bar is shown.
 */
@Composable
internal fun RunningScreen(s: TransferState.Running, onSendMore: (() -> Unit)? = null) {
    if (s.items.isNotEmpty()) {
        TransferListScreen(s, onSendMore)
    } else {
        PlainRunningScreen(s, onSendMore)
    }
}

@Composable
private fun PlainRunningScreen(s: TransferState.Running, onSendMore: (() -> Unit)? = null) {
    val context = LocalContext.current
    val queued by TransferSession.queued.collectAsState()
    val startedAt = remember { SystemClock.elapsedRealtime() }
    val startBytes = remember { s.doneBytes }

    val fraction = if (s.totalBytes > 0) (s.doneBytes.toFloat() / s.totalBytes).coerceIn(0f, 1f) else 0f
    val elapsedSeconds = ((SystemClock.elapsedRealtime() - startedAt) / 1000.0).coerceAtLeast(0.001)
    val speed = (s.doneBytes - startBytes) / elapsedSeconds
    val etaSeconds = if (speed > 1.0) ((s.totalBytes - s.doneBytes) / speed).toLong() else -1L

    Column(
        Modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp, vertical = 20.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        // Status Badge
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .clip(RoundedCornerShape(20.dp))
                .background(
                    if (s.role == Role.SEND) MaterialTheme.colorScheme.primaryContainer
                    else MaterialTheme.colorScheme.secondaryContainer
                )
                .padding(horizontal = 16.dp, vertical = 8.dp)
        ) {
            Box(
                Modifier
                    .size(8.dp)
                    .clip(androidx.compose.foundation.shape.CircleShape)
                    .background(
                        if (s.role == Role.SEND) MaterialTheme.colorScheme.primary
                        else MaterialTheme.colorScheme.secondary
                    )
            )
            Spacer(Modifier.width(8.dp))
            Text(
                if (s.role == Role.SEND) tr("جارٍ إرسال الملفات…", "Sending files…") else tr("جارٍ استلام الملفات…", "Receiving files…"),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                color = if (s.role == Role.SEND) MaterialTheme.colorScheme.onPrimaryContainer
                else MaterialTheme.colorScheme.onSecondaryContainer
            )
        }
        AutoReceiveNote()

        Spacer(Modifier.height(28.dp))

        // Big Percentage Display
        Text(
            "${(fraction * 100).toInt()}%",
            fontSize = 64.sp,
            fontWeight = FontWeight.Black,
            color = MaterialTheme.colorScheme.onBackground
        )

        Spacer(Modifier.height(14.dp))

        // Progress Bar
        Box(Modifier.fillMaxWidth().padding(horizontal = 8.dp)) {
            LinearProgressIndicator(
                progress = fraction,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(14.dp)
                    .clip(RoundedCornerShape(7.dp)),
                color = if (s.role == Role.SEND) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.secondary,
                trackColor = MaterialTheme.colorScheme.surfaceVariant
            )
        }

        Spacer(Modifier.height(14.dp))

        // Bytes Transferred
        Text(
            tr("${Formatter.formatFileSize(context, s.doneBytes)} من ${Formatter.formatFileSize(context, s.totalBytes)}", "${Formatter.formatFileSize(context, s.doneBytes)} of ${Formatter.formatFileSize(context, s.totalBytes)}"),
            style = MaterialTheme.typography.bodyLarge,
            fontWeight = FontWeight.Medium,
            color = MaterialTheme.colorScheme.onSurface
        )

        Spacer(Modifier.height(20.dp))

        // Telemetry Pills: Speed & Remaining Time
        if (s.totalBytes > 0 && speed > 1.0) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.Center
            ) {
                Box(
                    Modifier
                        .clip(RoundedCornerShape(12.dp))
                        .background(MaterialTheme.colorScheme.surfaceVariant)
                        .padding(horizontal = 12.dp, vertical = 6.dp)
                ) {
                    Text(
                        tr("⚡ ${Formatter.formatFileSize(context, speed.toLong())}/ثانية", "⚡ ${Formatter.formatFileSize(context, speed.toLong())}/s"),
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
                Spacer(Modifier.width(10.dp))
                Box(
                    Modifier
                        .clip(RoundedCornerShape(12.dp))
                        .background(MaterialTheme.colorScheme.surfaceVariant)
                        .padding(horizontal = 12.dp, vertical = 6.dp)
                ) {
                    Text(
                        "⏱️ ${formatEta(etaSeconds)}",
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }

        Spacer(Modifier.height(32.dp))

        // Send More Button (Active Connection)
        if (onSendMore != null) {
            Button(
                onClick = onSendMore,
                modifier = Modifier.fillMaxWidth().height(52.dp),
                shape = RoundedCornerShape(16.dp),
                colors = androidx.compose.material3.ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.surfaceVariant,
                    contentColor = MaterialTheme.colorScheme.onSurfaceVariant
                )
            ) {
                Text(tr("إرسال ملفات إضافية أثناء النقل ➕", "Send more files during the transfer ➕"), fontWeight = FontWeight.Bold)
            }
            if (queued > 0) {
                Spacer(Modifier.height(6.dp))
                Text(
                    tr("بانتظار الإرسال: $queued دفعات", "Waiting to send: $queued batches"),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary
                )
            }
            Spacer(Modifier.height(14.dp))
        }

        OutlinedButton(
            onClick = { cancelTransfer(context) },
            modifier = Modifier.fillMaxWidth().height(48.dp),
            shape = RoundedCornerShape(16.dp)
        ) {
            Text(tr("إلغاء العملية", "Cancel transfer"))
        }
    }
}

/** Speed since the screen came up. Only forward movement counts: a cancelled file takes its bytes out of the count, which is not a slowdown. */
private class SpeedMeter {
    private val startedAt = SystemClock.elapsedRealtime()
    private var last = -1L
    private var moved = 0L

    fun update(done: Long): Double {
        if (last >= 0 && done > last) moved += done - last
        last = done
        val seconds = ((SystemClock.elapsedRealtime() - startedAt) / 1000.0).coerceAtLeast(0.001)
        return moved / seconds
    }
}

/**
 * Sending or receiving: the main bar is on top (size of the work, time left, and the bar itself filling as it goes), and
 * under it the list of what is moving, each file with a progress line of its own (several files can be moving at the
 * same time), a ⏸ / ▶ that holds or carries on with that one file, and a cross that cancels it (after asking). A file
 * that is in shows a tick; a cancelled one says so and leaves the totals.
 */
@Composable
private fun TransferListScreen(s: TransferState.Running, onSendMore: (() -> Unit)?) {
    val context = LocalContext.current
    val queued by TransferSession.queued.collectAsState()
    val meter = remember { SpeedMeter() }
    val sending = s.role == Role.SEND
    val accent = if (sending) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.secondary

    // what is still going to travel: a cancelled file is not part of it
    val live = BatchPlan.live(s.items)
    val fraction = live.fraction
    val speed = meter.update(live.doneBytes)
    val etaSeconds = if (speed > 1.0) ((live.totalBytes - live.doneBytes) / speed).toLong() else -1L

    val current = BatchPlan.firstOpen(s.items)   // the first line that is not in yet: the list follows it
    // several files move at once, so one paused file holds only itself; the batch waits only when every line left is paused
    val holding = BatchPlan.holding(s.items)

    // The list follows the file that is moving. Dragging the list means "let me look around", so it stops following
    // until the moving file is on screen again.
    val listState = rememberLazyListState()
    var follow by remember { mutableStateOf(true) }
    LaunchedEffect(listState) {
        listState.interactionSource.interactions.collect { interaction ->
            if (interaction is DragInteraction.Start) follow = false
        }
    }
    LaunchedEffect(current) {   // not keyed on [follow]: a drag turns it off without restarting this
        val visible = listState.layoutInfo.visibleItemsInfo.any { it.index == current }
        if (visible) {
            follow = true
        } else if (follow) {
            listState.animateScrollToItem(maxOf(current - 1, 0))
        }
    }

    // the line the user pressed the cross of, waiting for "yes"
    var asking by remember { mutableStateOf<BatchItem?>(null) }
    asking?.let { item ->
        AlertDialog(
            onDismissRequest = { asking = null },
            title = { Text(tr("إلغاء الملف", "Cancel file")) },
            text = {
                Column {
                    Text(tr("هل أنت متأكد من إلغاء هذا الملف؟", "Are you sure you want to cancel this file?"))
                    Spacer(Modifier.height(8.dp))
                    Text(
                        item.title,
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    asking = null
                    TransferSession.cancelItem(item)
                }) {
                    Text(tr("نعم، إلغاء", "Yes, cancel"), color = MaterialTheme.colorScheme.error, fontWeight = FontWeight.Bold)
                }
            },
            dismissButton = {
                TextButton(onClick = { asking = null }) { Text(tr("لا، متابعة", "No, continue")) }
            }
        )
    }

    Column(Modifier.fillMaxSize()) {
        TransferHeader(
            fraction = fraction,
            total = Formatter.formatFileSize(context, live.totalBytes),
            doneLine = tr("${(fraction * 100).toInt()}% • تم ${Formatter.formatFileSize(context, live.doneBytes)}", "${(fraction * 100).toInt()}% • ${Formatter.formatFileSize(context, live.doneBytes)} done"),
            eta = if (holding) tr("⏸ متوقف مؤقتاً", "⏸ Paused") else "⏱️ ${formatEta(etaSeconds)}",
            speedLine = if (!holding && speed > 1.0) tr("⚡ ${Formatter.formatFileSize(context, speed.toLong())}/ثانية", "⚡ ${Formatter.formatFileSize(context, speed.toLong())}/s") else null,
            accent = accent,
            container = if (sending) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.secondaryContainer
        )
        AutoReceiveNote(Modifier.fillMaxWidth())

        Spacer(Modifier.height(12.dp))

        Column(
            Modifier
                .fillMaxWidth()
                .weight(1f)
                .clip(RoundedCornerShape(18.dp))
                .background(MaterialTheme.colorScheme.surface)
                .border(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f), RoundedCornerShape(18.dp))
        ) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    if (sending) tr("جارٍ إرسال الملفات…", "Sending files…") else tr("جارٍ استلام الملفات…", "Receiving files…"),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold,
                    color = accent
                )
                Text(
                    "${live.finished} / ${live.count}",
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            LazyColumn(state = listState, modifier = Modifier.weight(1f)) {
                items(s.items) { item ->
                    TransferRow(
                        item, accent,
                        onCancel = { asking = item },
                        onTogglePause = { TransferSession.pauseItem(item, !item.paused) }
                    )
                }
            }
        }

        Spacer(Modifier.height(12.dp))

        if (onSendMore != null) {
            Button(
                onClick = onSendMore,
                modifier = Modifier.fillMaxWidth().height(48.dp),
                shape = RoundedCornerShape(16.dp),
                colors = androidx.compose.material3.ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.surfaceVariant,
                    contentColor = MaterialTheme.colorScheme.onSurfaceVariant
                )
            ) {
                Text(tr("إرسال ملفات إضافية أثناء النقل ➕", "Send more files during the transfer ➕"), fontWeight = FontWeight.Bold)
            }
            if (queued > 0) {
                Spacer(Modifier.height(4.dp))
                Text(
                    tr("بانتظار الإرسال: $queued دفعات", "Waiting to send: $queued batches"),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.fillMaxWidth(),
                    textAlign = TextAlign.Center
                )
            }
            Spacer(Modifier.height(8.dp))
        }
        OutlinedButton(
            onClick = { cancelTransfer(context) },
            modifier = Modifier.fillMaxWidth().height(48.dp),
            shape = RoundedCornerShape(16.dp)
        ) {
            Text(tr("إلغاء العملية", "Cancel transfer"))
        }
    }
}

/** The main bar: it fills as the batch goes, with the whole size and the time left written over it. */
@Composable
private fun TransferHeader(
    fraction: Float,
    total: String,
    doneLine: String,
    eta: String,
    speedLine: String?,
    accent: Color,
    container: Color
) {
    val ink = MaterialTheme.colorScheme.onSurface
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    // strongest at the edge that is moving
    val shades = listOf(accent.copy(alpha = 0.30f), accent.copy(alpha = 0.60f))
    Box(
        Modifier
            .fillMaxWidth()
            .height(92.dp)
            .clip(RoundedCornerShape(22.dp))
            .background(container)
    ) {
        Box(
            Modifier
                .fillMaxHeight()
                .fillMaxWidth(fraction)
                .background(Brush.horizontalGradient(if (rtl) shades.reversed() else shades))
        )
        Row(
            Modifier
                .fillMaxSize()
                .padding(horizontal = 20.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column {
                Text(total, fontSize = 30.sp, fontWeight = FontWeight.Black, color = ink)
                Text(doneLine, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Medium, color = ink)
            }
            Column(horizontalAlignment = Alignment.End) {
                Text(eta, fontSize = 22.sp, fontWeight = FontWeight.Bold, color = ink)
                if (speedLine != null) {
                    Text(speedLine, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Medium, color = ink)
                }
            }
        }
    }
}

/**
 * One file (or one app): icon, name, size, its own progress line, a tick once it is in, a ⏸ / ▶ that pauses and resumes
 * just this one, and a cross to cancel it. A cancelled line is greyed and struck through; it has no line and no buttons.
 */
@Composable
private fun TransferRow(item: BatchItem, accent: Color, onCancel: () -> Unit, onTogglePause: () -> Unit) {
    val context = LocalContext.current
    val cancelled = item.cancelled
    val complete = !cancelled && item.isComplete
    val paused = item.paused && !cancelled && !complete
    val done = item.doneBytes
    val moving = !cancelled && !complete && !paused && done > 0
    val fraction = item.fraction
    val sizeText: String = run {
        val sizes = if (moving || (paused && done > 0)) {
            Formatter.formatFileSize(context, done) + " / " + Formatter.formatFileSize(context, item.size)
        } else {
            Formatter.formatFileSize(context, item.size)
        }
        if (paused) tr("$sizes • متوقف مؤقتاً", "$sizes • Paused") else sizes
    }
    Row(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 14.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        BatchItemIcon(item, Modifier.alpha(if (cancelled) 0.35f else 1f))
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(
                item.title,
                style = MaterialTheme.typography.bodyLarge,
                color = if (cancelled) MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f)
                else MaterialTheme.colorScheme.onSurface,
                textDecoration = if (cancelled) TextDecoration.LineThrough else null,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                sizeText,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = if (cancelled) 0.6f else 1f)
            )
            Spacer(Modifier.height(6.dp))
            if (complete || cancelled) {
                Spacer(Modifier.height(4.dp))   // keeps the row the same height once its line is gone
            } else {
                LinearProgressIndicator(
                    progress = fraction,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(4.dp)
                        .clip(RoundedCornerShape(2.dp)),
                    color = if (paused) accent.copy(alpha = 0.45f) else accent,
                    trackColor = MaterialTheme.colorScheme.outline.copy(alpha = 0.35f)
                )
            }
        }
        Spacer(Modifier.width(6.dp))
        Box(Modifier.width(44.dp), contentAlignment = Alignment.Center) {
            when {
                cancelled -> Text(
                    tr("ملغي", "Cancelled"),
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.error
                )
                complete -> Icon(
                    imageVector = Icons.Default.CheckCircle,
                    contentDescription = null,
                    tint = Color(0xFF10B981),
                    modifier = Modifier.size(24.dp)
                )
                paused -> Text(
                    tr("متوقف", "Stopped"),
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                moving -> Text(
                    "${(fraction * 100).toInt()}%",
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.Bold,
                    color = accent
                )
                else -> Unit
            }
        }
        // ⏸ pauses this file, ▶ carries on from the same byte (next to the cross; the space stays so the rows line up)
        Box(Modifier.size(40.dp), contentAlignment = Alignment.Center) {
            if (!complete && !cancelled) {
                IconButton(onClick = onTogglePause, modifier = Modifier.size(40.dp)) {
                    Icon(
                        imageVector = if (item.paused) Icons.Default.PlayArrow else Icons.Default.Pause,
                        contentDescription = if (item.paused) tr("استكمال هذا الملف", "Resume this file") else tr("إيقاف هذا الملف مؤقتاً", "Pause this file"),
                        tint = if (item.paused) accent else MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(24.dp)
                    )
                }
            }
        }
        // the cross: only on a line that is not in yet and not cancelled already (the space stays so the rows line up)
        Box(Modifier.size(40.dp), contentAlignment = Alignment.Center) {
            if (!complete && !cancelled) {
                IconButton(onClick = onCancel, modifier = Modifier.size(40.dp)) {
                    Icon(
                        imageVector = Icons.Default.Close,
                        contentDescription = tr("إلغاء هذا الملف", "Cancel this file"),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(20.dp)
                    )
                }
            }
        }
    }
}

@Composable
private fun BatchItemIcon(item: BatchItem, modifier: Modifier = Modifier) {
    val pkg = item.packageName
    if (pkg != null) {
        // the icon came with the offer, so it shows even when the app is not installed here
        AppIcon(pkg, modifier.size(44.dp), embedded = item.icon)
    } else {
        val tint = DocTypes.colorFor(item.title, false)
        Box(
            modifier
                .size(44.dp)
                .clip(RoundedCornerShape(12.dp))
                .background(tint.copy(alpha = 0.15f)),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = DocTypes.vectorIconFor(item.title, false),
                contentDescription = null,
                tint = tint,
                modifier = Modifier.size(26.dp)
            )
        }
    }
}

/** A slim line under the title of the "send more" screen: what is moving right now, and how many batches wait. */
@Composable
internal fun SessionStatusBar() {
    val state by TransferSession.state.collectAsState()
    val queued by TransferSession.queued.collectAsState()
    val running = state as? TransferState.Running
    val label = if (running == null) {
        tr("الاتصال قائم، لا توجد عملية جارية", "Connected, nothing in progress")
    } else {
        val percent = if (running.totalBytes > 0) (running.doneBytes * 100 / running.totalBytes).toInt() else 0
        (if (running.role == Role.SEND) tr("جارٍ الإرسال… ", "Sending… ") else tr("جارٍ الاستلام… ", "Receiving… ")) + percent + "%"
    }
    androidx.compose.material3.Card(
        modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp),
        shape = RoundedCornerShape(12.dp),
        colors = androidx.compose.material3.CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f))
    ) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp)) {
            Text(
                if (queued > 0) label + tr(" • بانتظار الإرسال: ", " • Waiting to send: ") + queued else label,
                style = MaterialTheme.typography.bodySmall,
                fontWeight = FontWeight.Medium
            )
            if (running != null && running.totalBytes > 0) {
                Spacer(Modifier.height(6.dp))
                LinearProgressIndicator(
                    progress = (running.doneBytes.toFloat() / running.totalBytes).coerceIn(0f, 1f),
                    modifier = Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(3.dp))
                )
            }
        }
    }
}

// ---------------------------------------------------------------------- result

@Composable
internal fun FinishedScreen(
    s: TransferState.Finished,
    onDone: () -> Unit,
    onSendMore: () -> Unit = {},
    onLibrary: (() -> Unit)? = null
) {
    val context = LocalContext.current

    val nothing = s.result.acceptedGroupIds.isEmpty()
    val note = s.note

    Column(
        Modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp, vertical = 16.dp)
    ) {
        Column(
            Modifier.fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Box(
                Modifier
                    .size(72.dp)
                    .clip(androidx.compose.foundation.shape.CircleShape)
                    .background(
                        if (nothing) MaterialTheme.colorScheme.surfaceVariant
                        else if (s.result.ok) Color(0xFF10B981).copy(alpha = 0.15f)
                        else Color(0xFFF59E0B).copy(alpha = 0.15f)
                    ),
                contentAlignment = Alignment.Center
            ) {
                if (nothing && note != null) {
                    Icon(Icons.Default.Warning, contentDescription = null, tint = Color(0xFFF59E0B), modifier = Modifier.size(38.dp))
                } else if (nothing) {
                    Icon(Icons.Default.Info, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(38.dp))
                } else if (s.result.ok) {
                    Icon(Icons.Default.CheckCircle, contentDescription = null, tint = Color(0xFF10B981), modifier = Modifier.size(40.dp))
                } else {
                    Icon(Icons.Default.Warning, contentDescription = null, tint = Color(0xFFF59E0B), modifier = Modifier.size(38.dp))
                }
            }

            Spacer(Modifier.height(12.dp))

            Text(
                when {
                    nothing && note != null -> note
                    nothing -> tr("لم يتم نقل أي شيء", "Nothing was transferred")
                    s.result.ok -> tr("تم النقل بنجاح!", "Transfer completed!")
                    else -> tr("اكتمل النقل مع ${s.result.failed.size} ملف تالف", "Transfer finished with ${s.result.failed.size} damaged files")
                },
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.Bold,
                textAlign = TextAlign.Center
            )

            if (s.role == Role.RECEIVE && !nothing) {
                Spacer(Modifier.height(6.dp))
                Box(
                    Modifier
                        .clip(RoundedCornerShape(12.dp))
                        .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f))
                        .padding(horizontal = 12.dp, vertical = 6.dp)
                ) {
                    Text(
                        tr("حُفظت في التنزيلات داخل «${AndroidDestinationResolver.folderName(context)}»", "Saved in Downloads inside “${AndroidDestinationResolver.folderName(context)}”"),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center
                    )
                }
            }
            if (note != null && !nothing) {
                Spacer(Modifier.height(4.dp))
                Text(note, style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.Center)
            }
        }

        Spacer(Modifier.height(16.dp))

        // Received apps list with install action
        if (s.receivedApps.isNotEmpty()) {
            Text(tr("التطبيقات المستلمة:", "Received apps:"), fontWeight = FontWeight.Bold, style = MaterialTheme.typography.titleSmall)
            Spacer(Modifier.height(6.dp))
            LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                items(s.receivedApps, key = { it.packageName }) { app ->
                    ReceivedAppCard(app)
                }
            }
        } else {
            Spacer(Modifier.weight(1f))
        }

        PendingDataPanel(Modifier.padding(vertical = 8.dp))

        Spacer(Modifier.height(12.dp))

        if (s.sessionOpen) {
            Box(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f))
                    .padding(10.dp)
            ) {
                Text(
                    tr("الاتصال ما زال قائماً: يمكن لأي جهاز إرسال ملفات إضافية الآن", "Still connected: either device can send more files now"),
                    style = MaterialTheme.typography.labelSmall,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth()
                )
            }
            Spacer(Modifier.height(10.dp))
            Button(
                onClick = onSendMore,
                modifier = Modifier.fillMaxWidth().height(52.dp),
                shape = RoundedCornerShape(16.dp)
            ) {
                Text(tr("إرسال ملفات إلى الجهاز الآخر", "Send files to the other device"), fontWeight = FontWeight.Bold)
            }
            Spacer(Modifier.height(8.dp))
            OutlinedButton(
                onClick = {
                    cancelTransfer(context)
                    onDone()
                },
                modifier = Modifier.fillMaxWidth().height(48.dp),
                shape = RoundedCornerShape(16.dp)
            ) { Text(tr("إنهاء الاتصال", "End connection")) }
        } else {
            // the connection ended before everything went through: one tap carries on, from where it stopped
            if (s.restart != RestartKind.NONE) {
                Button(
                    onClick = { TransferSession.prepareRestart(s.restart)?.let { startTransfer(context, it) } },
                    modifier = Modifier.fillMaxWidth().height(52.dp),
                    shape = RoundedCornerShape(16.dp)
                ) {
                    Text(
                        if (s.restart == RestartKind.RECONNECT) tr("إعادة الاتصال وإكمال النقل", "Reconnect and finish the transfer") else tr("إعادة الإرسال من حيث توقف", "Resend from where it stopped"),
                        fontWeight = FontWeight.Bold
                    )
                }
                Spacer(Modifier.height(10.dp))
            }
            if (onLibrary != null && s.role == Role.RECEIVE && !nothing) {
                OutlinedButton(
                    onClick = onLibrary,
                    modifier = Modifier.fillMaxWidth().height(52.dp),
                    shape = RoundedCornerShape(16.dp)
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.CollectionsBookmark,
                            contentDescription = null,
                            modifier = Modifier.size(20.dp)
                        )
                        Text(tr("تصفح الملفات في المكتبة", "Browse files in the Library"), fontWeight = FontWeight.Bold)
                    }
                }
                Spacer(Modifier.height(10.dp))
            }
            Button(
                onClick = onDone,
                modifier = Modifier.fillMaxWidth().height(52.dp),
                shape = RoundedCornerShape(16.dp)
            ) { Text(tr("تم والعودة للرئيسية", "Done, back to home"), fontWeight = FontWeight.Bold) }
        }
    }
}

@Composable
internal fun FailedScreen(s: TransferState.Failed, onBack: () -> Unit) {
    val context = LocalContext.current
    val fix: Pair<String, Intent>? = when (s.fix) {
        NetworkFix.LOCATION_SETTINGS -> tr("فتح إعدادات الموقع", "Open location settings") to WifiHelper.locationSettingsIntent()
        NetworkFix.HOTSPOT_SETTINGS -> tr("فتح إعدادات الشبكة", "Open network settings") to WifiHelper.hotspotSettingsIntent()
        NetworkFix.WIFI_PANEL -> tr("تشغيل الواي فاي", "Turn on Wi-Fi") to WifiHelper.wifiPanelIntent()
        NetworkFix.APP_SETTINGS -> tr("فتح أذونات التطبيق", "Open app permissions") to WifiHelper.appSettingsIntent(context)
        NetworkFix.NONE -> null
    }

    Column(
        Modifier
            .fillMaxSize()
            .padding(24.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Box(
            Modifier
                .size(76.dp)
                .clip(androidx.compose.foundation.shape.CircleShape)
                .background(MaterialTheme.colorScheme.errorContainer),
            contentAlignment = Alignment.Center
        ) {
            Text("⚠️", fontSize = 38.sp)
        }
        Spacer(Modifier.height(16.dp))
        Text(
            tr("تعذّر إكمال النقل", "Couldn’t complete the transfer"),
            style = MaterialTheme.typography.headlineSmall,
            fontWeight = FontWeight.Bold,
            color = MaterialTheme.colorScheme.onBackground
        )
        Spacer(Modifier.height(12.dp))
        androidx.compose.material3.Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(16.dp),
            colors = androidx.compose.material3.CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            border = androidx.compose.foundation.BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
        ) {
            Text(
                s.message,
                textAlign = TextAlign.Center,
                modifier = Modifier.padding(16.dp),
                style = MaterialTheme.typography.bodyMedium
            )
        }
        Spacer(Modifier.height(28.dp))
        if (fix != null) {
            Button(
                onClick = { context.startActivity(fix.second) },
                modifier = Modifier.fillMaxWidth().height(50.dp),
                shape = RoundedCornerShape(16.dp)
            ) { Text(fix.first) }
            Spacer(Modifier.height(10.dp))
        }
        OutlinedButton(
            onClick = onBack,
            modifier = Modifier.fillMaxWidth().height(50.dp),
            shape = RoundedCornerShape(16.dp)
        ) { Text(tr("حاول مرة أخرى", "Try again")) }
    }
}
