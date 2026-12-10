// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) MWMods

package com.mwmods.transfer.android

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.text.format.Formatter
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.FileDownload
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.mwmods.transfer.core.BrowserClient

/** "هاتف أندرويد • Chrome": enough for the owner to recognise who is asking to connect. */
internal fun describeUserAgent(ua: String): String {
    val device = when {
        ua.contains("iPhone") -> "iPhone"
        ua.contains("iPad") -> "iPad"
        ua.contains("Android") -> "هاتف أندرويد"
        ua.contains("Windows") -> "حاسوب ويندوز"
        ua.contains("Macintosh") -> "ماك"
        ua.contains("Linux") -> "حاسوب لينكس"
        else -> "جهاز"
    }
    val browser = when {
        ua.contains("Edg/") -> "Edge"
        ua.contains("OPR/") || ua.contains("Opera") -> "Opera"
        ua.contains("Firefox/") -> "Firefox"
        ua.contains("Chrome/") || ua.contains("CriOS/") -> "Chrome"
        ua.contains("Safari/") -> "Safari"
        else -> ""
    }
    return if (browser.isEmpty()) device else "$device • $browser"
}

@Composable
internal fun BrowserHomeScreen(onBack: () -> Unit, onShare: () -> Unit, onShareApp: () -> Unit) {
    val context = LocalContext.current
    val receiveGate = rememberStartGate {
        TransferSession.pendingBrowserFiles = emptyList()
        TransferSession.pendingBrowserUploads = true
        startTransfer(context, TransferService.ACTION_BROWSER)
    }

    Column(Modifier.fillMaxSize()) {
        Row(
            Modifier
                .fillMaxWidth()
                .padding(vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            androidx.compose.material3.IconButton(onClick = onBack) {
                androidx.compose.material3.Icon(
                    imageVector = androidx.compose.material.icons.Icons.AutoMirrored.Filled.ArrowBack,
                    contentDescription = "رجوع"
                )
            }
            Spacer(Modifier.width(4.dp))
            Text("مشاركة عبر المتصفح", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
        }
        Spacer(Modifier.height(8.dp))
        androidx.compose.material3.Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(16.dp),
            colors = androidx.compose.material3.CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f))
        ) {
            Text(
                "ميزة مخصصة للأجهزة التي ليس لديها التطبيق (مثل آيفون، حاسوب، أو جهاز أندرويد آخر): يفتحون صفحة ويب محلية ويتم النقل فوراً بدون إنترنت وبدون تثبيت أي برنامج.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(14.dp)
            )
        }
        Spacer(Modifier.height(20.dp))
        BigAction(
            imageVector = Icons.AutoMirrored.Filled.Send,
            title = "إرسال إلى المتصفح",
            subtitle = "اختر ملفات من هاتفك ليحمّلها الطرف الآخر عبر متصفحه",
            background = MaterialTheme.colorScheme.primary,
            content = MaterialTheme.colorScheme.onPrimary,
            onClick = onShare
        )
        Spacer(Modifier.height(14.dp))
        BigAction(
            imageVector = Icons.Default.FileDownload,
            title = "استلام من المتصفح",
            subtitle = "يفتح الطرف الآخر الصفحة ليرفع ملفاته مباشرة إلى هاتفك",
            background = MaterialTheme.colorScheme.secondary,
            content = MaterialTheme.colorScheme.onSecondary,
            onClick = { receiveGate() }
        )
        Spacer(Modifier.height(14.dp))
        BigAction(
            imageVector = Icons.Default.Share,
            title = "مشاركة التطبيق نفسه",
            subtitle = "أرسل ملف APK لمن يريد تثبيت التطبيق لديه",
            background = MaterialTheme.colorScheme.surfaceVariant,
            content = MaterialTheme.colorScheme.onSurfaceVariant,
            onClick = onShareApp
        )
    }
}

@Composable
internal fun BrowserSharingScreen(s: TransferState.BrowserSharing) {
    // While the page is running the owner can still pick more files to offer (no need to stop and restart).
    var adding by remember { mutableStateOf(false) }
    BackHandler(enabled = adding) { adding = false }
    if (adding) {
        PickScreen(browser = true, onBack = { adding = false }, addMode = true)
    } else {
        BrowserSharingContent(s, onAdd = { adding = true })
    }
}

