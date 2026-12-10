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
                "أُغلق التطبيق بشكل غير متوقع في المرة السابقة",
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onErrorContainer
            )
            Spacer(Modifier.height(2.dp))
            Text(
                "سجّل التطبيق ما حدث. اعرضه وانسخه لمعرفة السبب.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onErrorContainer
            )
            Row {
                TextButton(onClick = onOpen) { Text("عرض السبب") }
                TextButton(onClick = onDismiss) { Text("تجاهل") }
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
        builder.append("── سجل النظام لأسباب الإغلاق ──\n")
        builder.append(system ?: "غير متاح (أندرويد أقل من 11)").append("\n\n")
        builder.append("── سجل التطبيق ──\n")
        builder.append(if (log.isBlank()) "لا توجد أعطال مسجّلة." else log)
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
                Icon(imageVector = Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "رجوع")
            }
            Spacer(Modifier.width(4.dp))
            Text(
                "سجل الأعطال وأسباب الإغلاق",
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold
            )
        }

        Spacer(Modifier.height(8.dp))
        InfoCard(
            "كيف تقرأ هذه الصفحة؟",
            "• «انهيار»: خطأ برمجي داخل التطبيق نفسه. انسخ السجل وأرسله ليُصلَح.\n" +
                "• «إغلاق مفاجئ بدون خطأ برمجي»: أنهى النظام أو المستخدم العملية بدون خطأ في الكود. الأسباب الشائعة: " +
                "نقص الذاكرة (الهواتف ذات 2 جيجا)، أو سحب التطبيق من قائمة التطبيقات الأخيرة أثناء النقل، أو إدارة " +
                "البطارية في ColorOS التي توقف التطبيقات في الخلفية.\n" +
                "• «ضغط على الذاكرة»: النظام ينبّه التطبيق أن الذاكرة قاربت النفاد.\n" +
                "• «خطأ تم التعامل معه»: فشل ظهر لك كرسالة داخل التطبيق، وليس انهياراً.\n\n" +
                "لتقليل إغلاق ColorOS للتطبيق: من إعدادات الهاتف ابحث عن «البطارية» وأوقف تحسين البطارية لهذا التطبيق، " +
                "واسمح له بالتشغيل التلقائي والنشاط في الخلفية، وثبّته (قفل) في قائمة التطبيقات الأخيرة. أسماء الخيارات " +
                "تختلف قليلاً بين إصدارات الهاتف."
        )

        Spacer(Modifier.height(12.dp))
        InfoCard(
            "ما سجّله النظام (أندرويد 11 فأحدث)",
            system ?: "هذه الميزة غير متاحة على هذه النسخة من أندرويد، فاعتمد على سجل التطبيق أدناه."
        )

        Spacer(Modifier.height(16.dp))
        Text(
            "سجل التطبيق",
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.Bold,
            color = MaterialTheme.colorScheme.primary
        )
        Spacer(Modifier.height(8.dp))
        Row(horizontalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(8.dp)) {
            OutlinedButton(
                onClick = {
                    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    clipboard.setPrimaryClip(ClipData.newPlainText("سجل التطبيق", report()))
                    Toast.makeText(context, "تم نسخ السجل", Toast.LENGTH_SHORT).show()
                },
                modifier = Modifier.weight(1f)
            ) { Text("نسخ") }
            OutlinedButton(
                onClick = { shareReport(context, report()) },
                modifier = Modifier.weight(1f)
            ) { Text("مشاركة") }
            OutlinedButton(
                onClick = {
                    CrashLog.clear(context)
                    log = ""
                },
                modifier = Modifier.weight(1f)
            ) { Text("مسح") }
        }
        Spacer(Modifier.height(10.dp))

        if (log.isBlank()) {
            Text(
                "لا توجد أعطال أو إغلاقات مفاجئة مسجّلة حتى الآن.",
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
    val chooser = Intent.createChooser(send, "مشاركة السجل")
    // this app accepts shared files too (MainActivity): do not offer it itself
    chooser.putExtra(Intent.EXTRA_EXCLUDE_COMPONENTS, arrayOf(ComponentName(context, MainActivity::class.java)))
    try {
        context.startActivity(chooser)
    } catch (e: Exception) {
        Toast.makeText(context, "تعذّرت المشاركة، استخدم زر النسخ", Toast.LENGTH_LONG).show()
    }
}
