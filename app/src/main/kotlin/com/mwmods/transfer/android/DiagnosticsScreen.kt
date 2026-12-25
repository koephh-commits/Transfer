// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) MWMods

package com.mwmods.transfer.android

import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.widget.Toast
import androidx.compose.foundation.background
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
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/*
 * "Why did the app close?": the notes kept by CrashLog, to read, copy and share (settings -> diagnostics).
 */

/** Shown on the home screen after the app ended abruptly the last time. */
@Composable
internal fun CrashBanner(onOpen: () -> Unit, onDismiss: () -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.7f))
    ) {
        Column(Modifier.padding(14.dp)) {
            Text(
                tr("أُغلق التطبيق بشكل غير متوقع في المرة السابقة", "The app closed unexpectedly last time"),
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onErrorContainer
            )
            Spacer(Modifier.height(2.dp))
            Text(
                tr("سجّل التطبيق ما حدث. اعرضه وانسخه لمعرفة السبب.", "The app recorded what happened. View and copy it to find the cause."),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onErrorContainer
            )
            Row {
                TextButton(onClick = onOpen) { Text(tr("عرض السبب", "Show cause")) }
                TextButton(onClick = onDismiss) { Text(tr("تجاهل", "Dismiss")) }
            }
        }
    }
}

@Composable
internal fun DiagnosticsScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    var log by remember { mutableStateOf(CrashLog.read(context)) }
    val system = remember { CrashLog.systemExitReasons(context) }
    // the user is looking at it now: the banner on the home screen is not needed any more
    LaunchedEffect(Unit) { CrashLog.markSeen(context) }

    /** Everything, as one text: what is sent to whoever fixes the problem. */
    fun report(): String {
        val builder = StringBuilder()
        builder.append(CrashLog.environment(context)).append("\n\n")
        builder.append(tr("── سجل النظام لأسباب الإغلاق ──\n", "── System log of close reasons ──\n"))
        builder.append(system ?: tr("غير متاح (أندرويد أقل من 11)", "Not available (Android below 11)")).append("\n\n")
        builder.append(tr("── سجل التطبيق ──\n", "── App log ──\n"))
        builder.append(if (log.isBlank()) tr("لا توجد أعطال مسجّلة.", "No crashes recorded.") else log)
        return builder.toString().takeLast(60_000)
    }

    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(bottom = 24.dp)
    ) {
        Row(
            Modifier
                .fillMaxWidth()
                .padding(vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(onClick = onBack) {
                Icon(imageVector = Icons.AutoMirrored.Filled.ArrowBack, contentDescription = tr("رجوع", "Back"))
            }
            Spacer(Modifier.width(4.dp))
            Text(
                tr("سجل الأعطال وأسباب الإغلاق", "Crash and close-reason log"),
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold
            )
        }

        Spacer(Modifier.height(8.dp))
        InfoCard(
            tr("كيف تقرأ هذه الصفحة؟", "How to read this page?"),
            tr("• «انهيار»: خطأ برمجي داخل التطبيق نفسه. انسخ السجل وأرسله ليُصلَح.\n", "• “Crash”: a code error inside the app itself. Copy the log and send it so it can be fixed.\n") +
                tr("• «إغلاق مفاجئ بدون خطأ برمجي»: أنهى النظام أو المستخدم العملية بدون خطأ في الكود. الأسباب الشائعة: ", "• “Sudden close without a code error”: the system or the user ended the process with no error in the code. Common causes: ") +
                tr("نقص الذاكرة (الهواتف ذات 2 جيجا)، أو سحب التطبيق من قائمة التطبيقات الأخيرة أثناء النقل، أو إدارة ", "low memory (2 GB phones), swiping the app away from recent apps during a transfer, or battery ") +
                tr("البطارية في ColorOS التي توقف التطبيقات في الخلفية.\n", "management that stops apps in the background.\n") +
                tr("• «ضغط على الذاكرة»: النظام ينبّه التطبيق أن الذاكرة قاربت النفاد.\n", "• “Memory pressure”: the system warns the app that memory is almost full.\n") +
                tr("• «خطأ تم التعامل معه»: فشل ظهر لك كرسالة داخل التطبيق، وليس انهياراً.\n\n", "• “Handled error”: a failure shown to you as a message inside the app, not a crash.\n\n") +
                tr("لتقليل إغلاق ColorOS للتطبيق: من إعدادات الهاتف ابحث عن «البطارية» وأوقف تحسين البطارية لهذا التطبيق، ", "To stop your phone from closing the app: in the phone’s settings search for “Battery” and turn off battery optimisation for this app, ") +
                tr("واسمح له بالتشغيل التلقائي والنشاط في الخلفية، وثبّته (قفل) في قائمة التطبيقات الأخيرة. أسماء الخيارات ", "allow auto-start and background activity, and lock it in the recent apps list. Option names ") +
                tr("تختلف قليلاً بين إصدارات الهاتف.", "differ a little between phones.")
        )

        Spacer(Modifier.height(12.dp))
        InfoCard(
            tr("ما سجّله النظام (أندرويد 11 فأحدث)", "What the system recorded (Android 11 and newer)"),
            system ?: tr("هذه الميزة غير متاحة على هذه النسخة من أندرويد، فاعتمد على سجل التطبيق أدناه.", "This feature isn’t available on this Android version, so rely on the app log below.")
        )

        Spacer(Modifier.height(16.dp))
        Text(
            tr("سجل التطبيق", "App log"),
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.Bold,
            color = MaterialTheme.colorScheme.primary
        )
        Spacer(Modifier.height(8.dp))
        Row(horizontalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(8.dp)) {
            OutlinedButton(
                onClick = {
                    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    clipboard.setPrimaryClip(ClipData.newPlainText(tr("سجل التطبيق", "App log"), report()))
                    Toast.makeText(context, tr("تم نسخ السجل", "Log copied"), Toast.LENGTH_SHORT).show()
                },
                modifier = Modifier.weight(1f)
            ) { Text(tr("نسخ", "Copy")) }
            OutlinedButton(
                onClick = { shareReport(context, report()) },
                modifier = Modifier.weight(1f)
            ) { Text(tr("مشاركة", "Share")) }
            OutlinedButton(
                onClick = {
                    CrashLog.clear(context)
                    log = ""
                },
                modifier = Modifier.weight(1f)
            ) { Text(tr("مسح", "Clear")) }
        }
        Spacer(Modifier.height(10.dp))

        if (log.isBlank()) {
            Text(
                tr("لا توجد أعطال أو إغلاقات مفاجئة مسجّلة حتى الآن.", "No crashes or sudden closes recorded so far."),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        } else {
            // stack traces are English and read left to right
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                SelectionContainer {
                    Text(
                        log.takeLast(30_000),
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.sp,
                        lineHeight = 15.sp,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f))
                            .padding(10.dp)
                    )
                }
            }
        }
    }
}

@Composable
private fun InfoCard(title: String, body: String) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f))
    ) {
        Column(Modifier.padding(14.dp)) {
            Text(title, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(4.dp))
            Text(body, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

private fun shareReport(context: Context, text: String) {
    val send = Intent(Intent.ACTION_SEND)
        .setType("text/plain")
        .putExtra(Intent.EXTRA_TEXT, text)
    val chooser = Intent.createChooser(send, tr("مشاركة السجل", "Share log"))
    // this app accepts shared files too (MainActivity): do not offer it itself
    chooser.putExtra(Intent.EXTRA_EXCLUDE_COMPONENTS, arrayOf(ComponentName(context, MainActivity::class.java)))
    try {
        context.startActivity(chooser)
    } catch (e: Exception) {
        Toast.makeText(context, tr("تعذّرت المشاركة، استخدم زر النسخ", "Couldn’t share, use the copy button"), Toast.LENGTH_LONG).show()
    }
}
