// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) MWMods

package com.mwmods.transfer.android

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import java.io.IOException

/**
 * An app that arrived: its real name, version and icon (they came with it), and one button that follows what
 * happens: install -> installing... -> open, or -> try again with the reason when the install did not work.
 */
@Composable
internal fun ReceivedAppCard(app: ReceivedApp) {
    val context = LocalContext.current
    val (action, state) = rememberAppAction(app.packageName, app.versionCode)

    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f))
    ) {
        Row(
            Modifier.fillMaxWidth().padding(12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            AppIcon(app.packageName, Modifier.size(46.dp), embedded = app.icon)
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(app.label, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(
                    (app.versionName?.takeIf { it.isNotBlank() }?.let { tr("الإصدار $it • ", "Version $it • ") } ?: "") + app.packageName,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                when {
                    state is InstallState.Failed ->
                        Text(state.reason, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.error)
                    state is InstallState.Installed ->
                        Text(tr("تم التثبيت بنجاح", "Installed successfully"), style = MaterialTheme.typography.labelMedium, color = Color(0xFF10B981))
                    action == AppAction.UPDATE ->
                        Text(tr("نسخة أقدم مثبتة على جهازك", "An older version is installed on your device"), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                    action == AppAction.OPEN ->
                        Text(tr("مثبّت على جهازك", "Installed on your device"), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            Spacer(Modifier.width(8.dp))
            AppActionButton(
                action,
                onClick = {
                    when (action) {
                        AppAction.OPEN -> AppStatus.open(context, app.packageName)
                        AppAction.INSTALLING -> Unit
                        AppAction.INSTALL, AppAction.UPDATE, AppAction.RETRY ->
                            AppInstalls.start(context, app.packageName) { installer ->
                                if (app.apkFiles.isEmpty() || app.apkFiles.any { !it.isFile }) {
                                    throw IOException(tr("ملفات التطبيق لم تعد موجودة على الجهاز، استلمه مرة أخرى", "The app files are no longer on the device, receive it again"))
                                }
                                installer.install(app.apkFiles, app.packageName)
                            }
                    }
                }
            )
        }
    }
}
