// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) MWMods

package com.mwmods.transfer.core

import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.Random
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/** Sessions on a network that breaks: the batch is tried again by itself and goes on from where it stopped. */
class SessionRetryTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val toStop = ArrayList<() -> Unit>()

    @After
    fun cleanUp() {
        toStop.forEach { runCatching { it() } }
    }

    private class Round(val sending: Boolean, val result: TransferResult)

    private class Recorder : SessionListener {
        val rounds = LinkedBlockingQueue<Round>()
        val failures = LinkedBlockingQueue<Throwable>()
        val retrying = AtomicInteger()
        val lost = CountDownLatch(1)
        val back = CountDownLatch(1)
        val gone = CountDownLatch(1)

        override fun onRoundFinished(sending: Boolean, result: TransferResult, offers: List<GroupOffer>) {
            rounds.add(Round(sending, result))
        }

        override fun onRoundRetrying(sending: Boolean, error: Throwable, attempt: Int, maxAttempts: Int, delayMs: Long) {
            retrying.incrementAndGet()
        }

        override fun onRoundFailed(sending: Boolean, error: Throwable) {
            failures.add(error)
        }

        override fun onPeerLost() = lost.countDown()
        override fun onPeerBack() = back.countDown()
        override fun onPeerGone() = gone.countDown()

        fun nextRound(seconds: Long = 20): Round {
            val round = rounds.poll(seconds, TimeUnit.SECONDS)
            assertNotNull("no round finished in time; failures=$failures retrying=${retrying.get()}", round)
            return round!!
        }
    }

    private class Resolver(val root: File, val ledgerInUse: ResumeLedger = MemoryLedger()) : DestinationResolver {
        override fun sinkFor(group: GroupOffer): FileSink = JavaFileSink(root, resumable = true)
        override fun ledger(): ResumeLedger = ledgerInUse
    }

    private fun randomDir(name: String, fileName: String, size: Int): File {
        val dir = tmp.newFolder(name)
        val bytes = ByteArray(size)
        Random(size.toLong()).nextBytes(bytes)
        File(dir, fileName).writeBytes(bytes)
        return dir
    }

    private fun group(dir: File) = SendGroup(1, GroupKind.FILE, "Files", emptyMap(), JavaFileSource.fromDirectory(dir))

    private val acceptAll: (List<GroupOffer>) -> Collection<Int> = { offers -> offers.map { it.id } }
    private val quick = RetryPolicy(listOf(50L, 50L, 50L))

    private fun finals(dir: File) =
        dir.walkTopDown().filter { it.isFile && !JavaFileSink.isPartName(it.name) }.map { it.name }.sorted().toList()

    @Test
    fun aBatchTheHostSends_breaksAndIsFetchedAgainByTheGuest_continuingWhereItStopped() {
        val size = 4_000_000
        val hostSrc = randomDir("hostSrc", "big.bin", size)
        val guestOut = tmp.newFolder("guestOut")
        val token = Protocol.newToken()

        val hostEvents = Recorder()
        val host = SessionHost(token, listOf(group(hostSrc)), Resolver(tmp.newFolder("hostOut")), acceptAll, hostEvents)
        toStop.add { host.cancel() }
        val port = host.start()
        thread(isDaemon = true) { runCatching { host.run(10_000) } }

        val proxy = FlakyProxy(port)
        toStop.add { proxy.close() }

        // the control channel connects first (cutAfter counts only what travels to the guest afterwards)
        val guestEvents = Recorder()
        val guest = SessionGuest(
            SessionLink("127.0.0.1", proxy.port, token), Resolver(guestOut), acceptAll, guestEvents, quick
        )
        toStop.add { guest.cancel() }
        proxy.cutAfter(1_500_000)   // the connection that carries the bytes dies in the middle of the file
        thread(isDaemon = true) { runCatching { guest.run() } }

        val received = guestEvents.nextRound()
        assertTrue(!received.sending && received.result.ok)
        assertTrue("the guest retried by itself", guestEvents.retrying.get() >= 1)
        assertTrue("nothing was reported as failed to the user: ${guestEvents.failures}", guestEvents.failures.isEmpty())
        assertEquals(1, proxy.cuts)
        assertArrayEquals(File(hostSrc, "big.bin").readBytes(), File(guestOut, "big.bin").readBytes())
        // it did not start over: well under (cut point + the whole file)
        assertTrue("moved ${proxy.bytesToClient} bytes for a $size bytes file", proxy.bytesToClient < size + 600_000)
        // the host saw its batch go through in the end, once
        assertTrue(hostEvents.nextRound().sending)
        assertEquals(0, host.pendingSends())
    }

    @Test
    fun aBatchTheGuestSends_breaks_andTheUserIsNotAskedAgain() {
        val size = 40_000_000   // big enough that the cut (made once 800 KB are written) really lands half way
        val guestSrc = randomDir("guestSrc", "big.bin", size)
        val hostOut = tmp.newFolder("hostOut")
        val token = Protocol.newToken()

        val asked = AtomicInteger()
        val hostEvents = Recorder()
        val host = SessionHost(
            token, emptyList(), Resolver(hostOut),
            { offers ->
                asked.incrementAndGet()
                offers.map { it.id }
            },
            hostEvents
        )
        toStop.add { host.cancel() }
        val port = host.start()
        thread(isDaemon = true) { runCatching { host.run(10_000) } }

        val proxy = FlakyProxy(port)
        toStop.add { proxy.close() }
        val guestEvents = Recorder()
        val guest = SessionGuest(SessionLink("127.0.0.1", proxy.port, token), Resolver(tmp.newFolder("guestOut")), acceptAll, guestEvents, quick)
        toStop.add { guest.cancel() }
        guest.send(listOf(group(guestSrc)))
        proxy.cutAfter(0)   // armed below, once the control channel is up
        proxy.resetCount()
        proxy.cutAfter(1_000_000, allConnections = false)
        // the guest -> host direction is the one that carries the file, so cut by what the HOST sends back? No:
        // the proxy counts sender -> receiver bytes, which for a push are the (small) answers. Cut the round
        // by severing it from the outside instead, once the host has taken part of the file.
        thread(isDaemon = true) { runCatching { guest.run() } }

        val partTaken = CountDownLatch(1)
        thread(isDaemon = true) {
            // wait until the host has written part of the file, then cut every connection like a dropped Wi-Fi
            val deadline = System.nanoTime() + 20_000_000_000L
            while (System.nanoTime() < deadline) {
                val part = hostOut.listFiles()?.firstOrNull { JavaFileSink.isPartName(it.name) }
                if (part != null && part.length() > 800_000) {
                    proxy.severAll()
                    partTaken.countDown()
                    return@thread
                }
                Thread.sleep(2)
            }
        }
        assertTrue("the host never took part of the file", partTaken.await(25, TimeUnit.SECONDS))

        val received = hostEvents.nextRound()
        assertTrue(!received.sending && received.result.ok)
        assertArrayEquals(File(guestSrc, "big.bin").readBytes(), File(hostOut, "big.bin").readBytes())
        assertEquals("the retry of the same batch is accepted without asking again", 1, asked.get())
        assertTrue(guestEvents.rounds.poll(10, TimeUnit.SECONDS)!!.sending)
    }

    @Test
    fun aNetworkThatGoesDown_isWaitedFor_andTheBatchContinuesWhenItIsBack() {
        val size = 4_000_000
        val hostSrc = randomDir("hostSrc", "big.bin", size)
        val guestOut = tmp.newFolder("guestOut")
        val token = Protocol.newToken()

        val hostEvents = Recorder()
        val host = SessionHost(token, listOf(group(hostSrc)), Resolver(tmp.newFolder("hostOut")), acceptAll, hostEvents, graceMs = 30_000)
        toStop.add { host.cancel() }
        val port = host.start()
        thread(isDaemon = true) { runCatching { host.run(10_000) } }

        val proxy = FlakyProxy(port)
        toStop.add { proxy.close() }
        val guestEvents = Recorder()
        val guest = SessionGuest(
            SessionLink("127.0.0.1", proxy.port, token), Resolver(guestOut), acceptAll, guestEvents, quick, graceMs = 30_000
        )
        toStop.add { guest.cancel() }
        // everything dies at once, in the middle of the file, and nothing gets through for a while
        proxy.cutAfter(1_500_000, allConnections = true)
        thread(isDaemon = true) { runCatching { guest.run() } }

        assertTrue("the guest never noticed the loss", guestEvents.lost.await(15, TimeUnit.SECONDS))
        proxy.blocked = true
        Thread.sleep(1_500)   // the retries of the guest find a dead network, and run out
        proxy.blocked = false

        val received = guestEvents.nextRound(30)
        assertTrue(!received.sending && received.result.ok)
        assertTrue("the guest saw the connection come back", guestEvents.back.await(5, TimeUnit.SECONDS))
        assertTrue("the host saw it too", hostEvents.lost.await(5, TimeUnit.SECONDS) && hostEvents.back.await(5, TimeUnit.SECONDS))
        assertEquals("nobody gave the session up", 1L, guestEvents.gone.count)
        assertEquals(1L, hostEvents.gone.count)
        assertArrayEquals(File(hostSrc, "big.bin").readBytes(), File(guestOut, "big.bin").readBytes())
        assertTrue("moved ${proxy.bytesToClient} bytes for $size", proxy.bytesToClient < size + 600_000)
    }

    @Test
    fun aGuestThatNeverComesBack_endsTheHostSessionAfterTheGraceTime() {
        val hostSrc = randomDir("hostSrc", "x.bin", 10_000)
        val token = Protocol.newToken()
        val hostEvents = Recorder()
        val host = SessionHost(token, emptyList(), Resolver(tmp.newFolder("hostOut")), acceptAll, hostEvents, graceMs = 1_500)
        toStop.add { host.cancel() }
        val port = host.start()
        val hostThread = thread(isDaemon = true) { runCatching { host.run(10_000) } }

        val proxy = FlakyProxy(port)
        toStop.add { proxy.close() }
        val guest = SessionGuest(SessionLink("127.0.0.1", proxy.port, token), Resolver(tmp.newFolder("guestOut")), acceptAll, Recorder(), quick, graceMs = 30_000)
        toStop.add { guest.cancel() }
        thread(isDaemon = true) { runCatching { guest.run() } }
        Thread.sleep(500)

        proxy.blocked = true     // the network goes and never returns
        proxy.severAll()
        assertTrue("the host never noticed the loss", hostEvents.lost.await(10, TimeUnit.SECONDS))
        assertTrue("the host never gave up", hostEvents.gone.await(10, TimeUnit.SECONDS))
        hostThread.join(10_000)
        assertTrue(!hostThread.isAlive)
        assertTrue(hostSrc.exists())
    }

    @Test
    fun leavingOnPurpose_isNotWaitedFor() {
        val token = Protocol.newToken()
        val hostEvents = Recorder()
        val host = SessionHost(token, emptyList(), Resolver(tmp.newFolder("hostOut")), acceptAll, hostEvents, graceMs = 60_000)
        toStop.add { host.cancel() }
        val port = host.start()
        thread(isDaemon = true) { runCatching { host.run(10_000) } }

        val guestEvents = Recorder()
        val guest = SessionGuest(SessionLink("127.0.0.1", port, token), Resolver(tmp.newFolder("guestOut")), acceptAll, guestEvents, quick, graceMs = 60_000)
        toStop.add { guest.cancel() }
        thread(isDaemon = true) { runCatching { guest.run() } }
        Thread.sleep(500)

        guest.cancel()
        assertTrue("the host waited for a guest that said goodbye", hostEvents.gone.await(5, TimeUnit.SECONDS))
        assertEquals("a goodbye is not a lost network", 1L, hostEvents.lost.count)
    }

    @Test
    fun retryNow_runsABatchThatBrokeAfterTheAutomaticTriesRanOut() {
        val size = 3_000_000
        val hostSrc = randomDir("hostSrc", "big.bin", size)
        val guestOut = tmp.newFolder("guestOut")
        val token = Protocol.newToken()

        val hostEvents = Recorder()
        val host = SessionHost(token, listOf(group(hostSrc)), Resolver(tmp.newFolder("hostOut")), acceptAll, hostEvents, graceMs = 30_000)
        toStop.add { host.cancel() }
        val port = host.start()
        thread(isDaemon = true) { runCatching { host.run(10_000) } }

        val proxy = FlakyProxy(port)
        toStop.add { proxy.close() }
        val guestEvents = Recorder()
        // no automatic try at all: the user decides
        val guest = SessionGuest(SessionLink("127.0.0.1", proxy.port, token), Resolver(guestOut), acceptAll, guestEvents, RetryPolicy(emptyList()))
        toStop.add { guest.cancel() }
        proxy.cutAfter(1_000_000)
        thread(isDaemon = true) { runCatching { guest.run() } }

        val failure = guestEvents.failures.poll(15, TimeUnit.SECONDS)
        assertNotNull("the break was not reported", failure)
        assertTrue(guestEvents.rounds.isEmpty())

        guest.retry()
        val received = guestEvents.nextRound()
        assertTrue(!received.sending && received.result.ok)
        assertArrayEquals(File(hostSrc, "big.bin").readBytes(), File(guestOut, "big.bin").readBytes())
        assertEquals(listOf("big.bin"), finals(guestOut))
    }
}
