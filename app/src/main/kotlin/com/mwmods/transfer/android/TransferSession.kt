// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) MWMods

package com.mwmods.transfer.android

import com.mwmods.transfer.core.BatchItem
import com.mwmods.transfer.core.BrowserClient
import com.mwmods.transfer.core.FileSource
import com.mwmods.transfer.core.GroupOffer
import com.mwmods.transfer.core.SendGroup
import com.mwmods.transfer.core.SessionLink
import com.mwmods.transfer.core.TransferResult
import com.mwmods.transfer.core.WifiCredentials
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit

enum class Role { SEND, RECEIVE }

/**
 * An app that arrived intact (every split present and CRC-verified). Ready for ApkInstaller.
 * [icon] (base64 PNG) and [versionName] come from the phone that sent it, so the card looks right before the app
 * exists on this phone.
 */
data class ReceivedApp(
    val packageName: String,
    val label: String,
    val apkFiles: List<File>,
    val icon: String? = null,
    val versionName: String? = null,
    val versionCode: Long = 0L
)

/** Why a transfer is on hold. */
enum class InterruptKind {
    /** The app tries again by itself, at [TransferState.Interrupted.nextTryAtMs]. */
    AUTO,

    /** The other phone cannot be reached right now; the app keeps looking for it. */
    PEER_LOST,

    /** The automatic tries are over (or it is the other phone's turn to ask again): "try again" is up to the user. */
    MANUAL
}

/** What a finished session still allows when the connection ended before everything went through. */
enum class RestartKind {
    NONE,

    /** This phone scanned the code: connect to the other phone again and carry on. */
    RECONNECT,

    /** This phone showed the code: show a new code for what did not get through. */
    RESEND
}

/** A browser that opened the shared page. userAgent is what the browser said about itself. */
data class BrowserDevice(
    val id: String,
    val ip: String,
    val userAgent: String,
    val state: BrowserClient.State,
    val downloadedBytes: Long,
    val uploadedBytes: Long
)

sealed interface TransferState {
    object Idle : TransferState
    /** Setting up the network (starting the hotspot / joining the sender's Wi-Fi). */
    data class Preparing(val message: String, val tip: String? = null) : TransferState
    /** Sender is listening: show the QR code. */
    data class WaitingForReceiver(val link: SessionLink) : TransferState
    /** Receiver: the sender's offer is on screen; answer with TransferSession.accept(ids). */
    data class ChooseWhatToReceive(val offers: List<GroupOffer>, val note: String? = null) : TransferState
    /**
     * A batch is moving. [items] is the list of what it holds (empty until the receiving phone knows what it accepted,
     * and while sending): the screen draws one progress line per item, each item carrying its own bytes (several files
     * can be moving at once), see BatchItem. [doneBytes] / [totalBytes] are the whole batch.
     */
    data class Running(
        val role: Role,
        val doneBytes: Long,
        val totalBytes: Long,
        val items: List<BatchItem> = emptyList()
    ) : TransferState
    /**
     * A batch broke in the middle (Wi-Fi dropped, a phone slept...). Nothing is lost: what arrived is kept and the
     * next try goes on from there. [kind] says who tries again; [attempt] / [maxAttempts] count the automatic tries.
     */
    data class Interrupted(
        val role: Role,
        val kind: InterruptKind,
        val reason: String,
        val attempt: Int = 0,
        val maxAttempts: Int = 0,
        /** SystemClock.elapsedRealtime() at which the next automatic try starts (kind == AUTO). */
        val nextTryAtMs: Long = 0L,
        val doneBytes: Long = 0L,
        val totalBytes: Long = 0L
    ) : TransferState
    /**
     * One batch is done. [sessionOpen] = the two phones are still connected, so either can send more
     * (the screen then offers "send files"); [note] is a short message (a failed batch, the other phone left).
     */
    data class Finished(
        val role: Role,
        val result: TransferResult,
        val receivedApps: List<ReceivedApp>,
        val sessionOpen: Boolean = false,
        val note: String? = null,
        /** The connection ended with something not delivered: what the screen can offer to carry on. */
        val restart: RestartKind = RestartKind.NONE
    ) : TransferState
    /**
     * The phone serves a web page for people without the app. [wifi] is set when the app made its own
     * network (the other device must join it first); null = an existing network is being used.
     */
    data class BrowserSharing(
        val url: String,
        val wifi: WifiCredentials?,
        val canDownload: Boolean,
        val canUpload: Boolean,
        val devices: List<BrowserDevice>,
        val activity: String?,
        /** Download names on offer right now. */
        val offered: List<String> = emptyList(),
        /** Addresses that opened a connection to this phone so far. Empty = nothing has reached the phone yet. */
        val reached: List<String> = emptyList(),
        /** The network interface [url] belongs to (wlan0, swlan0...), shown to help find a wrong network. */
        val iface: String? = null,
        /** The same page on this phone's other addresses, for when the first one does not open. */
        val altUrls: List<String> = emptyList()
    ) : TransferState
    data class Failed(val message: String, val fix: NetworkFix = NetworkFix.NONE) : TransferState
}

/**
 * The UI fills in pendingSend / pendingReceive and starts TransferService;
 * the service reports back through [state]. Everything lives in one process, so plain fields are enough.
 */
object TransferSession {
    private val _state = MutableStateFlow<TransferState>(TransferState.Idle)
    val state: StateFlow<TransferState> = _state.asStateFlow()

