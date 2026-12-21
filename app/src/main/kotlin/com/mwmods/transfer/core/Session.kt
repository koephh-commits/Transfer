// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) MWMods

package com.mwmods.transfer.core

import java.io.BufferedInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.net.ConnectException
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingDeque
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.thread

/*
 * Two-way sessions: after the first scan BOTH phones can send, like SHAREit.
 *
 * The proven one-direction transfer (FileTransferSender / FileTransferReceiver) is untouched. Every
 * batch still travels over its own TCP connection, always dialled by the guest (the phone that
 * scanned the QR), and always with the same encrypted handshake. What is new is the first byte the
 * guest sends inside the encrypted channel, its "mode":
 *
 *   MODE_CONTROL  stays open for the whole session. The host writes CTRL_NOTIFY on it when it has a
 *                 new batch, and the guest answers by dialling MODE_PULL. If the guest closes it, the
 *                 session is over.
 *   MODE_PULL     host -> guest. The host answers with one byte (1 = a batch follows, 0 = nothing
 *                 queued), then the usual offer / accept / files exchange with the host as sender.
 *   MODE_PUSH     guest -> host. The usual exchange with the guest as sender and the host as receiver.
 *
 * Only one batch moves at a time, so the screen of each phone only ever shows one thing. A batch asked
 * for while another is moving (either phone, either direction) is queued and goes right after it, in the
 * order it was asked for: the guest starts every round, so it runs them one by one from a queue, and the
 * host's lock is only a second guard. Pure JVM code, so it is unit-tested on a desktop (SessionTest).
 *
 * When something breaks (Wi-Fi hiccup, a phone that went to sleep, a stalled connection):
 *   - a batch that broke is NOT lost. The guest runs it again by itself a few times (RetryPolicy), the host keeps
 *     its own batch at the front of the queue until the guest fetches it again, and the receiving side keeps what
 *     had already arrived, so the new attempt continues from there (see Resume.kt). "retry" asks for it right now.
 *   - a control channel that vanishes without a goodbye (CTRL_BYE) is a lost network, not a phone that left: both
 *     sides wait for it to come back (the guest dials again) before they give the session up.
 */

/** What a session reports. Called from session threads: implementations must be thread-safe. */
interface SessionListener {
    /** A batch is about to move. [sending] is from this phone's point of view. */
    fun onRoundStarted(sending: Boolean) {}

    /** What this phone accepted of a batch, in the order it arrives: called when a receiving batch starts (again after a break). */
    fun onRoundPlan(sending: Boolean, groups: List<GroupOffer>) {}

    /** The user of either phone cancelled one file of the current batch; the rest carries on. May also be called right after [onRoundPlan]. */
    fun onFileCancelled(sending: Boolean, groupId: Int, fileIndex: Int) {}

    /** The user of either phone paused or resumed one line of the current batch ([fileIndex] -1 = a whole group): the batch waits at it while it is paused. */
    fun onFilePaused(sending: Boolean, groupId: Int, fileIndex: Int, paused: Boolean) {}

    /** Throttled progress of the current batch. */
    fun onProgress(sending: Boolean, doneBytes: Long, totalBytes: Long) {}

    /** Where the lines of the list stand (those that moved since the last call); several files move at once. Throttled with [onProgress]. */
    fun onLinesProgress(sending: Boolean, lines: List<LineProgress>) {}

    /** [offers] is what the other phone offered (only meaningful when receiving). */
    fun onRoundFinished(sending: Boolean, result: TransferResult, offers: List<GroupOffer>) {}

    /** A batch broke and this phone will try it again by itself in [delayMs]; this was failure [attempt] of [maxAttempts]. */
    fun onRoundRetrying(sending: Boolean, error: Throwable, attempt: Int, maxAttempts: Int, delayMs: Long) {}

    /** One batch failed and nothing retries it by itself (any more). The session is alive unless onPeerGone follows. */
    fun onRoundFailed(sending: Boolean, error: Throwable) {}

