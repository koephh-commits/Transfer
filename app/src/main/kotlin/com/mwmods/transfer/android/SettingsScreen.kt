// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) MWMods

package com.mwmods.transfer.android

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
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
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.mwmods.transfer.core.Protocol

/*
 * The settings screen (gear button on the home header). What is chosen here is saved in AppSettings (and the theme in
 * ThemePrefs) and read by TransferService when it is needed, so nothing has to be restarted.
 */

/** The round gear button on the home header, drawn like the About and Theme buttons next to it. */
@Composable
internal fun SettingsButton(onClick: () -> Unit, modifier: Modifier = Modifier) {
    val label = tr("الإعدادات", "Settings")
    Surface(
        modifier = modifier
            .size(42.dp)
            .clip(CircleShape)
            .clickable(onClick = onClick)
            .semantics { contentDescription = label },
        shape = CircleShape,
        color = MaterialTheme.colorScheme.surfaceVariant,
        tonalElevation = 2.dp
    ) {
        Box(contentAlignment = Alignment.Center) {
            Icon(
                imageVector = Icons.Default.Settings,
                contentDescription = label,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(22.dp)
            )
        }
    }
}

/** One line under the status of a connection that says files are being accepted without asking (nothing when it is off). */
@Composable
internal fun AutoReceiveNote(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val on = remember { AppSettings.load(context).autoReceive }
    if (!on) return
    Text(
        tr("الاستلام التلقائي مفعّل: ما يرسله الجهاز الآخر يُحفظ مباشرة (يمكن إيقافه من الإعدادات)", "Auto-receive is on: what the other device sends is saved directly (you can turn it off in Settings)"),
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.primary,
        textAlign = TextAlign.Center,
        modifier = modifier.padding(top = 10.dp)
    )
}

