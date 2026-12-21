// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) MWMods

package com.mwmods.transfer.core

import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.Random
import java.util.concurrent.CopyOnWriteArrayList

class BrowserServerTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val servers = ArrayList<BrowserServer>()

    @After
    fun stopServers() {
        servers.forEach { it.stop() }
    }

    private class Recorder : BrowserServer.Listener {
        val joined = CopyOnWriteArrayList<BrowserClient>()
        val events = CopyOnWriteArrayList<BrowserEvent>()
        val contacts = CopyOnWriteArrayList<String>()
        override fun onContact(ip: String) {
            contacts.add(ip)
        }

        override fun onJoinRequest(client: BrowserClient) {
            joined.add(client)
        }

        override fun onEvent(client: BrowserClient, event: BrowserEvent) {
            events.add(event)
        }
    }

    private class Env(val server: BrowserServer, val port: Int, val token: String, val recorder: Recorder, val uploads: File) {
        fun url(path: String) = URL("http://127.0.0.1:$port/$token/$path")
    }

    private fun randomBytes(n: Int, seed: Long) = ByteArray(n).also { Random(seed).nextBytes(it) }

    private fun startServer(files: List<FileSource>, uploads: Boolean = true): Env {
        val recorder = Recorder()
        val out = tmp.newFolder("uploads" + servers.size)
        val token = Protocol.newBrowserToken()
        val server = BrowserServer(token, files, if (uploads) JavaFileSink(out) else null, recorder)
        servers.add(server)
        val port = server.start(0)
        return Env(server, port, token, recorder, out)
    }

    private fun source(name: String, bytes: ByteArray): FileSource {
        val file = File(tmp.root, "src-" + System.nanoTime() + "-" + name)
        file.writeBytes(bytes)
        return JavaFileSource(file, name)
    }

    private fun request(
        method: String,
        url: URL,
        body: ByteArray? = null,
        headers: Map<String, String> = emptyMap()
    ): Pair<Int, ByteArray> {
        val c = url.openConnection() as HttpURLConnection
        c.requestMethod = method
        c.connectTimeout = 5_000
        c.readTimeout = 10_000
        for ((k, v) in headers) c.setRequestProperty(k, v)
        if (body != null) {
            c.doOutput = true
            c.setFixedLengthStreamingMode(body.size)
            c.outputStream.use { it.write(body) }
        }
        val code = c.responseCode
        val stream = if (code >= 400) c.errorStream else c.inputStream
        val bytes = stream?.use { it.readBytes() } ?: ByteArray(0)
        c.disconnect()
        return code to bytes
    }

    private fun text(bytes: ByteArray) = String(bytes, Charsets.UTF_8)

    private fun join(env: Env): String {
        val (code, body) = request("POST", env.url("api/join"))
        assertEquals(200, code)
        return Regex("\"sid\":\"([0-9a-f]+)\"").find(text(body))!!.groupValues[1]
    }

    @Test
    fun contact_isReportedOncePerAddress_evenWhenTheRequestIsRefused() {
        val env = startServer(listOf(source("a.txt", randomBytes(10, 7))))
        assertTrue(env.server.reached().isEmpty())

        // typed without the secret last part: refused, but it proves the phone can be reached, and the reply explains why
        val (code, body) = request("GET", URL("http://127.0.0.1:${env.port}/"))
        assertEquals(404, code)
        assertTrue(text(body).contains("الرابط غير كامل"))
        assertFalse(text(body).contains(env.token))
        assertEquals(listOf("127.0.0.1"), env.server.reached())

        // more requests from the same address do not repeat the notice
        assertEquals(200, request("GET", env.url("")).first)
        join(env)
        assertEquals(listOf("127.0.0.1"), env.server.reached())
        assertEquals(listOf("127.0.0.1"), env.recorder.contacts.toList())
    }

    @Test
    fun approvalFlow_listDownloadRangesAndUpload() {
        val small = randomBytes(100, 1)
        val big = randomBytes(300_000, 2)
        val env = startServer(listOf(source("a.txt", small), source("big.bin", big)))

        val sid = join(env)
        assertEquals(1, env.recorder.joined.size)

        // nothing works before the owner approves
        assertEquals(403, request("GET", env.url("api/files?sid=$sid")).first)
        assertEquals(403, request("GET", env.url("dl/0?sid=$sid")).first)
        assertTrue(text(request("GET", env.url("api/status?sid=$sid")).second).contains("\"pending\""))

        env.server.decide(sid, true)
        val status = text(request("GET", env.url("api/status?sid=$sid")).second)
        assertTrue(status, status.contains("\"approved\"") && status.contains("\"download\":true") && status.contains("\"upload\":true"))

        val list = text(request("GET", env.url("api/files?sid=$sid")).second)
        assertTrue(list, list.contains("\"n\":\"a.txt\"") && list.contains("\"s\":100") && list.contains("\"n\":\"big.bin\""))

        // whole file
        val (code0, body0) = request("GET", env.url("dl/0?sid=$sid"))
        assertEquals(200, code0)
        assertArrayEquals(small, body0)
        assertArrayEquals(big, request("GET", env.url("dl/1?sid=$sid")).second)

        // ranges: middle, open ended, last N bytes
        val middle = request("GET", env.url("dl/1?sid=$sid"), headers = mapOf("Range" to "bytes=10-19"))
        assertEquals(206, middle.first)
        assertArrayEquals(big.copyOfRange(10, 20), middle.second)

        val tail = request("GET", env.url("dl/1?sid=$sid"), headers = mapOf("Range" to "bytes=299990-"))
        assertEquals(206, tail.first)
        assertArrayEquals(big.copyOfRange(299_990, 300_000), tail.second)

        val suffix = request("GET", env.url("dl/1?sid=$sid"), headers = mapOf("Range" to "bytes=-5"))
        assertEquals(206, suffix.first)
        assertArrayEquals(big.copyOfRange(299_995, 300_000), suffix.second)

        assertEquals(416, request("GET", env.url("dl/1?sid=$sid"), headers = mapOf("Range" to "bytes=999999-")).first)
        assertEquals(404, request("GET", env.url("dl/9?sid=$sid")).first)

        // upload from the browser
        val payload = randomBytes(50_000, 3)
        val (upCode, upBody) = request("PUT", env.url("up?sid=$sid&name=hello%20w.bin"), body = payload)
        assertEquals(text(upBody), 200, upCode)
        assertArrayEquals(payload, File(env.uploads, "hello w.bin").readBytes())
        assertTrue(env.recorder.events.any { it is BrowserEvent.Uploaded && it.name == "hello w.bin" })
        assertTrue(env.recorder.events.any { it is BrowserEvent.Downloaded })

        // the page shows each file's progress from the status: index, bytes sent, size, 2 = complete
        var progress = ""
        for (attempt in 0 until 40) {
            progress = text(request("GET", env.url("api/status?sid=$sid")).second)
            if (progress.contains("[0,100,100,2]") && progress.contains("[1,300000,300000,2]")) break
            Thread.sleep(50)   // the server closes the file's request just after the last byte left
        }
        assertTrue(progress, progress.contains("[0,100,100,2]") && progress.contains("[1,300000,300000,2]"))
    }

    @Test
    fun uploadNames_cannotEscapeTheFolder() {
        val env = startServer(emptyList())
        val sid = join(env)
        env.server.decide(sid, true)

        val (code, _) = request("PUT", env.url("up?sid=$sid&name=%2E%2E%2Fevil.txt"), body = ByteArray(10) { 7 })
        assertEquals(200, code)
        assertFalse(File(tmp.root, "evil.txt").exists())
        assertFalse(File(env.uploads.parentFile, "evil.txt").exists())
        assertEquals(1, env.uploads.listFiles()?.size)
        assertTrue(env.uploads.listFiles()!![0].parentFile.canonicalPath == env.uploads.canonicalPath)
    }

    @Test
    fun wrongToken_and_missingOrForeignSession_areRefused() {
        val env = startServer(listOf(source("a.txt", ByteArray(5))))
        val other = URL("http://127.0.0.1:${env.port}/${Protocol.newBrowserToken()}/api/join")
        assertEquals(404, request("POST", other).first)
        assertEquals(404, request("GET", URL("http://127.0.0.1:${env.port}/")).first)

        assertEquals(403, request("GET", env.url("api/files")).first)
        assertEquals(403, request("GET", env.url("api/files?sid=${"0".repeat(32)}")).first)
        assertEquals(405, request("GET", env.url("api/join")).first)
    }

    @Test
    fun deniedAndRevokedDevices_loseAccess() {
        val env = startServer(listOf(source("a.txt", ByteArray(5))))

        val denied = join(env)
        env.server.decide(denied, false)
        assertTrue(text(request("GET", env.url("api/status?sid=$denied")).second).contains("\"denied\""))
        assertEquals(403, request("GET", env.url("api/files?sid=$denied")).first)

        val revoked = join(env)
        env.server.decide(revoked, true)
        assertEquals(200, request("GET", env.url("api/files?sid=$revoked")).first)
        env.server.decide(revoked, false)
        assertEquals(403, request("GET", env.url("api/files?sid=$revoked")).first)
    }

    @Test
    fun tooManyPendingDevices_getBusy() {
        val env = startServer(emptyList())
        repeat(5) { join(env) }
        assertEquals(429, request("POST", env.url("api/join")).first)
    }

    @Test
    fun uploadsDisabled_and_pageIsServed() {
        val env = startServer(listOf(source("a.txt", ByteArray(5))), uploads = false)
        val sid = join(env)
        env.server.decide(sid, true)
        assertEquals(403, request("PUT", env.url("up?sid=$sid&name=x"), body = ByteArray(3)).first)
        assertTrue(text(request("GET", env.url("api/status?sid=$sid")).second).contains("\"upload\":false"))

        val (code, page) = request("GET", env.url(""))
        assertEquals(200, code)
        val html = text(page)
        assertTrue(html.contains("XMLHttpRequest") && html.contains("api/join"))

        // /<token> without the slash redirects to /<token>/
        val c = URL("http://127.0.0.1:${env.port}/${env.token}").openConnection() as HttpURLConnection
        c.instanceFollowRedirects = false
        assertEquals(301, c.responseCode)
        c.disconnect()
    }

    @Test
    fun appOfferedAsDownloadOnly_namesTrackedAndServed() {
        // sharing the app itself: one .apk on offer, browsers cannot upload
        val apk = randomBytes(50_000, 7)
        val env = startServer(listOf(source("Transfer.apk", apk)), uploads = false)
        assertEquals(listOf("Transfer.apk"), env.server.offeredNames())

        val sid = join(env)
        env.server.decide(sid, true)
        val status = text(request("GET", env.url("api/status?sid=$sid")).second)
        assertTrue(status, status.contains("\"download\":true") && status.contains("\"upload\":false"))
        val (code, body) = request("GET", env.url("dl/0?sid=$sid"))
        assertEquals(200, code)
        assertArrayEquals(apk, body)

        // more files can be added while it runs; the names follow
        env.server.addFiles(listOf(source("b.txt", randomBytes(5, 1))))
        assertEquals(listOf("Transfer.apk", "b.txt"), env.server.offeredNames())
    }

    @Test
    fun helpers_jsonNames_and_wifiQr() {
        assertEquals("\"a\\\"b\\\\c\\u000a\"", jsonString("a\"b\\c\n"))
        assertEquals("_evil.txt", sanitizeUploadName("../evil.txt"))
        assertEquals("file", sanitizeUploadName("..."))
        assertEquals("a_b_c.txt", sanitizeUploadName("a:b*c.txt"))

        assertEquals("WIFI:T:WPA;S:My Net;P:pass;;", WifiCredentials("My Net", "pass", 2).toWifiQr())
        assertEquals("WIFI:T:WPA;S:a\\;b\\,c\\:d;P:p\\\\q\\\"r;;", WifiCredentials("a;b,c:d", "p\\q\"r", 2).toWifiQr())
        assertEquals("WIFI:T:nopass;S:Open;;", WifiCredentials("Open", "", 0).toWifiQr())
        assertEquals("WIFI:T:SAE;S:N;P:x;;", WifiCredentials("N", "x", 3).toWifiQr())
        assertEquals(16, Protocol.newBrowserToken().length)
    }
}