    @Volatile var pendingSend: List<SendGroup> = emptyList()
    @Volatile var pendingReceive: SessionLink? = null

    /**
     * Batches that did not get through when a session ended (the one that broke, then the queued ones). "Carry on"
     * starts a new session with them; what the other phone had already received is not sent again.
     */
    @Volatile internal var unsentBatches: List<List<SendGroup>> = emptyList()

    /** While a session is alive: "try again now" (cuts the wait before an automatic try, or runs the broken batch again). */
    @Volatile internal var retrier: (() -> Unit)? = null

    /** While a session is alive: the user cancelled one line of the progress list (a file, or an app with its data). */
    @Volatile internal var itemCanceller: ((BatchItem) -> Unit)? = null

    /** While a session is alive: the user paused (true) or resumed (false) one line of the progress list. */
    @Volatile internal var itemPauser: ((BatchItem, Boolean) -> Unit)? = null

    /** Browser mode: files to offer for download, and whether browsers may upload to this phone. */
    @Volatile var pendingBrowserFiles: List<FileSource> = emptyList()
    @Volatile var pendingBrowserUploads: Boolean = false
    @Volatile internal var browserDecider: ((String, Boolean) -> Unit)? = null

    /** Browser mode, while it runs: more files to offer for download (the owner picked them after the start). */
    @Volatile internal var browserAdder: ((List<FileSource>) -> Unit)? = null

    /** App-to-app, while connected: send another batch to the other phone (works from either side). */
    @Volatile internal var moreSender: ((List<SendGroup>) -> Unit)? = null

    private val decisions = ArrayBlockingQueue<List<Int>>(1)

    private val _queued = MutableStateFlow(0)

    /**
     * Batches this phone asked to send that have not started yet. They go one after the other, right after
     * the transfer in progress, so a phone can queue files while it is still receiving.
     */
    val queued: StateFlow<Int> = _queued.asStateFlow()

    internal fun post(newState: TransferState) {
        CrashLog.state(newState::class.java.simpleName)   // a note of what the app was doing, for the diagnostics log
        _state.value = newState
    }

    internal fun postQueued(count: Int) {
        _queued.value = count
    }

    fun reset() {
        _state.value = TransferState.Idle
        _queued.value = 0
        // nothing is left to carry on with once the user has left the screen that offered it
        unsentBatches = emptyList()
        restartExtra = emptyList()
        restartPush = emptyList()
    }

    /** Offers more files to the browsers that are connected (or will connect). */
    fun addBrowserFiles(files: List<FileSource>) {
        browserAdder?.invoke(files)
    }

    /**
     * Sends another batch over the open connection, without scanning anything again. Allowed while a
     * transfer is running: the batch is queued and starts when the current one is over.
     */
    fun sendMore(groups: List<SendGroup>) {
        moreSender?.invoke(groups)
    }

    /**
     * "Cancel this file" on one line of the list. Only that line stops; the rest of the batch carries on. Returns at
     * once (the work is done on another thread), the screen changes when the state is posted.
     */
    fun cancelItem(item: BatchItem) {
        itemCanceller?.invoke(item)
    }

    /**
     * ⏸ / ▶ on one line of the list. Pausing a file that is moving stops it at that byte (the connection stays open, the
     * other files carry on, and its place goes to the next file) and resuming carries on from there; a paused file that has
     * not started is passed over until it is resumed. Either phone can resume what the other paused. Returns at once.
     */
    fun pauseItem(item: BatchItem, paused: Boolean) {
        itemPauser?.invoke(item, paused)
    }

    /** "Try again now" on the screen of a transfer that broke. */
    fun retryNow() {
        retrier?.invoke()
    }

    /**
     * Carries on after the connection ended with something not delivered. Returns the action to start the service
     * with, or null when there is nothing to carry on with.
     */
    fun prepareRestart(kind: RestartKind): String? {
        val left = unsentBatches
        return when (kind) {
            RestartKind.RECONNECT -> {
                if (pendingReceive == null) return null
                restartPush = left          // what this phone wanted to send goes out again once it is connected
                unsentBatches = emptyList()
                TransferService.ACTION_RECEIVE
            }
            RestartKind.RESEND -> {
                if (left.isEmpty()) return null
                pendingSend = left.first()
                restartExtra = left.drop(1)
                unsentBatches = emptyList()
                TransferService.ACTION_SEND
            }
            RestartKind.NONE -> null
        }
    }

    /** Batches that follow [pendingSend] when a session is started again. */
    @Volatile internal var restartExtra: List<List<SendGroup>> = emptyList()

    /** Batches a phone that scanned the code sends again right after it connected again. */
    @Volatile internal var restartPush: List<List<SendGroup>> = emptyList()

    /** Owner's answer to "this device wants to connect" (allow = false also cuts off a connected device). */
    fun decideBrowserDevice(id: String, allow: Boolean) {
        browserDecider?.invoke(id, allow)
    }

    /** Receiver UI: ids of the groups to receive (empty list = decline everything). */
    fun accept(ids: List<Int>) {
        decisions.clear()
        decisions.offer(ids)
    }

    /** Called on the transfer thread: shows the offer and blocks until the user decides. */
    internal fun askUser(offers: List<GroupOffer>, timeoutMs: Long, note: String? = null): List<Int> {
        decisions.clear()
        post(TransferState.ChooseWhatToReceive(offers, note))
        return decisions.poll(timeoutMs, TimeUnit.MILLISECONDS) ?: emptyList()
    }
}
