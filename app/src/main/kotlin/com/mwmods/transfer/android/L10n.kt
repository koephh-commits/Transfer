package com.mwmods.transfer.android

import androidx.compose.ui.unit.LayoutDirection
import java.util.Locale

/** Arabic when the phone is set to Arabic, English otherwise. */
val isArabic: Boolean get() = Locale.getDefault().language == "ar"

val appDirection: LayoutDirection get() = if (isArabic) LayoutDirection.Rtl else LayoutDirection.Ltr

fun tr(ar: String, en: String): String = if (isArabic) ar else en
