// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) MWMods

package com.mwmods.transfer.android

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import com.mwmods.transfer.R

/*
 * "About the app": developer info and a WhatsApp contact link, as a bottom sheet over the home screen.
 * Same content and look as the About sheet in Vid2Audio (monogram, name, handle, bio, version, contact row,
 * copyright), drawn in this app's own theme so it follows light/dark. Opened from AboutButton on the home header.
 */

private const val DEVELOPER_MONOGRAM = "MW"
private const val DEVELOPER_NAME = "MØ⁷ÆmĒd WĀrd"
private const val DEVELOPER_HANDLE = "MWMods"
private val DEVELOPER_BIO: String get() = tr("شغوف بتطوير تطبيقات الويب والأندرويد، وأبني أدوات عملية بسيطة تحل مشاكل حقيقية.", "I enjoy building web and Android apps, and I make simple, practical tools that solve real problems.")
private const val DEVELOPER_WHATSAPP_USERNAME = "@Mohamed_ward505"

/** The round info button on the home header, next to the theme button and drawn like it. */
@Composable
internal fun AboutButton(onClick: () -> Unit, modifier: Modifier = Modifier) {
    val label = tr("حول البرنامج", "About")
    Surface(
        modifier = modifier
            .size(42.dp)
            .clip(CircleShape)
            .clickable(role = Role.Button, onClick = onClick)
            .semantics { contentDescription = label },
        shape = CircleShape,
        color = MaterialTheme.colorScheme.surfaceVariant,
        tonalElevation = 2.dp
    ) {
        Box(contentAlignment = Alignment.Center) {
            Icon(
                imageVector = Icons.Outlined.Info,
                contentDescription = label,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(22.dp)
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun AboutSheet(onDismiss: () -> Unit) {
    val context = LocalContext.current
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val year = remember { java.util.Calendar.getInstance().get(java.util.Calendar.YEAR) }
    // from the installed package, not BuildConfig: the script that builds the APK does not generate BuildConfig
    val versionName = remember {
        runCatching { context.packageManager.getPackageInfo(context.packageName, 0).versionName }.getOrNull()
    }

    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheetState) {
        // the sheet is its own window and may not inherit the forced RTL of the main content, so say it again here
        CompositionLocalProvider(LocalLayoutDirection provides appDirection) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(start = 24.dp, end = 24.dp, bottom = 24.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                // --- Developer monogram ---
                Box(
                    Modifier
                        .size(88.dp)
                        .clip(CircleShape)
                        .background(
                            Brush.linearGradient(
                                listOf(Color(0xFF38BDF8), Color(0xFF0284C7), Color(0xFF2563EB))
                            )
                        ),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        DEVELOPER_MONOGRAM,
                        color = Color.White,
                        fontSize = 34.sp,
                        fontFamily = FontFamily.Serif,
                        fontStyle = FontStyle.Italic,
                        fontWeight = FontWeight.Bold,
                        letterSpacing = (-0.08).em
                    )
                }

                Spacer(Modifier.height(16.dp))

                // --- Name and handle ---
                Text(
                    DEVELOPER_NAME,
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    DEVELOPER_HANDLE,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.primary
                )

                // --- Short bio ---
                Spacer(Modifier.height(16.dp))
                Text(
                    DEVELOPER_BIO,
                    modifier = Modifier.fillMaxWidth(),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center
                )

                // --- App version ---
                if (!versionName.isNullOrBlank()) {
                    Spacer(Modifier.height(8.dp))
                    Text(
                        tr("الإصدار $versionName", "Version $versionName"),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                Box(
                    Modifier
                        .padding(top = 24.dp, bottom = 16.dp)
                        .fillMaxWidth()
                        .height(1.dp)
                        .background(MaterialTheme.colorScheme.outlineVariant)
                )

                // --- Contact row ---
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(16.dp))
                        .clickable(role = Role.Button) { openWhatsapp(context, DEVELOPER_WHATSAPP_USERNAME) }
                        .padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_whatsapp),
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.size(22.dp)
                    )
                    Spacer(Modifier.width(16.dp))
                    Column(Modifier.weight(1f)) {
                        Text(
                            tr("واتساب", "WhatsApp"),
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        // a username reads left-to-right even inside an Arabic line, but stays on the start side
                        Text(
                            DEVELOPER_WHATSAPP_USERNAME,
                            modifier = Modifier.fillMaxWidth(),
                            style = MaterialTheme.typography.bodySmall.copy(
                                textDirection = TextDirection.Ltr,
                                textAlign = TextAlign.Right
                            ),
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Spacer(Modifier.width(8.dp))
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.ArrowForward,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(18.dp)
                    )
                }

                // --- Copyright ---
                Spacer(Modifier.height(24.dp))
                Text(
                    tr("© $year MWMods — برنامج حر (GPL-3.0)", "© $year MWMods — Free software (GPL-3.0)"),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

/** Opens a WhatsApp chat straight with this username (`https://wa.me/<username>`); a leading "@" is dropped first. */
private fun openWhatsapp(context: Context, rawUsername: String) {
    val username = rawUsername.trim().removePrefix("@")
    try {
        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://wa.me/${Uri.encode(username)}")))
    } catch (_: Exception) {
        Toast.makeText(context, tr("تعذّر فتح واتساب", "Couldn’t open WhatsApp"), Toast.LENGTH_SHORT).show()
    }
}
