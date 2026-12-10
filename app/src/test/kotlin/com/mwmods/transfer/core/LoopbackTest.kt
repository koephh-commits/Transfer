// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) MWMods

package com.mwmods.transfer.core

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.Random
import kotlin.concurrent.thread

class LoopbackTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private fun randomFile(dir: File, rel: String, size: Int): File {
        val f = File(dir, rel)
        f.parentFile?.mkdirs()
        val bytes = ByteArray(size)
        Random(size.toLong()).nextBytes(bytes)
        f.writeBytes(bytes)
        return f
    }

    private class Harness(val sender: FileTransferSender, val port: Int, val token: String) {
        @Volatile var result: TransferResult? = null
        @Volatile var error: Throwable? = null
        val thread: Thread = thread {
            try {
                result = sender.serveOnce(10_000)
            } catch (e: Throwable) {
                error = e
            }
        }
        fun link(tokenOverride: String? = null) = SessionLink("127.0.0.1", port, tokenOverride ?: token)
    }

    private fun startSender(groups: List<SendGroup>): Harness {
        val token = Protocol.newToken()
        val sender = FileTransferSender(token, groups)
        val port = sender.start()
        return Harness(sender, port, token)
    }

    @Test
    fun roundTrip_files_and_obb() {
        val src = tmp.newFolder("src")
        randomFile(src, "a.txt", 100)
        randomFile(src, "empty.bin", 0)
        randomFile(src, "sub/big.bin", 3 * 1024 * 1024 + 17)
        val obbSrc = tmp.newFolder("obbsrc")
        randomFile(obbSrc, "main.5.com.example.game.obb", 700_000)

        val groups = listOf(
            SendGroup(1, GroupKind.FILE, "Files", emptyMap(), JavaFileSource.fromDirectory(src)),
            SendGroup(
                2, GroupKind.OBB, "Game OBB",
                mapOf(Meta.PACKAGE to "com.example.game", Meta.VERSION_CODE to "5"),
                JavaFileSource.fromDirectory(obbSrc)
            )
        )
        val outFiles = tmp.newFolder("outFiles")
        val outObb = tmp.newFolder("outObb")
        val resolver = DestinationResolver { g ->
            when (g.kind) {
                GroupKind.FILE -> JavaFileSink(outFiles)
                GroupKind.OBB -> JavaFileSink(outObb, overwrite = true)
                else -> null
            }
        }

        val h = startSender(groups)
        val rr = FileTransferReceiver(h.link(), resolver).receive()
        h.thread.join(15_000)

        assertNull("sender failed: ${h.error}", h.error)
        assertTrue(rr.ok)
        assertEquals(setOf(1, 2), rr.acceptedGroupIds)
        assertEquals(setOf(1, 2), h.result?.acceptedGroupIds)
        assertTrue(h.result?.ok == true)

        for (rel in listOf("a.txt", "empty.bin", "sub/big.bin")) {
            assertArrayEquals(rel, File(src, rel).readBytes(), File(outFiles, rel).readBytes())
        }
        assertArrayEquals(
            File(obbSrc, "main.5.com.example.game.obb").readBytes(),
            File(outObb, "main.5.com.example.game.obb").readBytes()
        )
    }

    @Test
    fun wrongCode_isRejected_and_senderKeepsWaiting() {
        val src = tmp.newFolder("src")
        randomFile(src, "x.bin", 5_000)
        val h = startSender(listOf(SendGroup(1, GroupKind.FILE, "F", emptyMap(), JavaFileSource.fromDirectory(src))))
        val out = tmp.newFolder("out")
        val resolver = DestinationResolver { JavaFileSink(out) }

        try {
            FileTransferReceiver(h.link(Protocol.newToken()), resolver).receive()
            fail("a wrong code must be rejected")
        } catch (e: HandshakeException) {
            // expected
        }

        val rr = FileTransferReceiver(h.link(), resolver).receive()
        h.thread.join(15_000)
        assertNull("sender failed: ${h.error}", h.error)
        assertTrue(rr.ok)
        assertArrayEquals(File(src, "x.bin").readBytes(), File(out, "x.bin").readBytes())
    }

    @Test
    fun declinedOffer_transfersNothing() {
        val src = tmp.newFolder("src")
        randomFile(src, "x.bin", 1_000)
        val h = startSender(listOf(SendGroup(1, GroupKind.FILE, "F", emptyMap(), JavaFileSource.fromDirectory(src))))
        val out = tmp.newFolder("out")

        val rr = FileTransferReceiver(
            h.link(),
            DestinationResolver { JavaFileSink(out) },
            chooser = { emptyList() }
        ).receive()
        h.thread.join(15_000)

        assertTrue(rr.acceptedGroupIds.isEmpty())
        assertTrue(h.result?.acceptedGroupIds?.isEmpty() == true)
        assertEquals(0, out.listFiles()?.size ?: 0)
    }

    @Test
    fun refusedByResolver_isNotAccepted() {
        val obbSrc = tmp.newFolder("obbsrc")
        randomFile(obbSrc, "main.1.com.example.game.obb", 1_000)
        val h = startSender(
            listOf(
                SendGroup(
                    1, GroupKind.OBB, "OBB", mapOf(Meta.PACKAGE to "com.example.game"),
                    JavaFileSource.fromDirectory(obbSrc)
                )
            )
        )
        // allowAndroidDirs = false simulates Android 11+ without a SAF grant
        val resolver = LegacyDestinationResolver(tmp.newFolder("dl"), tmp.newFolder("ext"), allowAndroidDirs = false)
        val rr = FileTransferReceiver(h.link(), resolver).receive()
        h.thread.join(15_000)

        assertTrue(rr.acceptedGroupIds.isEmpty())
        assertNull("sender failed: ${h.error}", h.error)
    }

    @Test
    fun pathSafety() {
        assertTrue(Protocol.isSafeRelPath("a.txt"))
        assertTrue(Protocol.isSafeRelPath("sub/dir/a.txt"))
        assertFalse(Protocol.isSafeRelPath(""))
        assertFalse(Protocol.isSafeRelPath("../evil"))
        assertFalse(Protocol.isSafeRelPath("a/../../evil"))
        assertFalse(Protocol.isSafeRelPath("/abs/path"))
        assertFalse(Protocol.isSafeRelPath("a\\b"))
        assertFalse(Protocol.isSafeRelPath("a//b"))
        assertFalse(Protocol.isSafeRelPath("a/"))

        assertTrue(Protocol.isValidPackageName("com.example.game"))
        assertFalse(Protocol.isValidPackageName("../../etc"))
        assertFalse(Protocol.isValidPackageName("com.example/../x"))
        assertFalse(Protocol.isValidPackageName("single"))
    }

    @Test
    fun sessionLink_roundTrip() {
        val link = SessionLink("192.168.43.1", 38211, Protocol.newToken())
        assertEquals(link, SessionLink.parse(link.toUri()))
        assertNull(SessionLink.parse("https://example.com"))
        assertNull(SessionLink.parse("mwtransfer://192.168.43.1:99999/${"0".repeat(32)}"))
    }

    @Test
    fun sessionLink_withWifiCredentials_roundTrip() {
        val token = Protocol.newToken()
        val wpa2 = SessionLink("192.168.43.1", 4000, token, WifiCredentials("My Phone-1 \u0645\u062d\u0645\u062f", "p@ss w&rd=1!", 2))
        assertEquals(wpa2, SessionLink.parse(wpa2.toUri()))

        val open = SessionLink("192.168.49.1", 4000, token, WifiCredentials("OpenNet", "", 0))
        assertEquals(open, SessionLink.parse(open.toUri()))

        val wpa3 = SessionLink("192.168.1.5", 5, token, WifiCredentials("Net3", "x", 3))
        assertEquals(wpa3, SessionLink.parse(wpa3.toUri()))
    }

    @Test
    fun sessionLink_rejectsBadWifiParameters() {
        val token = "0".repeat(32)
        assertNull(SessionLink.parse("mwtransfer://10.0.0.1:1/$token?ssid=Net&pass=short&sec=2"))
        assertNull(SessionLink.parse("mwtransfer://10.0.0.1:1/$token?ssid=&pass=password1&sec=2"))
        assertNull(SessionLink.parse("mwtransfer://10.0.0.1:1/$token?ssid=Net&pass=password1&sec=9"))
        assertNull(SessionLink.parse("mwtransfer://10.0.0.1:1/$token?ssid=Net&pass=%ZZ&sec=2"))
    }
}
