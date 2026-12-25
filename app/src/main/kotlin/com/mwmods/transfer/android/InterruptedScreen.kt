// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) MWMods

package com.mwmods.transfer.android

import android.os.SystemClock
import android.text.format.Formatter
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material.icons.filled.Wifi
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay

/**
 * The transfer broke in the middle. Nothing is lost: what already arrived is kept, and the next try carries on from
 * there instead of starting over. The app tries again by itself; "try again now" skips the wait.
 */
@Composable
internal fun InterruptedScreen(s: TransferState.Interrupted) {
    val context = LocalContext.current
    var now by remember(s.nextTryAtMs) { mutableStateOf(SystemClock.elapsedRealtime()) }
    LaunchedEffect(s.nextTryAtMs) {
        while (s.nextTryAtMs > 0L) {
            now = SystemClock.elapsedRealtime()
            delay(500)
        }
    }

    val seconds = if (s.nextTryAtMs > 0L) ((s.nextTryAtMs - now + 999) / 1000).coerceAtLeast(0) else 0L
    val title = when (s.kind) {
        InterruptKind.PEER_LOST -> tr("فُقد الاتصال بالجهاز الآخر", "Lost connection to the other device")
        InterruptKind.MANUAL -> tr("تعذّر إكمال النقل", "Couldn’t complete the transfer")
        InterruptKind.AUTO -> tr("انقطع النقل", "Transfer interrupted")
    }
    val detail = when (s.kind) {
        InterruptKind.PEER_LOST ->
            tr("تأكد أن الواي فاي يعمل وأن الجهازين قريبان من بعضهما. التطبيق يبحث عن الجهاز الآخر، وسيُكمل النقل ", "Make sure Wi-Fi is on and the two devices are close. The app is looking for the other device and will ") +
                tr("تلقائياً من حيث توقف.", "resume automatically where it stopped.")
        InterruptKind.MANUAL ->
            tr("ما وصل حتى الآن محفوظ. اضغط «إعادة المحاولة» ليُكمل من حيث توقف.", "Everything received so far is saved. Tap “Retry” to resume where it stopped.")
        InterruptKind.AUTO ->
            if (s.nextTryAtMs > 0L) {
                val tries = if (s.maxAttempts > 0) tr(" (المحاولة ${s.attempt} من ${s.maxAttempts})", " (attempt ${s.attempt} of ${s.maxAttempts})") else ""
                tr("ستُعاد المحاولة تلقائياً خلال $seconds ثانية$tries", "Retrying automatically in $seconds s$tries")
            } else {
                tr("جارٍ إعادة المحاولة…", "Retrying…")
            }
    }
    val fraction = if (s.totalBytes > 0) (s.doneBytes.toFloat() / s.totalBytes).coerceIn(0f, 1f) else 0f

    Column(
        Modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp, vertical = 20.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Icon(
            if (s.kind == InterruptKind.PEER_LOST) Icons.Filled.Wifi else Icons.Filled.Warning,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.error,
            modifier = Modifier.size(56.dp)
        )
        Spacer(Modifier.height(14.dp))
        Text(title, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold, textAlign = TextAlign.Center)
        Spacer(Modifier.height(10.dp))
        Text(
            detail,
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center
        )
        if (s.reason.isNotBlank()) {
            Spacer(Modifier.height(6.dp))
            Text(
                tr("السبب: ", "Reason: ") + s.reason,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center
            )
        }

        if (s.totalBytes > 0) {
            Spacer(Modifier.height(22.dp))
            LinearProgressIndicator(
                progress = fraction,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(10.dp)
                    .clip(RoundedCornerShape(5.dp)),
                color = MaterialTheme.colorScheme.primary,
                trackColor = MaterialTheme.colorScheme.surfaceVariant
            )
            Spacer(Modifier.height(8.dp))
            Text(
                tr("وصل ", "Received ") + Formatter.formatFileSize(context, s.doneBytes) + tr(" من ", " of ") +
                    Formatter.formatFileSize(context, s.totalBytes) + tr(" — يُكمل من هنا", " — resumes from here"),
                style = MaterialTheme.typography.bodyMedium,
                textAlign = TextAlign.Center
            )
        }

        if (s.kind == InterruptKind.PEER_LOST || (s.kind == InterruptKind.AUTO && s.nextTryAtMs == 0L)) {
            Spacer(Modifier.height(18.dp))
            CircularProgressIndicator(Modifier.size(28.dp), strokeWidth = 3.dp)
        }

        Spacer(Modifier.height(28.dp))
        if (s.kind != InterruptKind.PEER_LOST) {
            Button(
                onClick = { TransferSession.retryNow() },
                modifier = Modifier.fillMaxWidth().height(52.dp),
                shape = RoundedCornerShape(16.dp)
            ) {
                Text(
                    if (s.kind == InterruptKind.MANUAL) tr("إعادة المحاولة", "Retry") else tr("إعادة المحاولة الآن", "Retry now"),
                    fontWeight = FontWeight.Bold
                )
            }
            Spacer(Modifier.height(10.dp))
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