    /** The connection to the other phone vanished; it is being re-established. onPeerBack or onPeerGone follows. */
    fun onPeerLost() {}

    fun onPeerBack() {}

    /** The other phone left (closed the session, or never came back). */
    fun onPeerGone() {}
}

/** How a phone retries a batch that broke: it waits [delaysMs] one after the other, then leaves it to the user. */
class RetryPolicy(val delaysMs: List<Long> = listOf(2_000L, 5_000L, 10_000L)) {
    val maxAttempts: Int get() = delaysMs.size

    companion object {
        /** No automatic tries: a broken batch waits for the user's "try again". */
        fun off() = RetryPolicy(emptyList())

        /** For weak networks: eight tries over about four minutes. */
        fun persistent() = RetryPolicy(listOf(2_000L, 5_000L, 10_000L, 20_000L, 30_000L, 60_000L, 60_000L, 60_000L))
    }
}

/**
 * Would trying the same batch again help? A tampered record, a malformed offer or another app version would not.
 * A failed handshake does: inside a session the code was already proven (the control channel got in), so a
 * connection that dies while it is being set up is just the network.
 */
internal fun isRetryable(e: Throwable): Boolean =
    e is IOException && e !is VersionMismatchException && e !is SecureChannelException && e !is NonRetryableException

private fun roundListener(listener: SessionListener, sending: Boolean): TransferListener =
    object : TransferListener {
        override fun onConnected() = listener.onRoundStarted(sending)

        override fun onPlan(groups: List<GroupOffer>) = listener.onRoundPlan(sending, groups)

        override fun onFileCancelled(groupId: Int, fileIndex: Int) = listener.onFileCancelled(sending, groupId, fileIndex)

        override fun onFilePaused(groupId: Int, fileIndex: Int, paused: Boolean) = listener.onFilePaused(sending, groupId, fileIndex, paused)

        override fun onProgress(groupId: Int, fileIndex: Int, doneBytes: Long, totalBytes: Long) =
            listener.onProgress(sending, doneBytes, totalBytes)

        override fun onLinesProgress(lines: List<LineProgress>) = listener.onLinesProgress(sending, lines)
    }

/**
 * Remembers what the user accepted of an offer whose transfer broke, so that the retry of that same offer does not ask
 * again (the files go on by themselves).
 */
private class AcceptMemory {
    private val accepted = ConcurrentHashMap<String, Set<Int>>()

    /** The chooser of one receiving round; [seen] gets the offers, [answer] the ids that were accepted. */
    inner class Round(private val ask: (List<GroupOffer>) -> Collection<Int>) {
        var offered: List<GroupOffer> = emptyList()
            private set
        private var key = ""
        private var answer: Set<Int> = emptySet()

        val chooser: (List<GroupOffer>) -> Collection<Int> = { offers ->
            offered = offers
            key = ResumeKeys.offerKey(offers)
            answer = accepted[key] ?: ask(offers).toSet()
            answer
        }

        fun finished() {
            accepted.remove(key)
        }

        fun broke(error: Throwable) {
            if (key.isNotEmpty() && answer.isNotEmpty() && isRetryable(error)) accepted[key] = answer
        }
    }

    fun round(ask: (List<GroupOffer>) -> Collection<Int>) = Round(ask)
}

private const val DEFAULT_GRACE_MS = 180_000L

/**
 * The phone that shows the QR code.
 *
 *   val host = SessionHost(token, firstBatch, resolver, onOffer = { offers -> ids }, listener)
 *   val port = host.start()        // then show SessionLink(ip, port, token).toUri() as a QR code
 *   host.run()                     // blocks until cancel() or until the guest leaves
 *   host.send(moreGroups)          // any time, from any thread (also the main thread: nothing is written on it)
 */
