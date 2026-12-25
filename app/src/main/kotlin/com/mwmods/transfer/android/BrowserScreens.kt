// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) MWMods

package com.mwmods.transfer.android

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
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
        ua.contains("Android") -> tr("هاتف أندرويد", "Android phone")
        ua.contains("Windows") -> tr("حاسوب ويندوز", "Windows PC")
        ua.contains("Macintosh") -> tr("ماك", "Mac")
        ua.contains("Linux") -> tr("حاسوب لينكس", "Linux PC")
        else -> tr("جهاز", "Device")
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
                    contentDescription = tr("رجوع", "Back")
                )
            }
            Spacer(Modifier.width(4.dp))
            Text(tr("مشاركة عبر المتصفح", "Share via browser"), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
        }
        Spacer(Modifier.height(8.dp))
        androidx.compose.material3.Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(16.dp),
            colors = androidx.compose.material3.CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f))
        ) {
            Text(
                tr("ميزة مخصصة للأجهزة التي ليس لديها التطبيق (مثل آيفون، حاسوب، أو جهاز أندرويد آخر): يفتحون صفحة ويب محلية ويتم النقل فوراً بدون إنترنت وبدون تثبيت أي برنامج.", "For devices without the app (iPhone, computer or another Android): they open a local web page and the transfer happens right away, with no internet and nothing to install."),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(14.dp)
            )
        }
        Spacer(Modifier.height(20.dp))
        BigAction(
            imageVector = Icons.AutoMirrored.Filled.Send,
            title = tr("إرسال إلى المتصفح", "Send to browser"),
            subtitle = tr("اختر ملفات من هاتفك ليحمّلها الطرف الآخر عبر متصفحه", "Pick files on your phone for the other side to download in their browser"),
            background = MaterialTheme.colorScheme.primary,
            content = MaterialTheme.colorScheme.onPrimary,
            onClick = onShare
        )
        Spacer(Modifier.height(14.dp))
        BigAction(
            imageVector = Icons.Default.FileDownload,
            title = tr("استلام من المتصفح", "Receive from browser"),
            subtitle = tr("يفتح الطرف الآخر الصفحة ليرفع ملفاته مباشرة إلى هاتفك", "The other side opens the page and uploads files straight to your phone"),
            background = MaterialTheme.colorScheme.secondary,
            content = MaterialTheme.colorScheme.onSecondary,
            onClick = { receiveGate() }
        )
        Spacer(Modifier.height(14.dp))
        BigAction(
            imageVector = Icons.Default.Share,
            title = tr("مشاركة التطبيق نفسه", "Share the app itself"),
            subtitle = tr("أرسل ملف APK لمن يريد تثبيت التطبيق لديه", "Send the APK file to anyone who wants to install the app"),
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
                s.canDownload && s.canUpload -> tr("المشاركة عبر المتصفح", "Sharing via browser")
                s.canUpload -> tr("الاستلام من متصفح", "Receiving from a browser")
                else -> tr("الإرسال إلى متصفح", "Sending to a browser")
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
                Text(tr("🔔 جهاز يريد الاتصال", "🔔 A device wants to connect"), fontWeight = FontWeight.Bold)
                Text(describeUserAgent(device.userAgent) + " • " + device.ip, style = MaterialTheme.typography.bodySmall)
                Text(tr("اسمح فقط إذا كان هذا الشخص أمامك الآن", "Allow only if this person is in front of you now"), style = MaterialTheme.typography.bodySmall)
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Button(onClick = { TransferSession.decideBrowserDevice(device.id, true) }) { Text(tr("سماح", "Allow")) }
                    OutlinedButton(onClick = { TransferSession.decideBrowserDevice(device.id, false) }) { Text(tr("رفض", "Reject")) }
                }
            }
        }

        if (wifi != null) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                StepButton(tr("١. الشبكة", "1. Network"), step == 0) { step = 0 }
                StepButton(tr("٢. الصفحة", "2. Page"), step == 1) { step = 1 }
            }
            Spacer(Modifier.height(12.dp))
        }

        Box(Modifier.clip(RoundedCornerShape(20.dp)).background(Color.White).padding(12.dp)) {
            Image(bitmap = qr, contentDescription = "QR", modifier = Modifier.size(240.dp))
        }
        Spacer(Modifier.height(12.dp))

        if (step == 0 && wifi != null) {
            Text(
                tr("على الجهاز الآخر: افتح الكاميرا وامسح الرمز للاتصال بالشبكة «", "On the other device: open the camera and scan the code to join the network “") + wifi.ssid + tr("»", "”"),
                textAlign = TextAlign.Center
            )
            if (wifi.security != 0) {
                Text(
                    tr("أو اكتب كلمة المرور يدوياً: \u200E", "Or type the password manually: \u200E") + wifi.passphrase + "\u200E",
                    style = MaterialTheme.typography.bodySmall,
                    textAlign = TextAlign.Center
                )
            }
            Text(
                tr("إذا قال الهاتف إن الشبكة بلا إنترنت فاختر البقاء متصلاً. بعد الاتصال اضغط «٢. الصفحة».", "If the phone says the network has no internet, choose to stay connected. After connecting, tap “2. Page”."),
                style = MaterialTheme.typography.bodySmall,
                textAlign = TextAlign.Center
            )
        } else {
            Text(tr("امسح هذا الرمز، أو افتح هذا الرابط في أي متصفح:", "Scan this code, or open this link in any browser:"), textAlign = TextAlign.Center)
            Text(
                "\u200E" + s.url + "\u200E",
                fontWeight = FontWeight.Bold,
                textAlign = TextAlign.Center
            )
            OutlinedButton(onClick = { copyLink(context, s.url) }) { Text(tr("نسخ الرابط", "Copy link")) }
        }

        if (step == 1) {
            Spacer(Modifier.height(12.dp))
            ReachStatus(s)
        }

        Spacer(Modifier.height(8.dp))
        if (wifi == null) {
            Text(
                tr("أنت على شبكة واي فاي مشتركة: تأكد أن الجهاز الآخر عليها، وأنك تثق بها لأن الصفحة غير مشفّرة.", "You are on a shared Wi-Fi network: make sure the other device is on it and that you trust it, because the page is not encrypted."),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
                textAlign = TextAlign.Center
            )
        } else if (wifi.security == 0) {
            Text(
                tr("الشبكة المؤقتة مفتوحة بلا كلمة سر، فقد يراها من حولك.", "The temporary network is open with no password, so people nearby may see it."),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
                textAlign = TextAlign.Center
            )
        } else {
            Text(
                tr("الشبكة المؤقتة محمية بكلمة سر، ولن يدخل أحد إلا بموافقتك.", "The temporary network is password protected, and no one gets in without your approval."),
                style = MaterialTheme.typography.bodySmall,
                textAlign = TextAlign.Center
            )
        }

        if (connected.isNotEmpty()) {
            Spacer(Modifier.height(16.dp))
            Text(tr("الأجهزة المتصلة (${connected.size})", "Connected devices (${connected.size})"), fontWeight = FontWeight.Bold)
            for (device in connected) {
                Row(
                    Modifier.fillMaxWidth().padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(describeUserAgent(device.userAgent), maxLines = 1)
                        Text(
                            tr("أُرسل ", "Sent ") + Formatter.formatFileSize(context, device.downloadedBytes) +
                                tr(" • استُلم ", " • Received ") + Formatter.formatFileSize(context, device.uploadedBytes),
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                    TextButton(onClick = { TransferSession.decideBrowserDevice(device.id, false) }) { Text(tr("قطع", "Disconnect")) }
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
            Text(tr("إضافة ملفات للإرسال", "Add files to send"))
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
                Text(if (offered) tr("التطبيق متاح للتحميل من الصفحة ✓", "The app can be downloaded from the page ✓") else tr("إضافة التطبيق نفسه للتحميل", "Add the app itself for download"))
            }
        }
        Spacer(Modifier.height(8.dp))
        Button(onClick = { cancelTransfer(context) }, modifier = Modifier.fillMaxWidth().height(52.dp)) {
            Text(tr("إيقاف المشاركة", "Stop sharing"))
        }
    }
}

