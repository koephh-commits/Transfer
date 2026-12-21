// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) MWMods

package com.mwmods.transfer.android

import android.content.Context
import android.os.Environment
import com.mwmods.transfer.core.Protocol
import com.mwmods.transfer.core.RetryPolicy

/** How hard the phone that scanned the code tries to carry on by itself after a transfer breaks. */
internal enum class RetryLevel { OFF, NORMAL, PERSISTENT }

/** What the user chose on the settings screen (theme is kept apart, in [ThemePrefs]). */
internal data class UserSettings(
    /** Offers of the other phone are received without the "what do you want to receive?" screen. */
    val autoReceive: Boolean = false,
    /** With [autoReceive]: apps and game data are received without asking too. */
    val autoReceiveApps: Boolean = false,
    val retry: RetryLevel = RetryLevel.NORMAL,
    /**
     * How many files are sent (and written) at the same time, 1..[Protocol.MAX_PARALLEL]. 1 = one file after the other.
     * The number actually used in a connection is the smaller of the two phones' settings.
     */
    val parallelFiles: Int = DEFAULT_PARALLEL_FILES
) {
    fun retryPolicy(): RetryPolicy = when (retry) {
        RetryLevel.OFF -> RetryPolicy.off()
        RetryLevel.NORMAL -> RetryPolicy()
        RetryLevel.PERSISTENT -> RetryPolicy.persistent()
    }
}

/** Files moved at the same time when the user has not chosen a number. */
internal const val DEFAULT_PARALLEL_FILES = 2

/** Survives closing the app. Read again at every use, so a change made during a connection counts at once. */
internal object AppSettings {
    private const val FILE = "settings"
    private const val AUTO_RECEIVE = "auto_receive"
    private const val AUTO_RECEIVE_APPS = "auto_receive_apps"
    private const val RETRY = "retry_level"
    private const val PARALLEL_FILES = "parallel_files"

    fun load(context: Context): UserSettings {
        val prefs = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)
        return UserSettings(
            autoReceive = prefs.getBoolean(AUTO_RECEIVE, false),
            autoReceiveApps = prefs.getBoolean(AUTO_RECEIVE_APPS, false),
            retry = runCatching { RetryLevel.valueOf(prefs.getString(RETRY, null) ?: "") }.getOrDefault(RetryLevel.NORMAL),
            parallelFiles = prefs.getInt(PARALLEL_FILES, DEFAULT_PARALLEL_FILES).coerceIn(1, Protocol.MAX_PARALLEL)
        )
    }

    fun save(context: Context, settings: UserSettings) {
        context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit()
            .putBoolean(AUTO_RECEIVE, settings.autoReceive)
            .putBoolean(AUTO_RECEIVE_APPS, settings.autoReceiveApps)
            .putString(RETRY, settings.retry.name)
            .putInt(PARALLEL_FILES, settings.parallelFiles.coerceIn(1, Protocol.MAX_PARALLEL))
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