class SessionHost(
    private val token: String,
    initial: List<SendGroup>,
    private val resolver: DestinationResolver,
    private val onOffer: (List<GroupOffer>) -> Collection<Int>,
    private val listener: SessionListener,
    /** How long a vanished guest is waited for before the session is given up. */
    private val graceMs: Long = DEFAULT_GRACE_MS,
    /** How many files this phone moves at once, asked at the start of every batch (the other phone's number can lower it). */
    private val parallelFiles: () -> Int = { 1 }
) {
    private class ControlLink(private val out: DataOutputStream) {
        /** False when the guest can no longer be reached. */
        fun signal(code: Int): Boolean = synchronized(this) {
            try {
                out.writeByte(code)
                out.flush()
                true
            } catch (e: IOException) {
                false
            }
        }
    }

    /**
     * Everything written to the guests' control connections goes through this one thread, in order. [send] and
     * [retry] are called from the screen (the main thread), where Android forbids network writes
     * (NetworkOnMainThreadException closes the app).
     */
    private val signaller: ExecutorService = Executors.newSingleThreadExecutor { task ->
        Thread(task, "session-signal").apply { isDaemon = true }
    }

    /** Name of the thread that last wrote a signal to a guest (tests check that it is never the caller's). */
    @Volatile
    internal var lastSignalThread: String? = null

    private fun signalLater(work: () -> Unit) {
        try {
            signaller.execute {
                lastSignalThread = Thread.currentThread().name
                work()
            }
        } catch (e: RejectedExecutionException) {
            // the session is over: there is nobody left to tell
        }
    }

    /** The batches waiting for the guest. A batch that broke while moving goes back to the FRONT. */
    private val outbox = LinkedBlockingDeque<List<SendGroup>>()
    private val roundLock = ReentrantLock()
    private val sockets: MutableSet<Socket> = Collections.synchronizedSet(HashSet<Socket>())
    private val roundSockets: MutableSet<Socket> = Collections.synchronizedSet(HashSet<Socket>())
    private val controls = CopyOnWriteArrayList<ControlLink>()
    private val acceptMemory = AcceptMemory()
    private val lost = AtomicBoolean(false)

    @Volatile private var cancelled = false
    @Volatile private var peerSeen = false
    @Volatile private var server: ServerSocket? = null

    init {
        if (initial.isNotEmpty()) outbox.add(initial)
    }

    /** Binds the server socket. port = 0 picks a free port. Returns the port actually used. */
    fun start(port: Int = 0): Int {
        val s = ServerSocket()
        s.reuseAddress = true
        s.receiveBufferSize = Protocol.SOCKET_BUFFER
        s.bind(InetSocketAddress(port))
        server = s
        return s.localPort
    }

    /** Ends the session (also what the owner's "done" button does). Makes run() return. */
    fun cancel() {
        val first = !cancelled
        cancelled = true
        val links = controls.toList()
        if (first && links.isNotEmpty()) {
            // say goodbye first (off the caller's thread: it may be the main thread), then close everything
            thread(name = "session-bye", isDaemon = true) {
                links.forEach { it.signal(Protocol.CTRL_BYE) }
                closeEverything()
            }
        } else {
            closeEverything()
        }
    }

    private fun closeEverything() {
        signaller.shutdown()   // what is already queued is still written; later calls are ignored
        runCatching { server?.close() }
        val open = synchronized(sockets) { sockets.toList() }
        open.forEach { runCatching { it.close() } }
    }

    /**
     * Queues a batch for the guest and tells it to come and fetch it. The guest fetches batches one at a
     * time, so this can be called while another round is moving: the batch waits its turn.
     */
    fun send(groups: List<SendGroup>) {
        if (groups.isEmpty()) return
        outbox.add(groups)
        signalLater {
            for (link in controls) {
                if (!link.signal(Protocol.CTRL_NOTIFY)) controls.remove(link)
            }
        }
    }

    /**
     * "Try again now". A batch of ours that broke is waiting at the front of the queue: the guest is asked to fetch it
     * again; and if the batch that broke was one the guest sends us, it is asked to send it again.
     */
    fun retry() {
        signalLater {
            for (link in controls) {
                val ok = (outbox.isEmpty() || link.signal(Protocol.CTRL_NOTIFY)) && link.signal(Protocol.CTRL_RETRY)
                if (!ok) controls.remove(link)
            }
        }
    }

    /** Batches queued with [send] (or at construction) that the guest has not started to fetch yet. */
    fun pendingSends(): Int = outbox.size

    /** The batches that were never delivered, in the order they were queued (for a session that restarts). */
    fun unsentBatches(): List<List<SendGroup>> = outbox.toList()

    /**
     * Accepts connections until [cancel] or until the guest leaves. Throws SocketTimeoutException when
     * nobody authenticated within [waitForPeerMs]; once a guest was seen the session may stay idle forever.
     */
    fun run(waitForPeerMs: Int = 5 * 60_000) {
        val srv = server ?: error("Call start() first")
        srv.soTimeout = waitForPeerMs
        try {
            while (!cancelled) {
                val sock = try {
                    srv.accept()
                } catch (e: SocketTimeoutException) {
                    if (peerSeen) continue else throw e
                } catch (e: SocketException) {
                    if (cancelled) break else throw e
                }
                thread(name = "session-conn", isDaemon = true) { handle(sock) }
            }
        } finally {
            runCatching { srv.close() }
            closeEverything()
        }
    }

    private fun handle(sock: Socket) {
        sockets.add(sock)
        try {
            sock.tcpNoDelay = true
            sock.sendBufferSize = Protocol.SOCKET_BUFFER
            sock.soTimeout = Protocol.HANDSHAKE_TIMEOUT_MS
            val rawIn = BufferedInputStream(sock.getInputStream(), Protocol.BUFFER_SIZE)
            val channel = Handshake.asServer(rawIn, sock.getOutputStream(), token)
            val mode = channel.input.readUnsignedByte()
            peerSeen = true
            when (mode) {
                Protocol.MODE_CONTROL -> serveControl(sock, channel)
                Protocol.MODE_PULL, Protocol.MODE_PUSH -> {
                    // The guest runs one round at a time and only dials a new one when the previous is over for it,
                    // so any round still open on our side is dead (a connection that broke without telling us).
                    closeStaleRounds(sock)
                    if (mode == Protocol.MODE_PULL) servePull(sock, channel) else servePush(sock, channel)
                }
            }
        } catch (e: Throwable) {
            // wrong code, a stray connection or a phone that went away: the round handlers report
            // their own failures, and a background thread must never crash the app
        } finally {
            sockets.remove(sock)
            roundSockets.remove(sock)
            runCatching { sock.close() }
        }
    }

    private fun closeStaleRounds(current: Socket) {
        val stale = synchronized(roundSockets) {
            val others = roundSockets.filter { it !== current }
            roundSockets.add(current)
            others
        }
        stale.forEach { runCatching { it.close() } }
    }

    private fun serveControl(sock: Socket, channel: SecureStreams) {
        val link = ControlLink(channel.output)
        controls.add(link)
        if (lost.getAndSet(false)) listener.onPeerBack()
        sock.soTimeout = 0
        var goodbye = false
        try {
            sock.keepAlive = true
            if (!outbox.isEmpty()) link.signal(Protocol.CTRL_NOTIFY)
            // the guest only ever says goodbye here: this read also notices the moment it hangs up
            while (true) {
                if (channel.input.readUnsignedByte() == Protocol.CTRL_BYE) {
                    goodbye = true
                    break
                }
            }
        } catch (e: IOException) {
            // vanished
        } finally {
            controls.remove(link)
        }
        if (cancelled) return
        if (goodbye) {
            listener.onPeerGone()
            cancel()
        } else if (controls.isEmpty()) {
            waitForReturn()
        }
    }

    /** The guest vanished without a goodbye: give it [graceMs] to dial again. */
    private fun waitForReturn() {
        if (!lost.compareAndSet(false, true)) return   // another handler already waits
        listener.onPeerLost()
        val deadline = System.nanoTime() + graceMs * 1_000_000L
        while (!cancelled && lost.get() && System.nanoTime() < deadline) {
            try {
                Thread.sleep(100)
            } catch (e: InterruptedException) {
                return
            }
        }
        if (cancelled) return
        if (lost.compareAndSet(true, false)) {
            listener.onPeerGone()
            cancel()
        }
    }

    /** The batch that is moving right now (one at a time), whichever way it goes. */
    @Volatile private var activeRound: RoundControl? = null

    /**
     * Cancels one file of the batch that is moving right now; the rest carries on. From any thread, never blocks.
     * true = cancelled, false = that file already ended (or is not in the batch), null = no batch is moving at this moment.
     */
    fun cancelFile(groupId: Int, fileIndex: Int): Boolean? = activeRound?.cancelFile(groupId, fileIndex)

    /**
     * Pauses or resumes one line of the batch that is moving right now (a file, or with [fileIndex] -1 a whole group); while
     * it is paused the batch waits at it. From any thread, never blocks. true = done, false = it cannot be paused (it ended
     * or is not in the batch), null = no batch is moving at this moment.
     */
    fun pauseFile(groupId: Int, fileIndex: Int, paused: Boolean): Boolean? = activeRound?.pauseFile(groupId, fileIndex, paused)

    /** The guest asked for the next queued batch. */
    private fun servePull(sock: Socket, channel: SecureStreams) {
        roundLock.lock()
        var batch: List<SendGroup>? = null
        try {
            batch = outbox.poll()
            channel.output.writeByte(if (batch == null) 0 else 1)
            channel.output.flush()
            if (batch == null) return
            val sender = FileTransferSender(token, batch, roundListener(listener, true), parallelFiles = parallelFiles())
            activeRound = sender
            val result = sender.transmit(sock, channel)
            listener.onRoundFinished(true, result, emptyList())
        } catch (e: AckLostException) {
            listener.onRoundFinished(true, TransferResult(e.accepted, emptyList()), emptyList())
        } catch (e: Throwable) {
            // The batch is not lost: it waits at the front of the queue until the guest asks for it again, and the
            // guest keeps what it already received, so the next try carries on from there.
            if (batch != null && isRetryable(e)) outbox.addFirst(batch)
            if (!cancelled) listener.onRoundFailed(true, e)
        } finally {
            activeRound = null
            roundLock.unlock()
        }
    }

    /** The guest wants to send us something. */
    private fun servePush(sock: Socket, channel: SecureStreams) {
        sock.soTimeout = Protocol.IO_TIMEOUT_MS
        roundLock.lock()
        try {
            val round = acceptMemory.round(onOffer)
            val receiver = FileTransferReceiver(
                link = SessionLink("", 0, token),
                resolver = resolver,
                chooser = round.chooser,
                listener = roundListener(listener, false),
                parallelFiles = parallelFiles()
            )
            activeRound = receiver
            try {
                val result = receiver.collect(sock, channel)
                round.finished()
                listener.onRoundFinished(false, result, round.offered)
            } catch (e: Throwable) {
                round.broke(e)
                throw e
            }
        } catch (e: Throwable) {
            if (!cancelled) listener.onRoundFailed(false, e)
        } finally {
            activeRound = null
            roundLock.unlock()
        }
    }
}

