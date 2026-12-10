// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) MWMods

package com.mwmods.transfer.core

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * The screen (the main thread on Android, where a network write kills the app with NetworkOnMainThreadException)
 * calls host.send() and host.retry(): the bytes for the guest must be written by the session's own thread.
 */
class SessionCallerThreadTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val toStop = ArrayList<() -> Unit>()

    @After
    fun cleanUp() {
        toStop.forEach { runCatching { it() } }
    }

    private class Resolver(val root: File) : DestinationResolver {
        override fun sinkFor(group: GroupOffer): FileSink = JavaFileSink(root, resumable = true)
        override fun ledger(): ResumeLedger = MemoryLedger()
    }

    private class Done : SessionListener {
        val rounds = LinkedBlockingQueue<TransferResult>()
        override fun onRoundFinished(sending: Boolean, result: TransferResult, offers: List<GroupOffer>) {
            rounds.add(result)
        }
    }

    private fun oneFile(name: String, fileName: String): SendGroup {
        val dir = tmp.newFolder(name)
        File(dir, fileName).writeBytes(ByteArray(10_000) { it.toByte() })
        return SendGroup(1, GroupKind.FILE, "Files", emptyMap(), JavaFileSource.fromDirectory(dir))
    }

    @Test
    fun hostSendAndRetry_neverWriteOnTheCallersThread_andTheBatchStillArrives() {
        val token = Protocol.newToken()
        val accept: (List<GroupOffer>) -> Collection<Int> = { offers -> offers.map { it.id } }
        val host = SessionHost(token, emptyList(), Resolver(tmp.newFolder("hostOut")), accept, Done())
        toStop.add { host.cancel() }
        val port = host.start()
        thread(isDaemon = true) { runCatching { host.run(10_000) } }

        val guestOut = tmp.newFolder("guestOut")
        val guestDone = Done()
        val guest = SessionGuest(SessionLink("127.0.0.1", port, token), Resolver(guestOut), accept, guestDone)
        toStop.add { guest.cancel() }
        thread(isDaemon = true) { runCatching { guest.run() } }
        Thread.sleep(500)   // the guest is connected and listening

        // the "main thread": a thread that is not the session's own
        val callerName = "pretend-main"
        val caller = thread(name = callerName) {
            host.send(listOf(oneFile("src", "late.bin")))
            host.retry()
        }
        caller.join(5_000)

        val result = guestDone.rounds.poll(20, TimeUnit.SECONDS)
        assertNotNull("the batch sent from the caller's thread never arrived", result)
        assertTrue(result!!.ok)
        assertEquals(10_000L, File(guestOut, "late.bin").length())
        val writer = host.lastSignalThread
        assertNotNull("nothing was signalled to the guest", writer)
        assertEquals("session-signal", writer)
        assertTrue(writer != callerName)
    }
}
