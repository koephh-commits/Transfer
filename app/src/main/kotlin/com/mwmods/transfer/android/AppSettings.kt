// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) MWMods

package com.mwmods.transfer.android

import android.content.Context
import android.os.Environment
import com.mwmods.transfer.core.RetryPolicy

/** How hard the phone that scanned the code tries to carry on by itself after a transfer breaks. */
internal enum class RetryLevel { OFF, NORMAL, PERSISTENT }

/** What the user chose on the settings screen (theme is kept apart, in [ThemePrefs]). */
internal data class UserSettings(
    /** Offers of the other phone are received without the "what do you want to receive?" screen. */
    val autoReceive: Boolean = false,
    /** With [autoReceive]: apps and game data are received without asking too. */
    val autoReceiveApps: Boolean = false,
    val retry: RetryLevel = RetryLevel.NORMAL
) {
    fun retryPolicy(): RetryPolicy = when (retry) {
        RetryLevel.OFF -> RetryPolicy.off()
        RetryLevel.NORMAL -> RetryPolicy()
        RetryLevel.PERSISTENT -> RetryPolicy.persistent()
    }
}

/** Survives closing the app. Read again at every use, so a change made during a connection counts at once. */
internal object AppSettings {
    private const val FILE = "settings"
    private const val AUTO_RECEIVE = "auto_receive"
    private const val AUTO_RECEIVE_APPS = "auto_receive_apps"
    private const val RETRY = "retry_level"

    fun load(context: Context): UserSettings {
        val prefs = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)
        return UserSettings(
            autoReceive = prefs.getBoolean(AUTO_RECEIVE, false),
            autoReceiveApps = prefs.getBoolean(AUTO_RECEIVE_APPS, false),
            retry = runCatching { RetryLevel.valueOf(prefs.getString(RETRY, null) ?: "") }.getOrDefault(RetryLevel.NORMAL)
        )
    }

    fun save(context: Context, settings: UserSettings) {
        context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit()
            .putBoolean(AUTO_RECEIVE, settings.autoReceive)
            .putBoolean(AUTO_RECEIVE_APPS, settings.autoReceiveApps)
            .putString(RETRY, settings.retry.name)
            .apply()
    }
}

/**
 * Free space on the phone's shared storage, where received files go. A negative number = not known (then nothing is
 * blocked); 0 is a real answer (full, or the storage cannot be read), which makes receiving by itself ask first.
 */
internal fun freeStorageBytes(): Long = try {
    Environment.getExternalStorageDirectory().usableSpace
} catch (e: Exception) {
    -1L
}