@Composable
internal fun SettingsScreen(onBack: () -> Unit, onDiagnostics: () -> Unit) {
    val context = LocalContext.current
    val theme = LocalThemeControl.current
    var settings by remember { mutableStateOf(AppSettings.load(context)) }
    var confirmAuto by remember { mutableStateOf(false) }
    var showDetails by rememberSaveable { mutableStateOf(true) }

    fun update(changed: UserSettings) {
        settings = changed
        AppSettings.save(context, changed)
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
            Text(tr("الإعدادات", "Settings"), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
        }

        // ------------------------------------------------------------ receiving
        SectionTitle(tr("الاستلام", "Receiving"))
        SettingsCard {
            SwitchRow(
                title = tr("الاستلام التلقائي (الاتصال الدائم)", "Auto-receive (persistent connection)"),
                subtitle = tr("استلم الملفات مباشرة بدون شاشة موافقة في كل مرة", "Receive files directly without an approval screen every time"),
                checked = settings.autoReceive,
                onChange = { on ->
                    // turning it on is a decision about who may put files on this phone: it is confirmed first
                    if (on) confirmAuto = true else update(settings.copy(autoReceive = false))
                }
            )
            Spacer(Modifier.height(4.dp))
            SwitchRow(
                title = tr("قبول التطبيقات وبيانات الألعاب تلقائياً أيضاً", "Also accept apps and game data automatically"),
                subtitle = tr("عند الإيقاف (الأكثر أماناً) تظهر لك شاشة موافقة للتطبيقات وبيانات الألعاب فقط، وتُستلم باقي الملفات تلقائياً", "When off (safer), an approval screen appears only for apps and game data, and other files are received automatically"),
                checked = settings.autoReceiveApps,
                enabled = settings.autoReceive,
                onChange = { update(settings.copy(autoReceiveApps = it)) }
            )
        }

        TextButton(onClick = { showDetails = !showDetails }) {
            Text(if (showDetails) tr("إخفاء الشرح التفصيلي", "Hide detailed explanation") else tr("عرض الشرح التفصيلي للاستلام التلقائي", "Show detailed explanation of auto-receive"))
        }
        if (showDetails) {
            SettingsCard {
                Explain(
                    tr("ما الذي يتغيّر؟", "What changes?"),
                    tr("في الوضع العادي، كلما أرسل لك الجهاز الآخر ملفات تظهر شاشة «عرض ملفات واردة» وتضغط «استلام الملفات». ", "Normally, whenever the other device sends you files, the “Incoming files” screen appears and you tap “Receive files”. ") +
                        tr("عند تفعيل هذا الخيار تُقبل الملفات فوراً وتبدأ مباشرة، وترى شريط التقدّم فقط. يمكنك إلغاء العملية في أي وقت.", "With this option on, files are accepted and start immediately, and you only see the progress bar. You can cancel at any time.")
                )
                Explain(
                    tr("متى يعمل؟", "When does it work?"),
                    tr("فقط داخل اتصال أنت بدأته بنفسك: إما أنك مسحت رمز QR الخاص بالجهاز الآخر، أو هو مسح رمزك. ", "Only inside a connection you started yourself: either you scanned the other device’s QR code, or they scanned yours. ") +
                        tr("وما دام الاتصال مفتوحاً (حتى تضغط «إنهاء الاتصال») فكل دفعة ملفات جديدة تُستلم تلقائياً، ", "As long as the connection is open (until you tap “End connection”), every new batch of files is received automatically, ") +
                        tr("سواء كنت أنت من عرض الرمز أو من مسحه.", "whether you showed the code or scanned it.")
                )
                Explain(
                    tr("أين تُحفظ الملفات؟", "Where are files saved?"),
                    tr("في نفس أماكنها المعتادة، وتجدها دائماً في «المكتبة» داخل التطبيق.", "In their usual places, and you can always find them in the “Library” inside the app.")
                )
                Explain(
                    tr("ما الذي لا يُستلم تلقائياً؟", "What is not received automatically?"),
                    tr("• التطبيقات (APK) وبيانات الألعاب (OBB وبيانات التطبيق): تظهر لك شاشة موافقة خاصة بها فقط، لأنها تغيّر ", "• Apps (APK) and game data (OBB and app data): they still get their own approval screen, because they change ") +
                        tr("تطبيقات هاتفك. فعّل الخيار الثاني إن أردت استلامها تلقائياً أيضاً. وفي كل الأحوال لا يُثبَّت أي تطبيق ", "the apps on your phone. Turn on the second option if you want them received automatically too. In all cases no app is installed ") +
                        tr("إلا بضغطك على «تثبيت» وموافقة نظام أندرويد.\n", "unless you tap “Install” and Android approves.\n") +
                        tr("• إذا كانت المساحة الفارغة على هاتفك لا تكفي لما يُرسَل (مع ترك 150 ميجابايت فارغة) تظهر الشاشة ", "• If free space on your phone isn’t enough for what is being sent (keeping 150 MB free), the normal ") +
                        tr("العادية لتقرّر بنفسك.\n", "screen appears so you can decide.\n") +
                        tr("• ما لا تدعمه نسخة أندرويد عندك (مثل بيانات التطبيق على أندرويد 13 وما فوق) لا يُستلم.", "• What your Android version doesn’t support (such as app data on Android 13 and above) isn’t received.")
                )
                Explain(
                    tr("الأمان", "Security"),
                    tr("الاتصال محمي برمز سري داخل QR وبتشفير كامل، ولا يستطيع أحد الاتصال بهاتفك بدونه. لكن من يملك الرمز ", "The connection is protected by a secret key inside the QR code and fully encrypted, and no one can connect to your phone without it. But whoever has the code ") +
                        tr("(مثلاً إذا صوّره أحد وأنت تعرضه في مكان عام) يستطيع إرسال ملفات إلى هاتفك بدون موافقتك ما دام الاتصال ", "(for example, someone photographs it while you show it in public) can send files to your phone without your approval while the connection is ") +
                        tr("مفتوحاً. لذلك: اعرض الرمز لمن تثق به فقط، وأنهِ الاتصال حين تنتهي، وأوقف هذا الخيار في الأماكن العامة.", "open. So show the code only to people you trust, end the connection when done, and turn this option off in public places.")
                )
                Explain(
                    tr("ملاحظات", "Notes"),
                    tr("هذا الإعداد خاص بهذا الهاتف، ولا يحتاج الهاتف الآخر لتفعيله. ويسري على أول عرض ملفات جديد حتى لو غيّرته أثناء الاتصال.", "This setting applies to this phone only; the other phone doesn’t need it. It takes effect from the next incoming batch, even if changed while connected."),
                    last = true
                )
            }
        }

        // ------------------------------------------------------------ files at the same time
        SectionTitle(tr("عدد الملفات في وقت واحد", "Simultaneous files"))
        SettingsCard {
            Text(
                tr("كم ملفاً يُرسَل ويُستلم معاً بدل أن ينتظر كل ملف الذي قبله. الرقم 1 يعني ملفاً واحداً في كل مرة ", "How many files are sent and received together instead of each waiting for the one before it. 1 means one file at a time ") +
                    tr("(الترتيب القديم).", "(the old behaviour)."),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(Modifier.height(10.dp))
            CountPicker(
                value = settings.parallelFiles,
                range = 1..Protocol.MAX_PARALLEL,
                onPick = { update(settings.copy(parallelFiles = it)) }
            )
            Spacer(Modifier.height(10.dp))
            Text(
                if (settings.parallelFiles == 1) tr("الآن: ملف واحد في كل مرة", "Now: one file at a time")
                else tr("الآن: حتى ${settings.parallelFiles} ملفات معاً", "Now: up to ${settings.parallelFiles} files together"),
                fontWeight = FontWeight.Bold
            )
            Spacer(Modifier.height(8.dp))
            Text(
                tr("• سرعة الشبكة نفسها لا تزيد كثيراً، لكن الملفات الصغيرة لا تنتظر خلف ملف كبير، ويتداخل عمل القراءة ", "• The network speed itself doesn’t increase much, but small files no longer wait behind a big one, and reading ") +
                    tr("والكتابة على التخزين، فتنتهي الدفعات الكثيرة الملفات أسرع.\n", "and writing to storage overlap, so batches with many files finish sooner.\n") +
                    tr("• الرقم المستعمل فعلاً في الاتصال هو الأصغر بين رقم هذا الهاتف ورقم الهاتف الآخر.\n", "• The number actually used is the smaller of this phone’s and the other phone’s.\n") +
                    tr("• يلزم أن يكون على الهاتفين نفس إصدار التطبيق.\n", "• Both phones need the same app version.\n") +
                    tr("• يسري من الدفعة التالية، ويتحمّل الهاتف الضعيف رقماً أصغر (2 أو 3 مثلاً).", "• Applies from the next batch. Weak phones do better with a smaller number (2 or 3)."),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }

        // ------------------------------------------------------------ retry
        SectionTitle(tr("إعادة المحاولة عند انقطاع النقل", "Retry when a transfer is interrupted"))
        SettingsCard {
            Text(
                tr("إذا انقطع النقل في المنتصف يحتفظ التطبيق بما وصل ويُكمل من حيث توقف، لا من البداية. هنا تختار هل يعيد ", "If a transfer stops midway, the app keeps what arrived and resumes where it stopped, not from the start. Choose here whether it ") +
                    tr("المحاولة بنفسه. يسري هذا على الهاتف الذي مسح رمز QR (هو من يعيد الاتصال)، أما الهاتف الذي يعرض الرمز ", "retries by itself. This applies to the phone that scanned the QR code (it reconnects); the phone showing the code ") +
                    tr("فينتظر عودته. ويبدأ العمل به عند الاتصال التالي.", "waits for it to return. It takes effect from the next connection."),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(Modifier.height(6.dp))
            ChoiceRow(
                title = tr("إيقاف", "Stop"),
                subtitle = tr("لا يُعاد شيء تلقائياً؛ تضغط «إعادة المحاولة» بنفسك", "Nothing is retried automatically; you tap “Retry” yourself"),
                selected = settings.retry == RetryLevel.OFF,
                onClick = { update(settings.copy(retry = RetryLevel.OFF)) }
            )
            ChoiceRow(
                title = tr("عادي (الموصى به)", "Normal (recommended)"),
                subtitle = tr("3 محاولات بعد 2 ثم 5 ثم 10 ثوانٍ", "3 attempts after 2, 5, then 10 seconds"),
                selected = settings.retry == RetryLevel.NORMAL,
                onClick = { update(settings.copy(retry = RetryLevel.NORMAL)) }
            )
            ChoiceRow(
                title = tr("مكثّف", "Intensive"),
                subtitle = tr("8 محاولات تمتد نحو 4 دقائق، مناسب للشبكات الضعيفة", "8 attempts over about 4 minutes, good for weak networks"),
                selected = settings.retry == RetryLevel.PERSISTENT,
                onClick = { update(settings.copy(retry = RetryLevel.PERSISTENT)) }
            )
        }

        // ------------------------------------------------------------ look
        SectionTitle(tr("المظهر", "Appearance"))
        SettingsCard {
            ChoiceRow(
                title = tr("تلقائي", "Auto"),
                subtitle = tr("يتبع إعداد الهاتف (فاتح أو داكن)", "Follows the phone setting (light or dark)"),
                selected = theme.mode == ThemeMode.SYSTEM,
                onClick = { theme.setMode(ThemeMode.SYSTEM) }
            )
            ChoiceRow(
                title = tr("فاتح", "Light"),
                subtitle = null,
                selected = theme.mode == ThemeMode.LIGHT,
                onClick = { theme.setMode(ThemeMode.LIGHT) }
            )
            ChoiceRow(
                title = tr("داكن", "Dark"),
                subtitle = null,
                selected = theme.mode == ThemeMode.DARK,
                onClick = { theme.setMode(ThemeMode.DARK) }
            )
        }

        // ------------------------------------------------------------ diagnostics
        SectionTitle(tr("التشخيص", "Diagnostics"))
        SettingsCard {
            Text(
                tr("إذا أُغلق التطبيق فجأة أو تصرّف بشكل غريب، يسجّل التطبيق السبب (خطأ برمجي، أو أن النظام أغلقه لنقص ", "If the app closes suddenly or behaves oddly, it records the cause (a code error, or the system closing it for low ") +
                    tr("الذاكرة أو لتوفير الطاقة) لتراه وتنسخه أو تشاركه.", "memory or to save power) so you can view, copy or share it."),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(Modifier.height(6.dp))
            TextButton(onClick = onDiagnostics) { Text(tr("عرض سجل الأعطال وأسباب الإغلاق", "Show crash and close-reason log")) }
        }

        Spacer(Modifier.height(12.dp))
        TextButton(
            onClick = {
                update(UserSettings())
                theme.setMode(ThemeMode.SYSTEM)
            },
            modifier = Modifier.align(Alignment.CenterHorizontally)
        ) {
            Text(tr("إعادة الإعدادات إلى الوضع الافتراضي", "Reset settings to default"))
        }
        Text(
            tr("الإعدادات تُحفظ على هذا الهاتف فقط.", "Settings are saved on this phone only."),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth()
        )
    }

    if (confirmAuto) {
        AlertDialog(
            onDismissRequest = { confirmAuto = false },
            title = { Text(tr("تفعيل الاستلام التلقائي؟", "Turn on auto-receive?")) },
            text = {
                Text(
                    tr("ستُستلم الملفات من الجهاز المتصل بك مباشرة بدون سؤالك في كل مرة.\n\n", "Files from the connected device will be received directly without asking you each time.\n\n") +
                        tr("استخدمه مع من تثق بهم فقط، وأنهِ الاتصال عند الانتهاء. التطبيقات وبيانات الألعاب ستظل تحتاج ", "Use it only with people you trust, and end the connection when done. Apps and game data still need ") +
                        tr("موافقتك ما لم تفعّل خيارها.", "your approval unless you enable their option.")
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    confirmAuto = false
                    update(settings.copy(autoReceive = true))
                }) { Text(tr("تفعيل", "Turn on")) }
            },
            dismissButton = {
                TextButton(onClick = { confirmAuto = false }) { Text(tr("إلغاء", "Cancel")) }
            }
        )
    }
}

// ---------------------------------------------------------------------- pieces

@Composable
private fun SectionTitle(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.titleMedium,
        fontWeight = FontWeight.Bold,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(top = 18.dp, bottom = 8.dp)
    )
}

@Composable
private fun SettingsCard(content: @Composable ColumnScope.() -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f))
    ) {
        Column(Modifier.padding(14.dp), content = content)
    }
}

