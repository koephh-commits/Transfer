// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) MWMods

package com.mwmods.transfer.android

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.text.format.Formatter
import android.widget.Toast
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.background
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Bluetooth
import androidx.compose.material.icons.filled.Language
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import com.mwmods.transfer.core.FileSource
import com.mwmods.transfer.core.JavaFileSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Sharing the app itself with someone who does not have it: the installed APK is offered through the
 * browser page (same machinery as "send to a browser") or handed to Bluetooth / any share target.
 */
internal object AppShare {
    private const val APK_MIME = "application/vnd.android.package-archive"

    /** FileProvider authority declared in the manifest. */
    fun authority(context: Context): String = context.packageName + ".files"

    private fun apkFile(context: Context): File = File(context.applicationInfo.sourceDir)

    /** An app installed from split APKs (app bundle) has no single installable file. A normal Gradle build does. */
    fun isShareable(context: Context): Boolean =
        context.applicationInfo.splitSourceDirs.isNullOrEmpty() && apkFile(context).isFile

    /** "<app name>.apk": what the other person sees as the file name. */
    fun fileName(context: Context): String = AndroidDestinationResolver.folderName(context) + ".apk"

    fun sizeBytes(context: Context): Long = apkFile(context).length()

    /** The APK as a download for the browser page, or null when it cannot be shared as one file. */
    fun browserSource(context: Context): FileSource? =
        if (isShareable(context)) JavaFileSource(apkFile(context), fileName(context)) else null

    fun hasBluetooth(context: Context): Boolean =
        context.packageManager.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH)

    /** Copies the APK into the cache and returns a content:// Uri other apps may read. Slow: run off the main thread. */
    fun stageForSharing(context: Context): Uri {
        val dir = File(context.cacheDir, "share")
        dir.mkdirs()
        dir.listFiles()?.forEach { it.delete() }   // keep a single copy
        val target = File(dir, fileName(context))
        apkFile(context).inputStream().use { input -> target.outputStream().use { output -> input.copyTo(output) } }
        return FileProvider.getUriForFile(context, authority(context), target)
    }

    private fun sendIntent(uri: Uri): Intent {
        val intent = Intent(Intent.ACTION_SEND)
            .setType(APK_MIME)
            .putExtra(Intent.EXTRA_STREAM, uri)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        intent.clipData = ClipData.newRawUri("", uri)
        return intent
    }

    /** Package of the system Bluetooth share target, if this phone has one. */
    private fun bluetoothPackage(context: Context): String? =
        context.packageManager.queryIntentActivities(Intent(Intent.ACTION_SEND).setType(APK_MIME), 0)
            .map { it.activityInfo.packageName }
            .firstOrNull { it.contains("bluetooth", ignoreCase = true) }

    /** Opens the Bluetooth share dialog (it offers to switch Bluetooth on and pick the device). False = not possible here. */
    fun sendViaBluetooth(context: Context, uri: Uri): Boolean {
        val pkg = bluetoothPackage(context) ?: return false
        return try {
            context.grantUriPermission(pkg, uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            context.startActivity(sendIntent(uri).setPackage(pkg))
            true
        } catch (e: ActivityNotFoundException) {
            false
        } catch (e: SecurityException) {
            false
        }
    }

    /** The system share sheet (Nearby Share, messaging apps, ...). */
    fun shareWithAnyApp(context: Context, uri: Uri): Boolean = try {
        val chooser = Intent.createChooser(sendIntent(uri), tr("مشاركة التطبيق", "Share the app"))
        // this app now accepts shared files too (MainActivity): do not offer it its own APK
        chooser.putExtra(Intent.EXTRA_EXCLUDE_COMPONENTS, arrayOf(ComponentName(context, MainActivity::class.java)))
        context.startActivity(chooser)
        true
    } catch (e: ActivityNotFoundException) {
        false
    }
}

