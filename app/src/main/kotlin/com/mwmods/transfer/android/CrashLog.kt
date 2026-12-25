// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) MWMods

package com.mwmods.transfer.android

import android.app.ActivityManager
import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.os.SystemClock
import android.util.Log
import androidx.annotation.RequiresApi
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Why did the app close? There is no computer to read logcat on, so the app keeps its own notes:
 *
 *  - a crash (an exception nobody caught) is written down with its stack trace the moment it happens;
 *  - a close WITHOUT an exception (the system killed the app for memory, the user swiped it away, the battery
 *    manager stopped it...) cannot be seen when it happens, so the app remembers whether it was on screen or moving
 *    files, and on the next start reports "it ended abruptly while ..." with the last events and memory figures;
 *  - on Android 11+ the system's own record of why each process ended is read too (see [systemExitReasons]).
 *
 * The notes are a text file the user can read, copy and share from the settings (DiagnosticsScreen).
 */
internal object CrashLog {
    private const val FILE = "crash-log.txt"
    private const val PREFS = "diagnostics"
    private const val MAX_BYTES = 80_000
    private const val KEEP_BYTES = 50_000
    private const val RECENT_MAX = 14

    private const val K_CRASHED = "crashed"
    private const val K_FOREGROUND = "foreground"
    private const val K_SERVICE = "service"
    private const val K_AT = "at"
    private const val K_UPTIME = "uptime"
    private const val K_VERSION = "version"
    private const val K_RECENT = "recent"
    private const val K_MEMORY = "memory"
    private const val K_UNSEEN = "unseen"

    private val lock = Any()
    private val recent = ArrayDeque<String>()

    @Volatile private var app: Context? = null
    @Volatile private var lastState = ""

    // ------------------------------------------------------------------ set up

