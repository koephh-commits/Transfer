// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) MWMods

package com.mwmods.transfer.core

/**
 * How the files of Android/data and Android/obb of OTHER apps can be reached.
 * One table for the whole app, so the sender, the receiver and the screens never disagree.
 */
enum class DataAccess {
    /** Android 10 and below: plain files with the storage permission. */
    DIRECT,

    /** Android 11 and 12: a folder grant per app through the Storage Access Framework. */
    FOLDER_GRANT,

    /**
     * Android 13+, OBB only: plain files, but only for an app the user allowed to "install unknown apps".
     * Android lets an installer put OBB files next to the apps it installs; nothing else reaches these folders.
     */
    INSTALLER,

    /** Nothing reaches it (Android/data on Android 13+). */
    NONE;

    /** Can files of this kind wait in the app's own folder and be moved later? (all but DIRECT and NONE) */
    val canWait: Boolean get() = this == FOLDER_GRANT || this == INSTALLER
}

object DataAccessPolicy {
    private const val Q = 29      // Android 10
    private const val S_V2 = 32   // Android 12L

    /** [sdk] is Build.VERSION.SDK_INT. Anything that is not game data has no special access. */
    fun accessFor(sdk: Int, kind: GroupKind): DataAccess = when {
        kind != GroupKind.OBB && kind != GroupKind.APP_DATA -> DataAccess.NONE
        sdk <= Q -> DataAccess.DIRECT
        sdk <= S_V2 -> DataAccess.FOLDER_GRANT
        kind == GroupKind.OBB -> DataAccess.INSTALLER
        else -> DataAccess.NONE
    }

    fun isSupported(sdk: Int, kind: GroupKind): Boolean = accessFor(sdk, kind) != DataAccess.NONE
}
