// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) MWMods

package com.mwmods.transfer.android

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.text.format.Formatter
import android.widget.Toast
import androidx.compose.foundation.background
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
import androidx.compose.material.icons.filled.Language
import androidx.compose.material.icons.filled.PhoneAndroid
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.IntentCompat
import com.mwmods.transfer.core.FileSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/*
 * Receiving files from another app's "Share" button (Files, Gallery, ...).
 * MainActivity hands every Intent to IncomingShare.handle(); the Uris wait here until Root shows
 * ShareChoiceScreen (send through the app, or through a browser page). The files are streamed straight
 * from those Uris by the normal send paths (buildSendGroups / buildBrowserSources), nothing is copied.
 */

internal object IncomingShare {
    private val _pending = MutableStateFlow<List<Uri>>(emptyList())

    /** Files waiting for the user to choose how to send them (empty = nothing shared). */
    val pending: StateFlow<List<Uri>> = _pending.asStateFlow()

    fun clear() {
        _pending.value = emptyList()
    }

    /** Call with every Intent the activity receives (onCreate and onNewIntent). Anything that is not a share is ignored. */
    fun handle(context: Context, intent: Intent?) {
        val share = intent ?: return
        if (share.action != Intent.ACTION_SEND && share.action != Intent.ACTION_SEND_MULTIPLE) return
        // reopened from the Recents screen: that Intent was handled the first time
        if ((share.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) != 0) return

        val uris = extractUris(context, share)
        when {
            uris.isEmpty() ->
                toast(context, tr("لا توجد ملفات في هذه المشاركة", "No files in this share"))
            // a transfer is on screen (QR, progress, browser page...): do not pull it away from the user
            TransferSession.state.value !is TransferState.Idle ->
                toast(context, tr("هناك عملية نقل جارية. أنهِها ثم شارك الملفات من جديد", "A transfer is in progress. Finish it, then share the files again"))
            else -> _pending.value = uris
        }
    }

    /**
     * The files of an ACTION_SEND / ACTION_SEND_MULTIPLE Intent.
     * Only content:// Uris of other apps are accepted: any app can send us an Intent, and a file:// Uri
     * (or one of our own provider) would make this app read its own private files on the sender's behalf.
     */
    private fun extractUris(context: Context, intent: Intent): List<Uri> {
        val found = LinkedHashSet<Uri>()
        if (intent.action == Intent.ACTION_SEND) {
            IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)?.let { found.add(it) }
        } else {
            IntentCompat.getParcelableArrayListExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)?.let { found.addAll(it) }
        }
        // some senders only fill the ClipData
        intent.clipData?.let { clip ->
            for (i in 0 until clip.itemCount) clip.getItemAt(i).uri?.let { found.add(it) }
        }
        val ownAuthority = AppShare.authority(context)
        return found.filter { it.scheme == "content" && it.authority != ownAuthority }
    }

    private fun toast(context: Context, text: String) {
        Toast.makeText(context, text, Toast.LENGTH_LONG).show()
    }
}

internal enum class ShareVia { APP, BROWSER }

/**
 * Shown over everything else (while no transfer is running) when files arrive from "Share":
 * a short summary of the files and the two ways to send them. Both go through the same start-up checks
 * and the same service calls as the normal send screen, so they behave exactly like it.
 */