    /** Called once, when the process starts (TransferApp). */
    fun install(context: Context) {
        if (app != null) return
        val ctx = context.applicationContext
        app = ctx
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            try {
                recordCrash(ctx, thread, error)
            } catch (_: Throwable) {
                // writing the note must never hide the crash itself
            }
            previous?.uncaughtException(thread, error)
        }
        try {
            reportPreviousKill(ctx)
        } catch (_: Throwable) {
        }
    }

    // ------------------------------------------------------------------ what the app is doing (kept for the next start)

    /** The screen is in front of the user / left it. */
    fun foreground(on: Boolean) {
        val ctx = app ?: return
        prefs(ctx).edit().putBoolean(K_FOREGROUND, on).apply()
        note(if (on) tr("التطبيق ظهر على الشاشة", "App came to the screen") else tr("التطبيق غادر الشاشة", "App left the screen"))
    }

    /** The transfer service is running / stopped. */
    fun service(on: Boolean) {
        val ctx = app ?: return
        prefs(ctx).edit().putBoolean(K_SERVICE, on).apply()
        note(if (on) tr("بدأت خدمة النقل", "Transfer service started") else tr("توقفت خدمة النقل", "Transfer service stopped"))
    }

    /** The transfer state changed (called for every state; only a change of kind is written down). */
    fun state(name: String) {
        if (name == lastState) return
        lastState = name
        note(tr("الحالة: $name", "State: $name"))
    }

    /** The system warns that memory is short. [level] is ComponentCallbacks2.TRIM_MEMORY_*. */
    fun trim(level: Int) {
        if (level < 10) return
        val meaning = when {
            level >= 80 -> tr("التطبيق من أول المرشحين للإغلاق", "App is first in line to be closed")
            level >= 60 -> tr("التطبيق في الخلفية والذاكرة قاربت النفاد", "App is in the background and memory is almost full")
            level >= 40 -> tr("التطبيق في الخلفية", "App is in the background")
            level >= 20 -> tr("الواجهة اختفت", "UI hidden")
            level >= 15 -> tr("نقص حاد وهو يعمل", "Critically low while running")
            else -> tr("نقص ذاكرة وهو يعمل", "Low memory while running")
        }
        note(tr("ضغط على الذاكرة (مستوى $level): $meaning", "Memory pressure (level $level): $meaning"))
    }

    /** One line in the list of recent events (kept in memory and, for the next start, in the preferences). */
    fun note(text: String) {
        val ctx = app ?: return
        val line = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date()) + "  " + text
        val joined = synchronized(lock) {
            recent.addLast(line)
            while (recent.size > RECENT_MAX) recent.removeFirst()
            recent.joinToString("\n")
        }
        try {
            prefs(ctx).edit()
                .putString(K_RECENT, joined)
                .putString(K_MEMORY, memoryLine(ctx))
                .putLong(K_AT, System.currentTimeMillis())
                .putLong(K_UPTIME, SystemClock.elapsedRealtime())
                .putLong(K_VERSION, versionCode(ctx))
                .apply()
        } catch (_: Throwable) {
        }
    }

    /** A failure the app handled (it showed an error screen) but whose cause is worth keeping. */
    fun error(what: String, error: Throwable) {
        val ctx = app ?: return
        try {
            append(ctx, tr("خطأ تم التعامل معه: $what", "Handled error: $what"), trace(error))
        } catch (_: Throwable) {
        }
    }

    // ------------------------------------------------------------------ reading

    fun hasUnseen(context: Context): Boolean = prefs(context).getInt(K_UNSEEN, 0) > 0

    fun markSeen(context: Context) {
        prefs(context).edit().putInt(K_UNSEEN, 0).apply()
    }

    fun read(context: Context): String = synchronized(lock) {
        try {
            val file = File(context.applicationContext.filesDir, FILE)
            if (file.isFile) file.readText() else ""
        } catch (e: Throwable) {
            ""
        }
    }

    fun clear(context: Context) {
        synchronized(lock) {
            runCatching { File(context.applicationContext.filesDir, FILE).delete() }
        }
        markSeen(context)
    }

    /** Version, Android and phone: what a report needs to be understood. */
    fun environment(context: Context): String =
        tr("الإصدار ", "Version ") + versionName(context) + " (" + versionCode(context) + tr(") • أندرويد ", ") • Android ") + Build.VERSION.RELEASE +
            " (API " + Build.VERSION.SDK_INT + ") • " + Build.MANUFACTURER + " " + Build.MODEL

    /**
     * Android 11+: the system's own record of how the last processes of this app ended (crash, ANR, low memory,
     * swiped away...). Null on older versions, which keep no such record.
     */
    fun systemExitReasons(context: Context): String? {
        if (Build.VERSION.SDK_INT < 30) return null
        return try {
            exitReasons(context)
        } catch (e: Throwable) {
            null
        }
    }

    // ------------------------------------------------------------------ writing

    private fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun recordCrash(ctx: Context, thread: Thread, error: Throwable) {
        // first the flag (so the next start does not report this as a silent kill), by commit: the process dies next
        prefs(ctx).edit().putBoolean(K_CRASHED, true).commit()
        val body = StringBuilder()
        body.append(tr("الخيط: ", "Thread: ")).append(thread.name).append('\n')
        body.append(memoryLine(ctx)).append('\n')
        if (lastState.isNotEmpty()) body.append(tr("آخر حالة: ", "Last state: ")).append(lastState).append('\n')
        val events = synchronized(lock) { recent.toList() }
        if (events.isNotEmpty()) {
            body.append(tr("آخر الأحداث:\n", "Recent events:\n"))
            events.forEach { body.append("  ").append(it).append('\n') }
        }
        body.append('\n').append(trace(error))
        append(ctx, tr("انهيار (خطأ برمجي غير متوقع)", "Crash (unexpected code error)"), body.toString())
        bumpUnseen(ctx)
    }

    /** At start: did the previous run end abruptly while it mattered? (on screen, or moving files) */
    private fun reportPreviousKill(ctx: Context) {
        val p = prefs(ctx)
        val crashed = p.getBoolean(K_CRASHED, false)
        val onScreen = p.getBoolean(K_FOREGROUND, false)
        val moving = p.getBoolean(K_SERVICE, false)
        val at = p.getLong(K_AT, 0L)
        val sameVersion = p.getLong(K_VERSION, -1L) == versionCode(ctx)
        // the phone restarted since: that explains the end of the process, it is not a mystery
        val sameBoot = SystemClock.elapsedRealtime() >= p.getLong(K_UPTIME, Long.MAX_VALUE)
        val events = p.getString(K_RECENT, "").orEmpty()
        val memory = p.getString(K_MEMORY, "").orEmpty()
        p.edit().putBoolean(K_CRASHED, false).putBoolean(K_FOREGROUND, false).putBoolean(K_SERVICE, false).apply()

        // a crash is already written; a process that was idle in the background may be ended by the system any time
        if (crashed || at == 0L || !(onScreen || moving) || !sameVersion || !sameBoot) return

        val body = StringBuilder()
        body.append(tr("آخر نشاط مسجّل: ", "Last recorded activity: ")).append(formatTime(at)).append('\n')
        val state = buildList {
            if (onScreen) add(tr("مفتوحاً على الشاشة", "open on screen"))
            if (moving) add(tr("وخدمة النقل تعمل", "with the transfer service running"))
        }
        body.append(tr("حالته وقتها: ", "State at the time: ")).append(state.joinToString(" ")).append('\n')
        if (memory.isNotEmpty()) body.append(tr("آخر قياس للذاكرة: ", "Last memory reading: ")).append(memory).append('\n')
        if (events.isNotEmpty()) body.append(tr("آخر الأحداث قبل الإغلاق:\n", "Last events before closing:\n")).append(events.prependIndent("  ")).append('\n')
        body.append(tr("لا يوجد خطأ برمجي مسجّل: أنهى النظام أو المستخدم العملية. راجع الأسباب المحتملة في أعلى الشاشة.", "No code error recorded: the system or the user ended the process. See the possible causes at the top of the screen."))
        append(ctx, tr("إغلاق مفاجئ بدون خطأ برمجي", "Sudden close without a code error"), body.toString())
        bumpUnseen(ctx)
    }

    private fun bumpUnseen(ctx: Context) {
        val p = prefs(ctx)
        p.edit().putInt(K_UNSEEN, p.getInt(K_UNSEEN, 0) + 1).commit()
    }

    private fun append(ctx: Context, title: String, body: String) {
        synchronized(lock) {
            val file = File(ctx.applicationContext.filesDir, FILE)
            val text = "\n══════ " + title + " ══════\n" + formatTime(System.currentTimeMillis()) + "\n" +
                environment(ctx) + "\n" + body.trimEnd() + "\n"
            FileOutputStream(file, true).use { it.write(text.toByteArray(Charsets.UTF_8)) }
            if (file.length() > MAX_BYTES) {
                // keep the newest part, starting at a line break so no entry begins in the middle of a line
                val kept = file.readText().takeLast(KEEP_BYTES)
                file.writeText(kept.substringAfter('\n', kept))
            }
        }
    }

    private fun trace(error: Throwable): String = Log.getStackTraceString(error).lines().take(40).joinToString("\n")

    private fun formatTime(millis: Long): String = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date(millis))

    private fun memoryLine(ctx: Context): String = try {
        val mb = 1024L * 1024L
        val rt = Runtime.getRuntime()
        val info = ActivityManager.MemoryInfo()
        (ctx.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager).getMemoryInfo(info)
        tr("ذاكرة التطبيق ", "App memory ") + (rt.totalMemory() - rt.freeMemory()) / mb + "/" + rt.maxMemory() / mb + tr(" ميجا • المتاح في الهاتف ", " MB • Free on phone ") +
            info.availMem / mb + tr(" من ", " of ") + info.totalMem / mb + tr(" ميجا", " MB") + (if (info.lowMemory) tr(" (نقص ذاكرة!)", " (low memory!)") else "")
    } catch (e: Throwable) {
        ""
    }

    @Suppress("DEPRECATION")
    private fun versionCode(ctx: Context): Long = try {
        val info = ctx.packageManager.getPackageInfo(ctx.packageName, 0)
        if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else info.versionCode.toLong()
    } catch (e: Throwable) {
        0L
    }

    private fun versionName(ctx: Context): String = try {
        ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName ?: "?"
    } catch (e: Throwable) {
        "?"
    }

    // ------------------------------------------------------------------ the system's record (Android 11+)

    @RequiresApi(30)
    private fun exitReasons(ctx: Context): String {
        val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val list = am.getHistoricalProcessExitReasons(null, 0, 8)
        if (list.isEmpty()) return tr("لا يوجد سجل بعد.", "No log yet.")
        val out = StringBuilder()
        for (info in list) {
            out.append(formatTime(info.timestamp)).append(" — ").append(reasonText(info.reason))
            out.append(" • ").append(importanceText(info.importance)).append('\n')
            val description = info.description
            if (!description.isNullOrBlank()) out.append("   ").append(description).append('\n')
        }
        return out.toString().trimEnd()
    }

    private fun reasonText(reason: Int): String = when (reason) {
        android.app.ApplicationExitInfo.REASON_EXIT_SELF -> tr("التطبيق أنهى نفسه", "The app exited by itself")
        android.app.ApplicationExitInfo.REASON_SIGNALED -> tr("قُتلت العملية بإشارة من النظام", "The process was killed by a system signal")
        android.app.ApplicationExitInfo.REASON_LOW_MEMORY -> tr("أغلقه النظام بسبب نقص الذاكرة", "Closed by the system due to low memory")
        android.app.ApplicationExitInfo.REASON_CRASH -> tr("انهيار (خطأ برمجي)", "Crash (code error)")
        android.app.ApplicationExitInfo.REASON_CRASH_NATIVE -> tr("انهيار في مكتبة أصلية (native)", "Crash in a native library")
        android.app.ApplicationExitInfo.REASON_ANR -> tr("التطبيق لم يستجب (ANR)", "App not responding (ANR)")
        android.app.ApplicationExitInfo.REASON_INITIALIZATION_FAILURE -> tr("فشل بدء التطبيق", "App failed to start")
        android.app.ApplicationExitInfo.REASON_PERMISSION_CHANGE -> tr("تغيير في الأذونات", "Permissions changed")
        android.app.ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> tr("استهلاك مفرط للموارد", "Excessive resource use")
        android.app.ApplicationExitInfo.REASON_USER_REQUESTED -> tr("أغلقه المستخدم (سحبه من التطبيقات الأخيرة أو إيقاف إجباري)", "Closed by the user (swiped from recent apps or force stopped)")
        android.app.ApplicationExitInfo.REASON_USER_STOPPED -> tr("أوقفه المستخدم", "Stopped by the user")
        android.app.ApplicationExitInfo.REASON_DEPENDENCY_DIED -> tr("انتهت عملية يعتمد عليها", "A process it depends on ended")
        android.app.ApplicationExitInfo.REASON_OTHER -> tr("سبب آخر", "Other reason")
        android.app.ApplicationExitInfo.REASON_UNKNOWN -> tr("سبب غير معروف", "Unknown reason")
        else -> tr("رمز السبب $reason", "Reason code $reason")
    }

    private fun importanceText(importance: Int): String = when {
        importance <= ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND -> tr("كان ظاهراً على الشاشة", "Was visible on screen")
        importance <= ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND_SERVICE -> tr("كان ينفذ خدمة أمامية (نقل جارٍ)", "Was running a foreground service (transfer in progress)")
        importance <= ActivityManager.RunningAppProcessInfo.IMPORTANCE_VISIBLE -> tr("كان مرئياً", "Was visible")
        importance <= ActivityManager.RunningAppProcessInfo.IMPORTANCE_SERVICE -> tr("كان يعمل كخدمة في الخلفية", "Was running as a background service")
        else -> tr("كان في الخلفية", "Was in the background")
    }
}

/** The application object: installs the crash notes before anything else runs, and listens for memory warnings. */
class TransferApp : Application() {
    override fun onCreate() {
        super.onCreate()
        CrashLog.install(this)
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        CrashLog.trim(level)
    }

    @Suppress("OVERRIDE_DEPRECATION")
    override fun onLowMemory() {
        super.onLowMemory()
        CrashLog.note(tr("النظام أعلن نقص الذاكرة (onLowMemory)", "The system reported low memory (onLowMemory)"))
    }
}
