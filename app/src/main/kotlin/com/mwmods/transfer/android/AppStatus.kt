// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) MWMods

package com.mwmods.transfer.android

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kotlin.concurrent.thread

/** What the button of an app can do right now. */
internal enum class AppAction {
    /** Not on this phone. */
    INSTALL,

    /** On this phone, but an older version than the file. */
    UPDATE,

    /** Installed (just now, or before): opens the app. */
    OPEN,

    /** The last install did not work: tries again. */
    RETRY,

    /** The system install screen is open or the install is running. */
    INSTALLING
}

/** After this long without an answer from the system the button offers to try again instead of waiting. */
internal const val INSTALL_STALL_MS = 90_000L

/**
 * Which button an app shows. [installedVersion] is null when the app is not on this phone, [fileVersion] is the
 * version of the file in hand (0 when unknown), [state] is what this app's own install attempts reported.
 */
internal fun appActionFor(
    installedVersion: Long?,
    fileVersion: Long,
    state: InstallState?,
    now: Long = System.currentTimeMillis()
): AppAction = when {
    state is InstallState.Installing -> if (now - state.since < INSTALL_STALL_MS) AppAction.INSTALLING else AppAction.RETRY
    state is InstallState.Failed -> AppAction.RETRY
    state is InstallState.Installed -> AppAction.OPEN
    installedVersion == null -> AppAction.INSTALL
    fileVersion > 0 && installedVersion < fileVersion -> AppAction.UPDATE
    else -> AppAction.OPEN
}

internal object AppStatus {
    /** The installed version code, or null when the app is not installed (or Android hides it from this app). */
    @Suppress("DEPRECATION")
    fun installedVersion(context: Context, packageName: String): Long? = if (packageName.isEmpty()) null else try {
        val info = context.packageManager.getPackageInfo(packageName, 0)
        if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else info.versionCode.toLong()
    } catch (e: Exception) {
        null
    }

    /** Opens the app. When it cannot be opened (removed since, or it has no screen) the user is told. */
    fun open(context: Context, packageName: String) {
        val intent = context.packageManager.getLaunchIntentForPackage(packageName)
        if (intent == null) {
            InstallEvents.forget(packageName)   // it is not there any more: the button goes back to "install"
            Toast.makeText(context, tr("تعذّر فتح التطبيق: لا توجد له واجهة تشغيل أو لم يعد مثبتًا", "Couldn’t open the app: it has no launch screen or is no longer installed"), Toast.LENGTH_LONG).show()
            return
        }
        try {
            context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (e: Exception) {
            Toast.makeText(context, tr("تعذّر فتح التطبيق", "Couldn’t open the app"), Toast.LENGTH_LONG).show()
        }
    }
}

/** Starts an install on a background thread; the result comes back through [InstallEvents]. */
internal object AppInstalls {
    fun start(context: Context, packageName: String, work: (ApkInstaller) -> Unit) {
        val installer = ApkInstaller(context)
        if (!installer.canInstall()) {
            // Android 8+: the user allows "install unknown apps" for this app once, then taps again
            context.startActivity(installer.unknownSourcesSettingsIntent().addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            return
        }
        InstallEvents.begin(packageName)
        thread(name = "install-$packageName") {
            try {
                work(installer)
            } catch (e: Exception) {
                val reason = e.message?.takeIf { it.isNotBlank() } ?: tr("تعذّر تجهيز ملفات التثبيت", "Couldn’t prepare the install files")
                if (packageName.isEmpty()) {
                    // no row to show it on (the package is unknown): say it in a message
                    val app = context.applicationContext
                    Handler(Looper.getMainLooper()).post {
                        Toast.makeText(app, tr("فشل التثبيت: $reason", "Installation failed: $reason"), Toast.LENGTH_LONG).show()
                    }
                } else {
                    InstallEvents.failed(packageName, reason)
                }
            }
        }
    }
}

/** The button of an app, following what happened to it: install / update / installing / open / try again. */
@Composable
internal fun rememberAppAction(packageName: String, fileVersion: Long): Pair<AppAction, InstallState?> {
    val context = LocalContext.current
    val states by InstallEvents.states.collectAsState()
    val state = states[packageName]
    // read again whenever an install of this app reports back
    val installed = remember(packageName, state) { AppStatus.installedVersion(context, packageName) }
    var clock by remember(state) { mutableStateOf(System.currentTimeMillis()) }
    LaunchedEffect(state) {
        if (state is InstallState.Installing) {
            val wait = INSTALL_STALL_MS - (System.currentTimeMillis() - state.since)
            if (wait > 0) delay(wait + 200)
            clock = System.currentTimeMillis()
        }
    }
    return appActionFor(installed, fileVersion, state, clock) to state
}

@Composable
internal fun AppActionButton(action: AppAction, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val shape = RoundedCornerShape(12.dp)
    when (action) {
        AppAction.INSTALLING -> Button(onClick = {}, enabled = false, modifier = modifier, shape = shape) {
            CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
            Spacer(Modifier.width(8.dp))
            Text(tr("جارٍ التثبيت…", "Installing…"))
        }
        AppAction.RETRY -> Button(
            onClick = onClick,
            modifier = modifier,
            shape = shape,
            colors = ButtonDefaults.buttonColors(
                containerColor = MaterialTheme.colorScheme.error,
                contentColor = MaterialTheme.colorScheme.onError
            )
        ) { Text(tr("إعادة المحاولة", "Retry")) }
        AppAction.OPEN -> Button(
            onClick = onClick,
            modifier = modifier,
            shape = shape,
            colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF10B981), contentColor = Color.White)
        ) { Text(tr("فتح", "Open")) }
        AppAction.UPDATE -> Button(onClick = onClick, modifier = modifier, shape = shape) { Text(tr("تحديث", "Update")) }
        AppAction.INSTALL -> Button(onClick = onClick, modifier = modifier, shape = shape) { Text(tr("تثبيت", "Install")) }
    }
}