@Composable
internal fun ShareChoiceScreen(shared: List<Uri>, onCancel: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var via by remember { mutableStateOf(ShareVia.APP) }
    var starting by remember { mutableStateOf(false) }

    // names and sizes for the summary; files whose size cannot be read are left out (they cannot be sent either)
    val files by produceState<List<FileSource>?>(initialValue = null, shared) {
        value = withContext(Dispatchers.IO) { UriFileSource.fromUris(context.contentResolver, shared) }
    }
    val list = files
    LaunchedEffect(list) {
        if (list != null && list.isEmpty()) {
            Toast.makeText(context, tr("تعذّر قراءة الملفات المشاركة", "Couldn’t read the shared files"), Toast.LENGTH_LONG).show()
            IncomingShare.clear()
        }
    }

    fun start(chosen: ShareVia) {
        starting = true
        scope.launch {
            val selection = SendSelection()
            selection.uris = shared
            if (chosen == ShareVia.BROWSER) {
                val sources = withContext(Dispatchers.IO) { buildBrowserSources(context, selection, emptyList()) }
                if (sources.isEmpty()) {
                    starting = false
                    Toast.makeText(context, tr("تعذّر قراءة الملفات المشاركة", "Couldn’t read the shared files"), Toast.LENGTH_SHORT).show()
                } else {
                    TransferSession.pendingBrowserFiles = sources
                    // same as the normal browser share: the other side may also send files back (each device is approved first)
                    TransferSession.pendingBrowserUploads = true
                    startTransfer(context, TransferService.ACTION_BROWSER)
                }
            } else {
                val groups = withContext(Dispatchers.IO) { buildSendGroups(context, selection, emptyList()) }
                if (groups.isEmpty()) {
                    starting = false
                    Toast.makeText(context, tr("تعذّر قراءة الملفات المشاركة", "Couldn’t read the shared files"), Toast.LENGTH_SHORT).show()
                } else {
                    TransferSession.pendingSend = groups
                    startTransfer(context, TransferService.ACTION_SEND)
                }
            }
            // on success the service posts a new state and Root drops the pending files (see Root)
        }
    }

    val gate = rememberStartGate { start(via) }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = onCancel) { Text(tr("إلغاء", "Cancel")) }
            Text(tr("كيف تريد إرسال الملفات؟", "How do you want to send the files?"), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
        }
        Spacer(Modifier.height(12.dp))

        Column(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(16.dp))
                .background(MaterialTheme.colorScheme.surfaceVariant)
                .padding(16.dp)
        ) {
            if (list == null) {
                Text(tr("جارٍ قراءة الملفات…", "Reading files…"), color = MaterialTheme.colorScheme.onSurfaceVariant)
            } else {
                Text(
                    tr("${list.size} ملف • ", "${list.size} files • ") + Formatter.formatFileSize(context, list.sumOf { it.size }),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    fontWeight = FontWeight.Bold
                )
                for (file in list.take(4)) {
                    Text(
                        file.relPath,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.bodySmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                if (list.size > 4) {
                    Text(
                        tr("و ${list.size - 4} أخرى", "and ${list.size - 4} more"),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.bodySmall
                    )
                }
            }
        }
        Spacer(Modifier.height(24.dp))

        BigAction(
            imageVector = Icons.Default.PhoneAndroid,
            title = tr("عبر التطبيق", "Using the app"),
            subtitle = tr("الطرف الآخر لديه التطبيق: يمسح رمز QR", "The other side has the app: they scan a QR code"),
            background = MaterialTheme.colorScheme.primary,
            content = MaterialTheme.colorScheme.onPrimary,
            onClick = {
                if (!starting && !list.isNullOrEmpty()) {
                    via = ShareVia.APP
                    gate()
                }
            }
        )
        Spacer(Modifier.height(16.dp))
        BigAction(
            imageVector = Icons.Default.Language,
            title = tr("عبر المتصفح", "Using the browser"),
            subtitle = tr("الطرف الآخر ليس لديه التطبيق: يفتح صفحة ويب", "The other side doesn’t have the app: they open a web page"),
            background = MaterialTheme.colorScheme.secondary,
            content = MaterialTheme.colorScheme.onSecondary,
            onClick = {
                if (!starting && !list.isNullOrEmpty()) {
                    via = ShareVia.BROWSER
                    gate()
                }
            }
        )
        if (starting) {
            Spacer(Modifier.height(20.dp))
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                Spacer(Modifier.width(12.dp))
                Text(tr("جارٍ التحضير…", "Preparing…"))
            }
        }
    }
}