@Composable
private fun BrowserSharingContent(s: TransferState.BrowserSharing, onAdd: () -> Unit) {
    val context = LocalContext.current
    val wifi = s.wifi
    var step by remember { mutableStateOf(if (wifi != null) 0 else 1) }
    val qrText = if (step == 0 && wifi != null) wifi.toWifiQr() else s.url
    val qr = remember(qrText) { QrCodes.render(qrText).asImageBitmap() }
    val pending = s.devices.filter { it.state == BrowserClient.State.PENDING }
    val connected = s.devices.filter { it.state == BrowserClient.State.APPROVED }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text("🌐", fontSize = 40.sp)
        Text(
            when {
                s.canDownload && s.canUpload -> "المشاركة عبر المتصفح"
                s.canUpload -> "الاستلام من متصفح"
                else -> "الإرسال إلى متصفح"
            },
            style = MaterialTheme.typography.headlineSmall,
            fontWeight = FontWeight.Bold
        )
        Spacer(Modifier.height(12.dp))

        for (device in pending) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .padding(vertical = 6.dp)
                    .clip(RoundedCornerShape(16.dp))
                    .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.14f))
                    .padding(16.dp)
            ) {
                Text("🔔 جهاز يريد الاتصال", fontWeight = FontWeight.Bold)
                Text(describeUserAgent(device.userAgent) + " • " + device.ip, style = MaterialTheme.typography.bodySmall)
                Text("اسمح فقط إذا كان هذا الشخص أمامك الآن", style = MaterialTheme.typography.bodySmall)
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Button(onClick = { TransferSession.decideBrowserDevice(device.id, true) }) { Text("سماح") }
                    OutlinedButton(onClick = { TransferSession.decideBrowserDevice(device.id, false) }) { Text("رفض") }
                }
            }
        }

        if (wifi != null) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                StepButton("١. الشبكة", step == 0) { step = 0 }
                StepButton("٢. الصفحة", step == 1) { step = 1 }
            }
            Spacer(Modifier.height(12.dp))
        }

        Box(Modifier.clip(RoundedCornerShape(20.dp)).background(Color.White).padding(12.dp)) {
            Image(bitmap = qr, contentDescription = "QR", modifier = Modifier.size(240.dp))
        }
        Spacer(Modifier.height(12.dp))

        if (step == 0 && wifi != null) {
            Text(
                "على الجهاز الآخر: افتح الكاميرا وامسح الرمز للاتصال بالشبكة «" + wifi.ssid + "»",
                textAlign = TextAlign.Center
            )
            if (wifi.security != 0) {
                Text(
                    "أو اكتب كلمة المرور يدوياً: \u200E" + wifi.passphrase + "\u200E",
                    style = MaterialTheme.typography.bodySmall,
                    textAlign = TextAlign.Center
                )
            }
            Text(
                "إذا قال الهاتف إن الشبكة بلا إنترنت فاختر البقاء متصلاً. بعد الاتصال اضغط «٢. الصفحة».",
                style = MaterialTheme.typography.bodySmall,
                textAlign = TextAlign.Center
            )
        } else {
            Text("امسح هذا الرمز، أو افتح هذا الرابط في أي متصفح:", textAlign = TextAlign.Center)
            Text(
                "\u200E" + s.url + "\u200E",
                fontWeight = FontWeight.Bold,
                textAlign = TextAlign.Center
            )
            OutlinedButton(onClick = { copyLink(context, s.url) }) { Text("نسخ الرابط") }
        }

        Spacer(Modifier.height(8.dp))
        if (wifi == null) {
            Text(
                "أنت على شبكة واي فاي مشتركة: تأكد أن الجهاز الآخر عليها، وأنك تثق بها لأن الصفحة غير مشفّرة.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
                textAlign = TextAlign.Center
            )
        } else if (wifi.security == 0) {
            Text(
                "الشبكة المؤقتة مفتوحة بلا كلمة سر، فقد يراها من حولك.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
                textAlign = TextAlign.Center
            )
        } else {
            Text(
                "الشبكة المؤقتة محمية بكلمة سر، ولن يدخل أحد إلا بموافقتك.",
                style = MaterialTheme.typography.bodySmall,
                textAlign = TextAlign.Center
            )
        }

        if (connected.isNotEmpty()) {
            Spacer(Modifier.height(16.dp))
            Text("الأجهزة المتصلة (${connected.size})", fontWeight = FontWeight.Bold)
            for (device in connected) {
                Row(
                    Modifier.fillMaxWidth().padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(describeUserAgent(device.userAgent), maxLines = 1)
                        Text(
                            "أُرسل " + Formatter.formatFileSize(context, device.downloadedBytes) +
                                " • استُلم " + Formatter.formatFileSize(context, device.uploadedBytes),
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                    TextButton(onClick = { TransferSession.decideBrowserDevice(device.id, false) }) { Text("قطع") }
                }
            }
        }

        val activity = s.activity
        if (activity != null) {
            Spacer(Modifier.height(8.dp))
            Text(activity, style = MaterialTheme.typography.bodySmall, textAlign = TextAlign.Center)
        }

        Spacer(Modifier.height(20.dp))
        OutlinedButton(onClick = onAdd, modifier = Modifier.fillMaxWidth().height(52.dp)) {
            Text("إضافة ملفات للإرسال")
        }
        // the app itself as one more download on the page (APK files only: not for split installs)
        val appSource = remember { AppShare.browserSource(context) }
        if (appSource != null) {
            Spacer(Modifier.height(8.dp))
            val offered = appSource.relPath in s.offered
            OutlinedButton(
                onClick = { TransferSession.addBrowserFiles(listOf(appSource)) },
                enabled = !offered,
                modifier = Modifier.fillMaxWidth().height(52.dp)
            ) {
                Text(if (offered) "التطبيق متاح للتحميل من الصفحة ✓" else "إضافة التطبيق نفسه للتحميل")
            }
        }
        Spacer(Modifier.height(8.dp))
        Button(onClick = { cancelTransfer(context) }, modifier = Modifier.fillMaxWidth().height(52.dp)) {
            Text("إيقاف المشاركة")
        }
    }
}

@Composable
private fun StepButton(label: String, selected: Boolean, onClick: () -> Unit) {
    if (selected) {
        Button(onClick = onClick) { Text(label) }
    } else {
        OutlinedButton(onClick = onClick) { Text(label) }
    }
}

private fun copyLink(context: Context, url: String) {
    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    clipboard.setPrimaryClip(ClipData.newPlainText("link", url))
    Toast.makeText(context, "تم نسخ الرابط", Toast.LENGTH_SHORT).show()
}
