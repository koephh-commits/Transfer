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
    val label = "الإعدادات"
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
        "الاستلام التلقائي مفعّل: ما يرسله الجهاز الآخر يُحفظ مباشرة (يمكن إيقافه من الإعدادات)",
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
                Icon(imageVector = Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "رجوع")
            }
            Spacer(Modifier.width(4.dp))
            Text("الإعدادات", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
        }

        // ------------------------------------------------------------ receiving
        SectionTitle("الاستلام")
        SettingsCard {
            SwitchRow(
                title = "الاستلام التلقائي (الاتصال الدائم)",
                subtitle = "استلم الملفات مباشرة بدون شاشة موافقة في كل مرة",
                checked = settings.autoReceive,
                onChange = { on ->
                    // turning it on is a decision about who may put files on this phone: it is confirmed first
                    if (on) confirmAuto = true else update(settings.copy(autoReceive = false))
                }
            )
            Spacer(Modifier.height(4.dp))
            SwitchRow(
                title = "قبول التطبيقات وبيانات الألعاب تلقائياً أيضاً",
                subtitle = "عند الإيقاف (الأكثر أماناً) تظهر لك شاشة موافقة للتطبيقات وبيانات الألعاب فقط، وتُستلم باقي الملفات تلقائياً",
                checked = settings.autoReceiveApps,
                enabled = settings.autoReceive,
                onChange = { update(settings.copy(autoReceiveApps = it)) }
            )
        }

        TextButton(onClick = { showDetails = !showDetails }) {
            Text(if (showDetails) "إخفاء الشرح التفصيلي" else "عرض الشرح التفصيلي للاستلام التلقائي")
        }
        if (showDetails) {
            SettingsCard {
                Explain(
                    "ما الذي يتغيّر؟",
                    "في الوضع العادي، كلما أرسل لك الجهاز الآخر ملفات تظهر شاشة «عرض ملفات واردة» وتضغط «استلام الملفات». " +
                        "عند تفعيل هذا الخيار تُقبل الملفات فوراً وتبدأ مباشرة، وترى شريط التقدّم فقط. يمكنك إلغاء العملية في أي وقت."
                )
                Explain(
                    "متى يعمل؟",
                    "فقط داخل اتصال أنت بدأته بنفسك: إما أنك مسحت رمز QR الخاص بالجهاز الآخر، أو هو مسح رمزك. " +
                        "وما دام الاتصال مفتوحاً (حتى تضغط «إنهاء الاتصال») فكل دفعة ملفات جديدة تُستلم تلقائياً، " +
                        "سواء كنت أنت من عرض الرمز أو من مسحه."
                )
                Explain(
                    "أين تُحفظ الملفات؟",
                    "في نفس أماكنها المعتادة، وتجدها دائماً في «المكتبة» داخل التطبيق."
                )
                Explain(
                    "ما الذي لا يُستلم تلقائياً؟",
                    "• التطبيقات (APK) وبيانات الألعاب (OBB وبيانات التطبيق): تظهر لك شاشة موافقة خاصة بها فقط، لأنها تغيّر " +
                        "تطبيقات هاتفك. فعّل الخيار الثاني إن أردت استلامها تلقائياً أيضاً. وفي كل الأحوال لا يُثبَّت أي تطبيق " +
                        "إلا بضغطك على «تثبيت» وموافقة نظام أندرويد.\n" +
                        "• إذا كانت المساحة الفارغة على هاتفك لا تكفي لما يُرسَل (مع ترك 150 ميجابايت فارغة) تظهر الشاشة " +
                        "العادية لتقرّر بنفسك.\n" +
                        "• ما لا تدعمه نسخة أندرويد عندك (مثل بيانات التطبيق على أندرويد 13 وما فوق) لا يُستلم."
                )
                Explain(
                    "الأمان",
                    "الاتصال محمي برمز سري داخل QR وبتشفير كامل، ولا يستطيع أحد الاتصال بهاتفك بدونه. لكن من يملك الرمز " +
                        "(مثلاً إذا صوّره أحد وأنت تعرضه في مكان عام) يستطيع إرسال ملفات إلى هاتفك بدون موافقتك ما دام الاتصال " +
                        "مفتوحاً. لذلك: اعرض الرمز لمن تثق به فقط، وأنهِ الاتصال حين تنتهي، وأوقف هذا الخيار في الأماكن العامة."
                )
                Explain(
                    "ملاحظات",
                    "هذا الإعداد خاص بهذا الهاتف، ولا يحتاج الهاتف الآخر لتفعيله. ويسري على أول عرض ملفات جديد حتى لو غيّرته أثناء الاتصال.",
                    last = true
                )
            }
        }

        // ------------------------------------------------------------ files at the same time
        SectionTitle("عدد الملفات في وقت واحد")
        SettingsCard {
            Text(
                "كم ملفاً يُرسَل ويُستلم معاً بدل أن ينتظر كل ملف الذي قبله. الرقم 1 يعني ملفاً واحداً في كل مرة " +
                    "(الترتيب القديم).",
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
                if (settings.parallelFiles == 1) "الآن: ملف واحد في كل مرة"
                else "الآن: حتى ${settings.parallelFiles} ملفات معاً",
                fontWeight = FontWeight.Bold
            )
            Spacer(Modifier.height(8.dp))
            Text(
                "• سرعة الشبكة نفسها لا تزيد كثيراً، لكن الملفات الصغيرة لا تنتظر خلف ملف كبير، ويتداخل عمل القراءة " +
                    "والكتابة على التخزين، فتنتهي الدفعات الكثيرة الملفات أسرع.\n" +
                    "• الرقم المستعمل فعلاً في الاتصال هو الأصغر بين رقم هذا الهاتف ورقم الهاتف الآخر.\n" +
                    "• يلزم أن يكون على الهاتفين نفس إصدار التطبيق.\n" +
                    "• يسري من الدفعة التالية، ويتحمّل الهاتف الضعيف رقماً أصغر (2 أو 3 مثلاً).",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }

        // ------------------------------------------------------------ retry
        SectionTitle("إعادة المحاولة عند انقطاع النقل")
        SettingsCard {
            Text(
                "إذا انقطع النقل في المنتصف يحتفظ التطبيق بما وصل ويُكمل من حيث توقف، لا من البداية. هنا تختار هل يعيد " +
                    "المحاولة بنفسه. يسري هذا على الهاتف الذي مسح رمز QR (هو من يعيد الاتصال)، أما الهاتف الذي يعرض الرمز " +
                    "فينتظر عودته. ويبدأ العمل به عند الاتصال التالي.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(Modifier.height(6.dp))
            ChoiceRow(
                title = "إيقاف",
                subtitle = "لا يُعاد شيء تلقائياً؛ تضغط «إعادة المحاولة» بنفسك",
                selected = settings.retry == RetryLevel.OFF,
                onClick = { update(settings.copy(retry = RetryLevel.OFF)) }
            )
            ChoiceRow(
                title = "عادي (الموصى به)",
                subtitle = "3 محاولات بعد 2 ثم 5 ثم 10 ثوانٍ",
                selected = settings.retry == RetryLevel.NORMAL,
                onClick = { update(settings.copy(retry = RetryLevel.NORMAL)) }
            )
            ChoiceRow(
                title = "مكثّف",
                subtitle = "8 محاولات تمتد نحو 4 دقائق، مناسب للشبكات الضعيفة",
                selected = settings.retry == RetryLevel.PERSISTENT,
                onClick = { update(settings.copy(retry = RetryLevel.PERSISTENT)) }
            )
        }

        // ------------------------------------------------------------ look
        SectionTitle("المظهر")
        SettingsCard {
            ChoiceRow(
                title = "تلقائي",
                subtitle = "يتبع إعداد الهاتف (فاتح أو داكن)",
                selected = theme.mode == ThemeMode.SYSTEM,
                onClick = { theme.setMode(ThemeMode.SYSTEM) }
            )
            ChoiceRow(
                title = "فاتح",
                subtitle = null,
                selected = theme.mode == ThemeMode.LIGHT,
                onClick = { theme.setMode(ThemeMode.LIGHT) }
            )
            ChoiceRow(
                title = "داكن",
                subtitle = null,
                selected = theme.mode == ThemeMode.DARK,
                onClick = { theme.setMode(ThemeMode.DARK) }
            )
        }

        // ------------------------------------------------------------ diagnostics
        SectionTitle("التشخيص")
        SettingsCard {
            Text(
                "إذا أُغلق التطبيق فجأة أو تصرّف بشكل غريب، يسجّل التطبيق السبب (خطأ برمجي، أو أن النظام أغلقه لنقص " +
                    "الذاكرة أو لتوفير الطاقة) لتراه وتنسخه أو تشاركه.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(Modifier.height(6.dp))
            TextButton(onClick = onDiagnostics) { Text("عرض سجل الأعطال وأسباب الإغلاق") }
        }

        Spacer(Modifier.height(12.dp))
        TextButton(
            onClick = {
                update(UserSettings())
                theme.setMode(ThemeMode.SYSTEM)
            },
            modifier = Modifier.align(Alignment.CenterHorizontally)
        ) {
            Text("إعادة الإعدادات إلى الوضع الافتراضي")
        }
        Text(
            "الإعدادات تُحفظ على هذا الهاتف فقط.",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth()
        )
    }

    if (confirmAuto) {
        AlertDialog(
            onDismissRequest = { confirmAuto = false },
            title = { Text("تفعيل الاستلام التلقائي؟") },
            text = {
                Text(
                    "ستُستلم الملفات من الجهاز المتصل بك مباشرة بدون سؤالك في كل مرة.\n\n" +
                        "استخدمه مع من تثق بهم فقط، وأنهِ الاتصال عند الانتهاء. التطبيقات وبيانات الألعاب ستظل تحتاج " +
                        "موافقتك ما لم تفعّل خيارها."
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    confirmAuto = false
                    update(settings.copy(autoReceive = true))
                }) { Text("تفعيل") }
            },
            dismissButton = {
                TextButton(onClick = { confirmAuto = false }) { Text("إلغاء") }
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
