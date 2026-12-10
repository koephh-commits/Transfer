// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) MWMods

package com.mwmods.transfer.core

import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.Random
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class SessionTest {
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
        val gone = CountDownLatch(1)

        override fun onRoundFinished(sending: Boolean, result: TransferResult, offers: List<GroupOffer>) {
            rounds.add(Round(sending, result))
        }

        override fun onRoundFailed(sending: Boolean, error: Throwable) {
            failures.add(error)
        }

        override fun onPeerGone() {
            gone.countDown()
        }

        fun nextRound(): Round {
            val round = rounds.poll(10, TimeUnit.SECONDS)
            assertNotNull("no round finished in time; failures=$failures", round)
            return round!!
        }
    }

    private fun randomDir(name: String, fileName: String, size: Int): File {
        val dir = tmp.newFolder(name)
        val bytes = ByteArray(size)
        Random(size.toLong()).nextBytes(bytes)
        File(dir, fileName).writeBytes(bytes)
        return dir
    }

    private fun group(dir: File, title: String = "Files") =
        SendGroup(1, GroupKind.FILE, title, emptyMap(), JavaFileSource.fromDirectory(dir))

    private val acceptAll: (List<GroupOffer>) -> Collection<Int> = { offers -> offers.map { it.id } }

    @Test
    fun bothPhonesCanSend_inOneSession() {
        val hostSrc = randomDir("hostSrc", "from-host.bin", 300_000)
        val guestSrc = randomDir("guestSrc", "from-guest.bin", 200_000)
        val laterSrc = randomDir("laterSrc", "later-from-host.bin", 50_000)
        val hostOut = tmp.newFolder("hostOut")
        val guestOut = tmp.newFolder("guestOut")

        val token = Protocol.newToken()
        val hostEvents = Recorder()
        val guestEvents = Recorder()
        val host = SessionHost(token, listOf(group(hostSrc)), { JavaFileSink(hostOut) }, acceptAll, hostEvents)
        toStop.add { host.cancel() }
        val port = host.start()
        val hostThread = thread { runCatching { host.run(10_000) } }

        val guest = SessionGuest(SessionLink("127.0.0.1", port, token), { JavaFileSink(guestOut) }, acceptAll, guestEvents)
        toStop.add { guest.cancel() }
        val guestThread = thread { runCatching { guest.run() } }

        // 1) the host's first batch reaches the guest on its own
        val first = guestEvents.nextRound()
        assertTrue(!first.sending && first.result.ok)
        assertArrayEquals(File(hostSrc, "from-host.bin").readBytes(), File(guestOut, "from-host.bin").readBytes())
        assertTrue(hostEvents.nextRound().sending)

        // 2) the guest sends back without anyone leaving the session
        guest.send(listOf(group(guestSrc)))
        val back = hostEvents.nextRound()
        assertTrue(!back.sending && back.result.ok)
        assertArrayEquals(File(guestSrc, "from-guest.bin").readBytes(), File(hostOut, "from-guest.bin").readBytes())
        assertTrue(guestEvents.nextRound().sending)

        // 3) and the host can send more later
        host.send(listOf(group(laterSrc)))
        val more = guestEvents.nextRound()
        assertTrue(!more.sending && more.result.ok)
        assertArrayEquals(File(laterSrc, "later-from-host.bin").readBytes(), File(guestOut, "later-from-host.bin").readBytes())

        // 4) the guest leaving ends the host's session
        guest.cancel()
        assertTrue("host was not told the guest left", hostEvents.gone.await(10, TimeUnit.SECONDS))
        hostThread.join(10_000)
        guestThread.join(10_000)
        assertTrue(hostEvents.failures.isEmpty())
        assertTrue(guestEvents.failures.isEmpty())
    }

    @Test
    fun declinedBatch_keepsTheSessionAlive() {
        val hostSrc = randomDir("hostSrc", "x.bin", 10_000)
        val guestSrc = randomDir("guestSrc", "y.bin", 10_000)
        val hostOut = tmp.newFolder("hostOut")
        val guestOut = tmp.newFolder("guestOut")

        val token = Protocol.newToken()
        val hostEvents = Recorder()
        val guestEvents = Recorder()
        val host = SessionHost(token, listOf(group(hostSrc)), { JavaFileSink(hostOut) }, acceptAll, hostEvents)
        toStop.add { host.cancel() }
        val port = host.start()
        thread { runCatching { host.run(10_000) } }

        // the guest declines the first offer
        val guest = SessionGuest(
            SessionLink("127.0.0.1", port, token),
            { JavaFileSink(guestOut) },
            { emptyList() },
            guestEvents
        )
        toStop.add { guest.cancel() }
        thread { runCatching { guest.run() } }

        val declined = guestEvents.nextRound()
        assertTrue(declined.result.acceptedGroupIds.isEmpty())
        assertEquals(0, guestOut.listFiles()?.size ?: 0)

        // the host's own (declined) batch is reported on its side too: consume it before the guest's push
        val hostDeclined = hostEvents.nextRound()
        assertTrue(hostDeclined.sending && hostDeclined.result.acceptedGroupIds.isEmpty())

        // ...and can still send afterwards
        guest.send(listOf(group(guestSrc)))
        val pushed = hostEvents.nextRound()
        assertTrue(!pushed.sending && pushed.result.ok)
        assertArrayEquals(File(guestSrc, "y.bin").readBytes(), File(hostOut, "y.bin").readBytes())
    }

    @Test
    fun wrongCode_isRejected_andHostKeepsWaiting() {
        val hostSrc = randomDir("hostSrc", "x.bin", 5_000)
        val guestOut = tmp.newFolder("guestOut")
        val token = Protocol.newToken()
        val host = SessionHost(token, listOf(group(hostSrc)), { JavaFileSink(tmp.newFolder("hostOut")) }, acceptAll, Recorder())
        toStop.add { host.cancel() }
        val port = host.start()
        thread { runCatching { host.run(10_000) } }

        val intruder = SessionGuest(
            SessionLink("127.0.0.1", port, Protocol.newToken()),
            { JavaFileSink(guestOut) },
            acceptAll,
            Recorder()
        )
        try {
            intruder.run()
            fail("a wrong code must be rejected")
        } catch (e: HandshakeException) {
            // expected
        }

        // the real guest still gets in
        val events = Recorder()
        val guest = SessionGuest(SessionLink("127.0.0.1", port, token), { JavaFileSink(guestOut) }, acceptAll, events)
        toStop.add { guest.cancel() }
        thread { runCatching { guest.run() } }
        assertTrue(events.nextRound().result.ok)
        assertNull(events.failures.peek())
    }

    // ---------------------------------------------------------------- sending while another batch is moving

    @Test
    fun guestQueuesASendWhileReceiving_andItGoesRightAfter() {
        val hostSrc = randomDir("hostSrc", "from-host.bin", 200_000)
        val guestSrc = randomDir("guestSrc", "from-guest.bin", 100_000)
        val hostOut = tmp.newFolder("hostOut")
        val guestOut = tmp.newFolder("guestOut")

        val token = Protocol.newToken()
        val hostEvents = Recorder()
        val guestEvents = Recorder()
        val host = SessionHost(token, listOf(group(hostSrc)), { JavaFileSink(hostOut) }, acceptAll, hostEvents)
        toStop.add { host.cancel() }
        val port = host.start()
        thread { runCatching { host.run(10_000) } }

        // the guest is still "deciding" on the host's offer: that round is in progress
        val offerShown = CountDownLatch(1)
        val decided = CountDownLatch(1)
        val guest = SessionGuest(
            SessionLink("127.0.0.1", port, token),
            { JavaFileSink(guestOut) },
            { offers ->
                offerShown.countDown()
                decided.await(10, TimeUnit.SECONDS)
                offers.map { it.id }
            },
            guestEvents
        )
        toStop.add {
            decided.countDown()
            guest.cancel()
        }
        thread { runCatching { guest.run() } }
        assertTrue("the host's offer never arrived", offerShown.await(10, TimeUnit.SECONDS))

        // the guest asks to send while it is still receiving: nothing starts, the batch waits its turn
        guest.send(listOf(group(guestSrc)))
        assertEquals(1, guest.pendingSends())
        Thread.sleep(500)
        assertEquals("the queued batch must wait for the round in progress", 1, guest.pendingSends())
        assertTrue(guestEvents.rounds.isEmpty())

        // the receive ends, and the queued batch goes by itself right after it
        decided.countDown()
        val received = guestEvents.nextRound()
        assertTrue(!received.sending && received.result.ok)
        val sent = guestEvents.nextRound()
        assertTrue(sent.sending && sent.result.ok)
        assertEquals(0, guest.pendingSends())
        assertArrayEquals(File(hostSrc, "from-host.bin").readBytes(), File(guestOut, "from-host.bin").readBytes())
        assertArrayEquals(File(guestSrc, "from-guest.bin").readBytes(), File(hostOut, "from-guest.bin").readBytes())

        // the host saw the same two rounds, in the same order
        assertTrue(hostEvents.nextRound().sending)
        assertTrue(!hostEvents.nextRound().sending)
        assertTrue(hostEvents.failures.isEmpty())
        assertTrue(guestEvents.failures.isEmpty())
    }

    @Test
    fun hostQueuesASendWhileReceiving_andItGoesRightAfter() {
        val guestSrc = randomDir("guestSrc", "from-guest.bin", 150_000)
        val hostSrc = randomDir("hostSrc", "from-host.bin", 80_000)
        val hostOut = tmp.newFolder("hostOut")
        val guestOut = tmp.newFolder("guestOut")

        val token = Protocol.newToken()
        val hostEvents = Recorder()
        val guestEvents = Recorder()
        val offerShown = CountDownLatch(1)
        val decided = CountDownLatch(1)
        // nothing to send at first: the host just waits for the guest, like a phone that only wants to receive
        val host = SessionHost(
            token,
            emptyList(),
            { JavaFileSink(hostOut) },
            { offers ->
                offerShown.countDown()
                decided.await(10, TimeUnit.SECONDS)
                offers.map { it.id }
            },
            hostEvents
        )
        toStop.add {
            decided.countDown()
            host.cancel()
        }
        val port = host.start()
        thread { runCatching { host.run(10_000) } }

        val guest = SessionGuest(SessionLink("127.0.0.1", port, token), { JavaFileSink(guestOut) }, acceptAll, guestEvents)
        toStop.add { guest.cancel() }
        guest.send(listOf(group(guestSrc)))   // queued before the connection even exists
        thread { runCatching { guest.run() } }
        assertTrue("the guest's offer never arrived", offerShown.await(10, TimeUnit.SECONDS))

        // the host is now "deciding": it asks to send too, and the batch waits
        host.send(listOf(group(hostSrc)))
        assertEquals(1, host.pendingSends())
        Thread.sleep(500)
        assertTrue(hostEvents.rounds.isEmpty())
        decided.countDown()

        assertTrue(!hostEvents.nextRound().sending)   // what the guest sent
        assertTrue(hostEvents.nextRound().sending)    // then the host's own batch
        assertEquals(0, host.pendingSends())
        assertArrayEquals(File(guestSrc, "from-guest.bin").readBytes(), File(hostOut, "from-guest.bin").readBytes())
        assertArrayEquals(File(hostSrc, "from-host.bin").readBytes(), File(guestOut, "from-host.bin").readBytes())
        assertTrue(guestEvents.nextRound().sending)
        assertTrue(!guestEvents.nextRound().sending)
        assertTrue(hostEvents.failures.isEmpty())
        assertTrue(guestEvents.failures.isEmpty())
    }

    @Test
    fun queuedBatches_arriveInTheOrderTheyWereAsked() {
        val hostOut = tmp.newFolder("hostOut")
        val guestOut = tmp.newFolder("guestOut")
        val titles = java.util.concurrent.CopyOnWriteArrayList<String>()

        val token = Protocol.newToken()
        val hostEvents = Recorder()
        val host = SessionHost(
            token,
            emptyList(),
            { JavaFileSink(hostOut) },
            { offers ->
                titles.add(offers.first().title)
                offers.map { it.id }
            },
            hostEvents
        )
        toStop.add { host.cancel() }
        val port = host.start()
        thread { runCatching { host.run(10_000) } }

        val guest = SessionGuest(SessionLink("127.0.0.1", port, token), { JavaFileSink(guestOut) }, acceptAll, Recorder())
        toStop.add { guest.cancel() }
        for (i in 1..5) {
            guest.send(listOf(group(randomDir("src$i", "f$i.bin", 10_000 + i), "batch$i")))
        }
        assertEquals(5, guest.pendingSends())
        thread { runCatching { guest.run() } }

        repeat(5) { assertTrue(!hostEvents.nextRound().sending) }
        assertEquals(listOf("batch1", "batch2", "batch3", "batch4", "batch5"), titles.toList())
        for (i in 1..5) assertEquals(10_000 + i, File(hostOut, "f$i.bin").length().toInt())
        assertTrue(hostEvents.failures.isEmpty())
    }

    @Test
    fun hostLeaving_withASendQueued_endsTheGuestCleanly() {
        val hostOut = tmp.newFolder("hostOut")
        val guestOut = tmp.newFolder("guestOut")

        val token = Protocol.newToken()
        val offerShown = CountDownLatch(1)
        val release = CountDownLatch(1)
        val host = SessionHost(
            token,
            emptyList(),
            { JavaFileSink(hostOut) },
            { offers ->
                offerShown.countDown()
                release.await(10, TimeUnit.SECONDS)
                offers.map { it.id }
            },
            Recorder()
        )
        toStop.add {
            release.countDown()
            host.cancel()
        }
        val port = host.start()
        thread { runCatching { host.run(10_000) } }

        val guestEvents = Recorder()
        val guest = SessionGuest(SessionLink("127.0.0.1", port, token), { JavaFileSink(guestOut) }, acceptAll, guestEvents)
        toStop.add { guest.cancel() }
        guest.send(listOf(group(randomDir("a", "a.bin", 5_000), "a")))   // in flight, stuck on the host's decision
        guest.send(listOf(group(randomDir("b", "b.bin", 5_000), "b")))   // still queued
        val guestThread = thread { runCatching { guest.run() } }
        assertTrue(offerShown.await(10, TimeUnit.SECONDS))

        // the host goes away: the guest hears it, reports it once and stops by itself
        host.cancel()
        assertTrue("guest was not told the host left", guestEvents.gone.await(10, TimeUnit.SECONDS))
        guestThread.join(10_000)
        assertTrue("guest.run() did not return", !guestThread.isAlive)

        // the session is over: the queued batch is not attempted against a phone that left, and nothing
        // is reported any more (the worker looks at the end of the session at least twice a second)
        Thread.sleep(300)
        val reported = guestEvents.failures.size
        Thread.sleep(1_200)
        assertEquals("failures were reported after the host left", reported, guestEvents.failures.size)
        assertTrue(guestEvents.rounds.isEmpty())
    }
}
