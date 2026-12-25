// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) MWMods

package com.mwmods.transfer.android

import android.text.format.Formatter
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.mwmods.transfer.core.DataAccess

private fun statusOf(w: WaitingData, p: MoveProgress?): String = when {
    w.needsInstallPermission -> tr("يحتاج إذن «تثبيت تطبيقات غير معروفة» لينقل ملفات OBB", "Needs the “Install unknown apps” permission to move OBB files")
    w.installerNotReady -> tr("النظام لم يسمح بالكتابة بعد: إن كان الإذن ممنوحاً فأغلق التطبيق تماماً وافتحه من جديد", "The system hasn’t allowed writing yet: if the permission is granted, close the app completely and open it again")
    w.halted -> tr("توقّف النقل", "Move stopped")
    w.access != DataAccess.INSTALLER && !w.installed -> tr("بانتظار تثبيت التطبيق، ثم يُنقل تلقائياً", "Waiting for the app to be installed, then it moves automatically")
    w.needsGrant -> tr("يحتاج إذن الوصول إلى مجلد التطبيق", "Needs access to the app’s folder")
    p != null && p.key == w.key -> tr("جارٍ النقل…", "Moving…")
    else -> tr("جاهز للنقل", "Ready to move")
}

/**
 * Game data and OBB that arrived before their app was installed: what waits, what is moving (with a progress
 * bar) and the last result. Shows nothing when there is nothing to say. Used on the home and the result screens.
 */
@Composable
internal fun PendingDataPanel(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val waiting by DataMover.waiting.collectAsState()
    val progress by DataMover.progress.collectAsState()
    val message by DataMover.message.collectAsState()

    // Android 11-12: the folder of an installed app is granted once through the system folder picker
    var granting by remember { mutableStateOf<WaitingData?>(null) }
    val grantLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val target = granting
        granting = null
        if (target != null) {
            val uri = result.data?.data
            val ok = uri != null && SafAccess.persist(context, target.group.area, target.group.pkg, uri)
            if (!ok) {
                Toast.makeText(context, tr("لم يُمنح المجلد، لن يبدأ النقل", "Folder not granted, the move won’t start"), Toast.LENGTH_LONG).show()
            }
            DataMover.refresh(context)
        }
    }

    val p = progress
    val note = message
    if (waiting.isEmpty() && p == null && note == null) return

    androidx.compose.material3.Card(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(18.dp),
        colors = androidx.compose.material3.CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f)),
        border = androidx.compose.foundation.BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f))
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .padding(14.dp)
        ) {
            Text(
                tr("🎮 بيانات الألعاب وOBB", "🎮 Game data and OBB"),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                fontWeight = FontWeight.Bold,
                style = MaterialTheme.typography.titleSmall
            )

        if (p != null) {
            val fraction = if (p.totalBytes > 0) (p.doneBytes.toFloat() / p.totalBytes).coerceIn(0f, 1f) else 0f
            Spacer(Modifier.height(8.dp))
            Text(
                tr("جارٍ نقل «", "Moving “") + p.label + tr("» (", "” (") + (p.index + 1) + "/" + p.count + ") • " + (fraction * 100).toInt() + "%",
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodyMedium
            )
            Spacer(Modifier.height(6.dp))
            LinearProgressIndicator(progress = fraction, modifier = Modifier.fillMaxWidth().height(8.dp))
            Spacer(Modifier.height(4.dp))
            Text(
                Formatter.formatFileSize(context, p.doneBytes) + tr(" من ", " of ") + Formatter.formatFileSize(context, p.totalBytes),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall
            )
            TextButton(onClick = { DataMover.cancel(context) }) { Text(tr("إيقاف النقل", "Stop moving")) }
        }

        for (w in waiting) {
            Spacer(Modifier.height(8.dp))
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(kindEmoji(w.group.area.kind), fontSize = 24.sp)
                Spacer(Modifier.width(10.dp))
                Column(Modifier.weight(1f)) {
                    Text(
                        w.label + " — " + w.group.area.label,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        fontWeight = FontWeight.Medium
                    )
                    Text(
                        statusOf(w, p) + " • " + Formatter.formatFileSize(context, w.group.bytes),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.bodySmall
                    )
                }
                if (w.needsInstallPermission) {
                    // Android 13+: one switch in the system settings; coming back to the app starts the move
                    Button(onClick = {
                        DataMover.resume(context, w.key)
                        Toast.makeText(context, tr("فعّل «السماح من هذا المصدر» ثم ارجع إلى التطبيق", "Enable “Allow from this source”, then return to the app"), Toast.LENGTH_LONG).show()
                        try {
                            context.startActivity(InstallerObb.settingsIntent(context))
                        } catch (e: Exception) {
                            Toast.makeText(context, tr("تعذّر فتح الإعدادات", "Couldn’t open settings"), Toast.LENGTH_SHORT).show()
                        }
                    }) { Text(tr("السماح", "Allow")) }
                } else if (w.installerNotReady) {
                    TextButton(onClick = { DataMover.resume(context, w.key) }) { Text(tr("تحقق", "Check")) }
                } else if (w.halted) {
                    TextButton(onClick = { DataMover.resume(context, w.key) }) { Text(tr("متابعة", "Continue")) }
                } else if (w.installed && w.needsGrant) {
                    Button(onClick = {
                        granting = w
                        Toast.makeText(
                            context,
                            tr("اختر المجلد الظاهر ثم اضغط «استخدام هذا المجلد»", "Choose the folder shown, then tap “Use this folder”"),
                            Toast.LENGTH_LONG
                        ).show()
                        try {
                            grantLauncher.launch(SafAccess.grantIntent(w.group.area, w.group.pkg))
                        } catch (e: Exception) {
                            granting = null
                        }
                    }) { Text(tr("السماح", "Allow")) }
                }
            }
        }

        if (note != null) {
            Spacer(Modifier.height(8.dp))
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    note,
                    modifier = Modifier.weight(1f),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodyMedium
                )
                TextButton(onClick = { DataMover.clearMessage() }) { Text(tr("حسناً", "OK")) }
            }
        }
    }
}
}
