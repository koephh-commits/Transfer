// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) MWMods

package com.mwmods.transfer.android

import android.app.Activity
import android.content.Context
import android.content.res.Configuration
import android.graphics.drawable.ColorDrawable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.core.view.WindowCompat

/** SYSTEM = follow the phone's setting (the default until the user taps the theme button once). */
internal enum class ThemeMode { SYSTEM, LIGHT, DARK }

/** The theme the user chose with the button on the home screen. Survives closing the app. */
internal object ThemePrefs {
    private const val FILE = "ui"
    private const val KEY = "theme"

    fun load(context: Context): ThemeMode {
        val saved = context.getSharedPreferences(FILE, Context.MODE_PRIVATE).getString(KEY, null)
        return runCatching { ThemeMode.valueOf(saved ?: "") }.getOrDefault(ThemeMode.SYSTEM)
    }

    fun save(context: Context, mode: ThemeMode) {
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit().putString(KEY, mode.name).apply()
    }

    /** Whether the phone itself is in dark mode (readable before any Compose code runs). */
    fun systemIsDark(context: Context): Boolean =
        (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES

    fun resolve(mode: ThemeMode, systemDark: Boolean): Boolean = when (mode) {
        ThemeMode.DARK -> true
        ThemeMode.LIGHT -> false
        ThemeMode.SYSTEM -> systemDark
    }
}

/**
 * What the screens need from the theme: is it dark now, a way to flip it (the button on the home screen), and the
 * saved choice ([mode]: follow the phone / light / dark) with a way to change it (the settings screen).
 */
internal class ThemeControl(
    val isDark: Boolean,
    val mode: ThemeMode = ThemeMode.SYSTEM,
    val setMode: (ThemeMode) -> Unit = {},
    val toggle: () -> Unit
)

internal val LocalThemeControl = staticCompositionLocalOf { ThemeControl(isDark = false, toggle = {}) }

/** Same values as the Material colour scheme in MainActivity, so the system bars match the app exactly. */
internal const val LIGHT_BACKGROUND = 0xFFF8FAFC.toInt()
internal const val DARK_BACKGROUND = 0xFF0B132B.toInt()

/**
 * The status bar, the navigation bar and the window itself follow the app's theme, not the phone's: the XML theme
 * only knows the phone's setting, so without this a dark app on a light phone would keep a light status bar.
 */
@Suppress("DEPRECATION")
internal fun applySystemBars(activity: Activity, dark: Boolean) {
    val window = activity.window
    val background = if (dark) DARK_BACKGROUND else LIGHT_BACKGROUND
    window.setBackgroundDrawable(ColorDrawable(background))
    window.statusBarColor = background
    window.navigationBarColor = background
    val controller = WindowCompat.getInsetsController(window, window.decorView)
    controller.isAppearanceLightStatusBars = !dark
    controller.isAppearanceLightNavigationBars = !dark
}