/** A heading and its paragraph, inside the long explanation. */
@Composable
private fun Explain(heading: String, body: String, last: Boolean = false) {
    Text(heading, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Bold)
    Spacer(Modifier.height(2.dp))
    Text(body, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    if (!last) Spacer(Modifier.height(12.dp))
}

@Composable
private fun SwitchRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    enabled: Boolean = true,
    onChange: (Boolean) -> Unit
) {
    val alpha = if (enabled) 1f else 0.45f
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .clickable(enabled = enabled) { onChange(!checked) }
            .padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                title,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = alpha)
            )
            Spacer(Modifier.height(2.dp))
            Text(
                subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = alpha)
            )
        }
        Spacer(Modifier.width(12.dp))
        Switch(checked = checked, onCheckedChange = null, enabled = enabled)
    }
}

/** A row of round numbered buttons, one of them selected (used for "how many files at once"). */
@Composable
private fun CountPicker(value: Int, range: IntRange, onPick: (Int) -> Unit) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
        for (n in range) {
            val selected = n == value
            val label = "$n"
            Surface(
                modifier = Modifier
                    .size(44.dp)
                    .clip(CircleShape)
                    .clickable { onPick(n) }
                    .semantics { contentDescription = label },
                shape = CircleShape,
                color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceVariant,
                contentColor = if (selected) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurfaceVariant
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Text(label, fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal)
                }
            }
        }
    }
}

@Composable
private fun ChoiceRow(title: String, subtitle: String?, selected: Boolean, onClick: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .clickable(onClick = onClick)
            .padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        RadioButton(selected = selected, onClick = null)
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Text(title, fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal)
            if (subtitle != null) {
                Spacer(Modifier.height(2.dp))
                Text(
                    subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}