/**
 * The phone that scanned the QR code.
 *
 *   val guest = SessionGuest(link, resolver, onOffer = { offers -> ids }, listener)
 *   guest.run()                    // blocks until cancel() or until the host leaves; throws if it cannot connect
 *   guest.send(groups)             // any time, from any thread
 */
class SessionGuest(
    private val link: SessionLink,
    private val resolver: DestinationResolver,
    private val onOffer: (List<GroupOffer>) -> Collection<Int>,
    private val listener: SessionListener,
    private val retryPolicy: RetryPolicy = RetryPolicy(),
    /** How long a vanished host is dialled again before the session is given up. */
    private val graceMs: Long = DEFAULT_GRACE_MS,
    /** How many files this phone moves at once, asked at the start of every batch (the other phone's number can lower it). */
    private val parallelFiles: () -> Int = { 1 }
) {
    private class Connection(val sock: Socket, val channel: SecureStreams)

    /** What the guest has to do next. */
    private sealed class Task {
        /** The host said it has a batch for us. */
        object Pull : Task()

        /** A batch this phone wants to send. */
        class Push(val groups: List<SendGroup>) : Task()
    }

    private val sockets: MutableSet<Socket> = Collections.synchronizedSet(HashSet<Socket>())

    /**
     * Every round (what the host sends us, what we send the host) starts with the guest dialling, so the
     * guest decides when each one begins. One worker takes the tasks in the order they were asked for and
     * dials only when the previous round is over: a batch queued while another is moving simply waits here
     * (it may wait for as long as the other takes) instead of holding a connection that would time out.
     */
    private val tasks = LinkedBlockingQueue<Task>()
    private val acceptMemory = AcceptMemory()

    /** The round that broke and has not been run again yet (what "retry" runs). */
    @Volatile private var lastFailed: Task? = null

    /** The round the worker is running right now. */
    @Volatile private var current: Task? = null

    /** The worker is sleeping before its next automatic try; "retry" cuts the sleep short. */
    @Volatile private var waitingRetry = false
    private val nudge = Semaphore(0)

    @Volatile private var control: Connection? = null
    @Volatile private var cancelled = false
    @Volatile private var finished = false

    fun cancel() {
        val first = !cancelled
        cancelled = true
        finished = true
        nudge.release()
        val c = control
        if (first && c != null) {
            // say goodbye first (off the caller's thread: it may be the main thread), then close everything
            thread(name = "session-bye", isDaemon = true) {
                runCatching {
                    synchronized(c) {
                        c.channel.output.writeByte(Protocol.CTRL_BYE)
                        c.channel.output.flush()
                    }
                }
                closeAll()
            }
        } else {
            closeAll()
        }
    }

    /**
     * Connects, then serves the session. Throws when the host cannot be reached or rejects the code
     * (HandshakeException, ConnectException, ...). After that, a host that disappears is reported
     * through onPeerGone and run() returns normally.
     */
    fun run() {
        var conn = dial(Protocol.MODE_CONTROL)
        control = conn
        thread(name = "session-worker", isDaemon = true) { work() }
        var hostLeft = false
        while (!cancelled) {
            try {
                conn.sock.soTimeout = 0
                conn.sock.keepAlive = true
                loop@ while (!cancelled) {
                    when (conn.channel.input.readUnsignedByte()) {
                        Protocol.CTRL_NOTIFY -> tasks.add(Task.Pull)
                        Protocol.CTRL_RETRY -> retryPush()
                        Protocol.CTRL_BYE -> {
                            hostLeft = true
                            break@loop
                        }
                    }
                }
            } catch (e: IOException) {
                // the connection is gone
            } finally {
                drop(conn.sock)
            }
            if (cancelled || hostLeft) break

            // It vanished without a goodbye: most likely the network. Dial again until the grace time is over.
            listener.onPeerLost()
            val again = reconnect() ?: break
            conn = again
            control = again
            listener.onPeerBack()
            runFailedAgain()
        }
        // From here on nothing new starts and a round that fails because the host left is not reported
        // (set before onPeerGone, so "the other phone left" is always the last word the listener hears).
        finished = true
        nudge.release()
        if (!cancelled) listener.onPeerGone()
        closeAll()
    }

    /**
     * Queues a batch for the host, to be sent as soon as the round in progress (if any) is over. It can be
     * called at any time, also before the connection is up and while this phone is still receiving.
     * Batches go in the order they were queued.
     */
    fun send(groups: List<SendGroup>) {
        if (groups.isEmpty()) return
        tasks.add(Task.Push(groups))
    }

    /** Batches queued with [send] that have not started yet. */
    fun pendingSends(): Int = tasks.count { it is Task.Push }

    /**
     * The batches this phone wanted to send and that never got through (the one that broke, then the queued ones),
     * for a session that is started again after this one ended.
     */
    fun unsentBatches(): List<List<SendGroup>> {
        val out = ArrayList<List<SendGroup>>()
        fun add(task: Task?) {
            if (task is Task.Push && out.none { it === task.groups }) out.add(task.groups)
        }
        add(current)       // the one that was moving when the session ended
        add(lastFailed)
        tasks.forEach { add(it) }
        return out
    }

    /**
     * "Try again now": cuts the wait before an automatic retry short, or, when the retries ran out, runs the batch
     * that broke again. What had already arrived is not sent twice.
     */
    fun retry() {
        if (waitingRetry) {
            nudge.release()
            return
        }
        runFailedAgain()
    }

    /** The batch this phone sends (the host asked for it again) or fetches (the connection is back). */
    private fun runFailedAgain() {
        if (waitingRetry) return   // the worker is about to run it by itself
        val task = lastFailed ?: return
        lastFailed = null
        tasks.add(task)
    }

    private fun retryPush() {
        if (lastFailed is Task.Push) runFailedAgain()
    }

    private fun work() {
        while (!finished) {
            val task = tasks.poll(WORKER_TICK_MS, TimeUnit.MILLISECONDS) ?: continue
            current = task
            try {
                runWithRetries(task)
            } finally {
                current = null
            }
        }
    }

    private fun runWithRetries(task: Task) {
        val sending = task is Task.Push
        var attempt = 0
        while (!finished) {
            try {
                when (task) {
                    is Task.Pull -> pull()
                    is Task.Push -> push(task.groups)
                }
                if (lastFailed === task) lastFailed = null
                return
            } catch (e: Throwable) {
                if (finished) return
                val again = isRetryable(e)
                if (again) lastFailed = task
                if (!again || attempt >= retryPolicy.maxAttempts) {
                    listener.onRoundFailed(sending, e)
                    return
                }
                val delay = retryPolicy.delaysMs[attempt]
                attempt++
                listener.onRoundRetrying(sending, e, attempt, retryPolicy.maxAttempts, delay)
                nudge.drainPermits()
                waitingRetry = true
                try {
                    nudge.tryAcquire(delay, TimeUnit.MILLISECONDS)
                } finally {
                    waitingRetry = false
                }
            }
        }
    }

    /** The batch that is moving right now (one at a time), whichever way it goes. */
    @Volatile private var activeRound: RoundControl? = null

    /**
     * Cancels one file of the batch that is moving right now; the rest carries on. From any thread, never blocks.
     * true = cancelled, false = that file already ended (or is not in the batch), null = no batch is moving at this moment.
     */
    fun cancelFile(groupId: Int, fileIndex: Int): Boolean? = activeRound?.cancelFile(groupId, fileIndex)

    /**
     * Pauses or resumes one line of the batch that is moving right now (a file, or with [fileIndex] -1 a whole group); while
     * it is paused the batch waits at it. From any thread, never blocks. true = done, false = it cannot be paused (it ended
     * or is not in the batch), null = no batch is moving at this moment.
     */
    fun pauseFile(groupId: Int, fileIndex: Int, paused: Boolean): Boolean? = activeRound?.pauseFile(groupId, fileIndex, paused)

    private fun push(groups: List<SendGroup>) {
        val round = dial(Protocol.MODE_PUSH)
        try {
            val sender = FileTransferSender(link.token, groups, roundListener(listener, true), parallelFiles = parallelFiles())
            activeRound = sender
            val result = try {
                sender.transmit(round.sock, round.channel)
            } catch (e: AckLostException) {
                TransferResult(e.accepted, emptyList())
            }
            listener.onRoundFinished(true, result, emptyList())
        } finally {
            activeRound = null
            drop(round.sock)
        }
    }

    /** The host said it has a batch for us. */
    private fun pull() {
        val round = dial(Protocol.MODE_PULL)
        try {
            // the host is normally free (rounds run one by one), but may still be closing the previous one
            round.sock.soTimeout = Protocol.USER_DECISION_TIMEOUT_MS
            val hasBatch = round.channel.input.readUnsignedByte()
            round.sock.soTimeout = Protocol.IO_TIMEOUT_MS
            if (hasBatch == 0) return

            val memory = acceptMemory.round(onOffer)
            val receiver = FileTransferReceiver(
                link = link,
                resolver = resolver,
                chooser = memory.chooser,
                listener = roundListener(listener, false),
                parallelFiles = parallelFiles()
            )
            activeRound = receiver
            try {
                val result = receiver.collect(round.sock, round.channel)
                memory.finished()
                listener.onRoundFinished(false, result, memory.offered)
            } catch (e: Throwable) {
                memory.broke(e)
                throw e
            }
        } finally {
            activeRound = null
            drop(round.sock)
        }
    }

    private fun dial(mode: Int): Connection {
        if (cancelled || finished) throw IOException("Session over")
        val sock = Socket()
        sockets.add(sock)
        try {
            sock.tcpNoDelay = true
            sock.receiveBufferSize = Protocol.SOCKET_BUFFER
            sock.sendBufferSize = Protocol.SOCKET_BUFFER
            sock.soTimeout = Protocol.IO_TIMEOUT_MS
            sock.connect(InetSocketAddress(link.host, link.port), CONNECT_TIMEOUT_MS)
            // The same buffered stream serves the plaintext handshake and the encrypted records afterwards.
            val rawIn = BufferedInputStream(sock.getInputStream(), Protocol.BUFFER_SIZE)
            val channel = Handshake.asClient(rawIn, sock.getOutputStream(), link.token)
            channel.output.writeByte(mode)
            channel.output.flush()
            return Connection(sock, channel)
        } catch (e: Throwable) {
            drop(sock)
            throw e
        }
    }

    /** Dials the control channel again until it answers, the grace time is over, or the host is certainly gone. */
    private fun reconnect(): Connection? {
        val deadline = System.nanoTime() + graceMs * 1_000_000L
        while (!cancelled && System.nanoTime() < deadline) {
            try {
                Thread.sleep(RECONNECT_TICK_MS)
            } catch (e: InterruptedException) {
                return null
            }
            if (cancelled) break
            try {
                return dial(Protocol.MODE_CONTROL)
            } catch (e: VersionMismatchException) {
                return null
            } catch (e: ConnectException) {
                // "refused": the phone answers but nobody listens any more, so the host ended the session
                if (e.message?.contains("refused", ignoreCase = true) == true) return null
            } catch (e: Throwable) {
                // not reachable for now (Wi-Fi still down): keep trying
            }
        }
        return null
    }

    private fun drop(sock: Socket) {
        sockets.remove(sock)
        runCatching { sock.close() }
    }

    private fun closeAll() {
        val open = synchronized(sockets) { sockets.toList() }
        open.forEach { runCatching { it.close() } }
    }

    private companion object {
        const val CONNECT_TIMEOUT_MS = 10_000

        /** How often the worker looks at "is the session over?" while nothing is queued. */
        const val WORKER_TICK_MS = 500L

        /** Pause between two attempts to get the control channel back. */
        const val RECONNECT_TICK_MS = 1_000L
    }
}