/**
 * Tells the owner whether anything from the other device has reached this phone at all. "Nothing yet" means the
 * network between the two devices (or a block in the system) is the problem, not the page or the approval step;
 * the checklist below lists the usual causes, starting with the likeliest.
 */
@Composable
private fun ReachStatus(s: TransferState.BrowserSharing) {
    val context = LocalContext.current
    var help by remember { mutableStateOf(false) }
    val nothing = s.reached.isEmpty()

    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(
                if (nothing) MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f)
                else MaterialTheme.colorScheme.primary.copy(alpha = 0.10f)
            )
            .padding(14.dp)
    ) {
        if (nothing) {
            Text(tr("⏳ لم يصل أي اتصال إلى هذا الهاتف بعد", "⏳ No connection has reached this phone yet"), fontWeight = FontWeight.Bold)
            Text(
                tr("عندما يفتح الجهاز الآخر الرابط يظهر عنوانه هنا. إن بقي هذا السطر كما هو بعد فتح الرابط فالمشكلة في الشبكة بين الجهازين وليست في الصفحة.", "When the other device opens the link, its address appears here. If this line stays the same after opening the link, the problem is the network between the two devices, not the page."),
                style = MaterialTheme.typography.bodySmall
            )
        } else {
            Text(
                tr("✓ وصل اتصال من: ", "✓ Connection received from: ") + s.reached.joinToString(tr("، ", ", ")) { "\u200E" + it + "\u200E" },
                fontWeight = FontWeight.Bold
            )
            if (s.devices.isEmpty()) {
                Text(
                    tr("ولا يوجد الآن جهاز متصل أو ينتظر موافقتك. إن كنت تتوقع ظهور طلب دخول فتأكد أن الرابط مفتوح كاملاً بما فيه جزؤه الأخير، وأن المتصفح لم يعرض تحذيراً.", "No device is connected or waiting for your approval right now. If you expect a request, make sure the whole link is open, including its last part, and that the browser showed no warning."),
                    style = MaterialTheme.typography.bodySmall
                )
            }
        }
        val iface = s.iface
        if (iface != null) {
            Text(tr("الشبكة المستخدمة: \u200E$iface\u200E", "Network in use: \u200E$iface\u200E"), style = MaterialTheme.typography.bodySmall)
        }

        if (nothing) {
            if (s.altUrls.isNotEmpty()) {
                Spacer(Modifier.height(8.dp))
                Text(tr("لهذا الهاتف عناوين أخرى، جرّبها إن لم يفتح الرابط الأول:", "This phone has other addresses, try them if the first link doesn’t open:"), style = MaterialTheme.typography.bodySmall)
                for (url in s.altUrls) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            "\u200E" + url + "\u200E",
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.weight(1f)
                        )
                        TextButton(onClick = { copyLink(context, url) }) { Text(tr("نسخ", "Copy")) }
                    }
                }
            }

            TextButton(onClick = { help = !help }) {
                Text(if (help) tr("إخفاء خطوات الحل", "Hide troubleshooting steps") else tr("الصفحة لا تفتح؟ جرّب هذه الخطوات", "Page won’t open? Try these steps"))
            }
            if (help) {
                val steps = ArrayList<String>()
                steps.add(tr("تأكد أن الجهازين على شبكة الواي فاي نفسها (أو أن الجهاز الآخر متصل بنقطة اتصال هذا الهاتف).", "Make sure both devices are on the same Wi-Fi (or the other device is connected to this phone’s hotspot)."))
                steps.add(tr("في الجهاز الآخر: أغلق بيانات الهاتف وأي VPN أو DNS خاص. إن كانت الشبكة بلا إنترنت فبعض الهواتف ترسل المتصفح عبر البيانات بدل الواي فاي فلا يصل إلى هنا أبداً.", "On the other device: turn off mobile data and any VPN or private DNS. If the network has no internet, some phones send the browser over mobile data instead of Wi-Fi, so it never gets here."))
                steps.add(tr("اكتب الرابط كاملاً بما فيه الجزء الأخير منه، أو الأسهل: انسخه وأرسله للجهاز الآخر، أو امسح رمز QR.", "Type the whole link including its last part, or easier: copy it and send it to the other device, or scan the QR code."))
                if (Build.VERSION.SDK_INT >= 37) {
                    steps.add(tr("أندرويد 17 قد يحجب الاتصال بالشبكة المحلية: افتح إعدادات التطبيق ← الأذونات، وفعّل «الأجهزة القريبة» أو «الشبكة المحلية» إن ظهرت.", "Android 17 may block local network access: open the app’s settings → Permissions, and enable “Nearby devices” or “Local network” if shown."))
                }
                steps.add(tr("بعض الراوترات تمنع الأجهزة من رؤية بعضها («عزل العملاء» أو «شبكة الضيوف»). جرّب شبكة أخرى أو شغّل نقطة اتصال هذا الهاتف ووصّل الجهاز الآخر بها.", "Some routers stop devices from seeing each other (“client isolation” or “guest network”). Try another network, or turn on this phone’s hotspot and connect the other device to it."))
                steps.add(tr("أبقِ هذه الشاشة مفتوحة والهاتف مستيقظاً أثناء الاتصال.", "Keep this screen open and the phone awake while connected."))
                for (line in steps) {
                    Text("• $line", style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(vertical = 2.dp))
                }
                OutlinedButton(onClick = { context.startActivity(WifiHelper.appSettingsIntent(context)) }) {
                    Text(tr("فتح إعدادات التطبيق", "Open app settings"))
                }
            }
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
    Toast.makeText(context, tr("تم نسخ الرابط", "Link copied"), Toast.LENGTH_SHORT).show()
}
