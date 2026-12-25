// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) MWMods

package com.mwmods.transfer.android

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import kotlin.concurrent.thread

/**
 * Moves the game data and OBB that were waiting for their app (see PendingData.kt) into Android/data|obb/<package>.
 * Start with DataMover.start(); it picks up everything that can move right now. Progress goes through DataMover.
 * Stop with a plain startService(ACTION_CANCEL) (DataMover.cancel); what was not moved yet stays, ready to continue.
 */
class DataMoveService : Service() {

    private var worker: Thread? = null
    @Volatile private var cancelled = false
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_MOVE -> begin()
            ACTION_CANCEL -> {
                cancelled = true
                if (worker?.isAlive != true) stopSelf()
            }
            else -> stopSelf()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        releaseLock()
        super.onDestroy()
    }

    private fun begin() {
        // startForegroundService() obliges us to call startForeground() quickly, so do it first
        enterForeground()
        if (worker?.isAlive == true) return

        cancelled = false
        acquireLock()
        worker = thread(name = "data-move") {
            try {
                runMoves()
            } catch (e: Throwable) {
                DataMover.haltAll(applicationContext)
                DataMover.publish(null)
                DataMover.report(tr("تعذّر نقل البيانات: ", "Couldn’t move data: ") + (e.message ?: tr("خطأ غير معروف", "Unknown error")))
            } finally {
                releaseLock()
                leaveForeground()
                stopSelf()
                // something may have become ready while this run was finishing
                DataMover.refresh(applicationContext)
            }
        }
    }

    private fun runMoves() {
        val ctx = applicationContext
        val moved = ArrayList<String>()
        val failed = ArrayList<String>()
        var stopped = false
        var lastPublish = 0L
        var lastNotify = 0L

        while (!cancelled) {
            val ready = DataMover.scan(ctx).filter { it.canMove && !it.halted }
            if (ready.isEmpty()) break
            val total = ready.sumOf { it.group.bytes }
            var done = 0L
            for ((index, w) in ready.withIndex()) {
                if (cancelled) {
                    DataMover.halt(w.key)
                    stopped = true
                    continue
                }
                DataMover.publish(MoveProgress(w.key, w.label, done, total, index, ready.size))
                updateNotification(w.label, percentOf(done, total))
                val ok = PendingData.move(ctx, w.group, { cancelled }) { n ->
                    done += n
                    val now = SystemClock.elapsedRealtime()
                    if (now - lastPublish >= 150) {
                        lastPublish = now
                        DataMover.publish(MoveProgress(w.key, w.label, done, total, index, ready.size))
                    }
                    if (now - lastNotify >= 1_000) {
                        lastNotify = now
                        updateNotification(w.label, percentOf(done, total))
                    }
                }
                if (ok) {
                    PendingData.finish(ctx, w.group)
                    moved.add(w.label)
                } else {
                    // stopped or failed: it waits for the "continue" button instead of restarting by itself
                    DataMover.halt(w.key)
                    if (cancelled) stopped = true else failed.add(w.label)
                }
            }
        }

        DataMover.publish(null)
        when {
            failed.isNotEmpty() -> DataMover.report(
                tr("تعذّر نقل بيانات: ", "Couldn’t move data for: ") + failed.distinct().joinToString(tr("، ", ", ")) + ". " + DataTarget.failureHint()
            )
            stopped -> DataMover.report(tr("تم إيقاف النقل، ما لم يُنقل بعد ينتظر زر «متابعة»", "Move stopped, whatever is left waits for the “Continue” button"))
            moved.isNotEmpty() -> DataMover.report(tr("تم نقل بيانات: ", "Data moved for: ") + moved.distinct().joinToString(tr("، ", ", ")))
        }
    }

    private fun percentOf(done: Long, total: Long): Int =
        if (total > 0) (done * 100 / total).toInt().coerceIn(0, 100) else -1

    // ------------------------------------------------------------------ notification

    private fun enterForeground() {
        ensureChannel()
        val notification = buildNotification(tr("جارٍ التحضير…", "Preparing…"), -1)
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    @Suppress("DEPRECATION")
    private fun leaveForeground() {
        if (Build.VERSION.SDK_INT >= 24) stopForeground(STOP_FOREGROUND_REMOVE) else stopForeground(true)
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, tr("نقل بيانات الألعاب", "Moving game data"), NotificationManager.IMPORTANCE_LOW)
            )
        }
    }

    private fun updateNotification(label: String, percent: Int) {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.notify(NOTIFICATION_ID, buildNotification(tr("نقل بيانات «", "Moving data for “") + label + tr("»", "”"), percent))
    }

    private fun immutableFlags(): Int =
        if (Build.VERSION.SDK_INT >= 23) PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        else PendingIntent.FLAG_UPDATE_CURRENT

    private fun buildNotification(text: String, percent: Int): Notification {
        val open = packageManager.getLaunchIntentForPackage(packageName)
            ?.let { PendingIntent.getActivity(this, 0, it, immutableFlags()) }
        val cancel = PendingIntent.getService(
            this, 1, Intent(this, DataMoveService::class.java).setAction(ACTION_CANCEL), immutableFlags()
        )
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(tr("نقل بيانات الألعاب", "Moving game data"))
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(open)
            .addAction(0, tr("إيقاف", "Stop"), cancel)
        if (percent >= 0) builder.setProgress(100, percent, false) else builder.setProgress(0, 0, true)
        return builder.build()
    }

    // ------------------------------------------------------------------ lock

    private fun acquireLock() {
        val power = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "transfer:datamove").also {
            it.setReferenceCounted(false)
            it.acquire(2 * 60 * 60 * 1000L)
        }
    }

    private fun releaseLock() {
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
    }

    companion object {
        const val ACTION_MOVE = "com.mwmods.transfer.MOVE_DATA"
        const val ACTION_CANCEL = "com.mwmods.transfer.CANCEL_MOVE"
        private const val CHANNEL_ID = "datamove"
        private const val NOTIFICATION_ID = 4712
    }
}