@Composable
internal fun ShareAppScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val shareable = remember { AppShare.isShareable(context) }
    val bluetoothOk = remember { AppShare.hasBluetooth(context) }
    var busy by remember { mutableStateOf(false) }

    // same start-up checks as "send to a browser": hotspot permissions, location switch
    val browserGate = rememberStartGate {
        val source = AppShare.browserSource(context)
        if (source != null) {
            TransferSession.pendingBrowserFiles = listOf(source)
            TransferSession.pendingBrowserUploads = false
            startTransfer(context, TransferService.ACTION_BROWSER)
        }
    }

    fun stageAndShare(action: (Uri) -> Boolean, failure: String) {
        if (busy) return
        busy = true
        scope.launch {
            val uri = runCatching { withContext(Dispatchers.IO) { AppShare.stageForSharing(context) } }.getOrNull()
            busy = false
            if (uri == null) {
                Toast.makeText(context, tr("تعذّر تجهيز ملف التطبيق", "Couldn’t prepare the app file"), Toast.LENGTH_LONG).show()
            } else if (!action(uri)) {
                Toast.makeText(context, failure, Toast.LENGTH_LONG).show()
            }
        }
    }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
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
            Text(tr("مشاركة التطبيق", "Share the app"), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
        }
        Spacer(Modifier.height(8.dp))
        androidx.compose.material3.Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(16.dp),
            colors = androidx.compose.material3.CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f))
        ) {
            Column(Modifier.padding(14.dp)) {
                Text(
                    tr("أرسل التطبيق نفسه لأي شخص ليس معه: يحمّله فوراً من صفحة ويب، أو تبعثه له بالبلوتوث، ثم يثبّته على هاتفه.", "Send the app itself to anyone who doesn’t have it: they download it from a web page or receive it over Bluetooth, then install it."),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                if (shareable) {
                    Spacer(Modifier.height(4.dp))
                    Text(
                        tr("حجم ملف التثبيت (APK): ", "Install file (APK) size: ") + Formatter.formatFileSize(context, AppShare.sizeBytes(context)),
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
            }
        }
        Spacer(Modifier.height(18.dp))

        if (!shareable) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(16.dp))
                    .background(MaterialTheme.colorScheme.error.copy(alpha = 0.12f))
                    .padding(16.dp)
            ) {
                Text(tr("لا يمكن مشاركة هذا التثبيت", "This installation can’t be shared"), fontWeight = FontWeight.Bold)
                Text(
                    tr("التطبيق مثبّت من ملفات مقسّمة، فلا يوجد منه ملف واحد قابل للتثبيت على جهاز آخر. ", "The app was installed from split files, so there is no single file that can be installed on another device. ") +
                        tr("ثبّت النسخة العادية (APK واحد) لتتمكن من مشاركتها.", "Install the regular version (single APK) to be able to share it."),
                    style = MaterialTheme.typography.bodySmall
                )
            }
            return@Column
        }

        BigAction(
            imageVector = Icons.Default.Language,
            title = tr("عبر المتصفح", "Using the browser"),
            subtitle = tr("يفتح الطرف الآخر صفحة ويب ويحمّل منها التطبيق", "The other side opens a web page and downloads the app"),
            background = MaterialTheme.colorScheme.primary,
            content = MaterialTheme.colorScheme.onPrimary,
            onClick = { browserGate() }
        )
        Spacer(Modifier.height(16.dp))
        if (bluetoothOk) {
            BigAction(
                imageVector = Icons.Default.Bluetooth,
                title = tr("عبر البلوتوث", "Via Bluetooth"),
                subtitle = if (busy) tr("جارٍ تجهيز الملف…", "Preparing the file…") else tr("اختر الجهاز القريب وسيصله الملف مباشرة", "Choose the nearby device and the file goes straight to it"),
                background = MaterialTheme.colorScheme.secondary,
                content = MaterialTheme.colorScheme.onSecondary,
                onClick = {
                    stageAndShare(
                        { uri -> AppShare.sendViaBluetooth(context, uri) },
                        tr("تعذّر فتح البلوتوث على هذا الجهاز", "Couldn’t open Bluetooth on this device")
                    )
                }
            )
            Spacer(Modifier.height(8.dp))
        }
        TextButton(
            onClick = {
                stageAndShare({ uri -> AppShare.shareWithAnyApp(context, uri) }, tr("لا يوجد تطبيق للمشاركة", "No app available for sharing"))
            },
            modifier = Modifier.align(Alignment.CenterHorizontally)
        ) { Text(tr("طرق أخرى (واتساب، المشاركة القريبة…)", "Other ways (WhatsApp, Nearby Share…)")) }

        Spacer(Modifier.height(12.dp))
        Text(
            tr("بعد وصول الملف سيطلب هاتف الطرف الآخر السماح بتثبيت التطبيقات من هذا المصدر؛ يوافق مرة واحدة ثم يفتح الملف.", "After the file arrives, the other phone will ask to allow installs from this source; they approve once, then open the file."),
            style = MaterialTheme.typography.bodySmall
        )
    }
}
