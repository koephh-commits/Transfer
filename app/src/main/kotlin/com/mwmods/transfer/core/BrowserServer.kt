// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) MWMods

package com.mwmods.transfer.core

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread

/** What one browser has received of one file: the page shows it as that file's progress (browsers download through their own manager). */
class DownloadStat {
    /** Bytes sent over every request for the file (a resumed or parallel download adds up; a restart can exceed the size). */
    val sent = AtomicLong()
    /** Requests for the file that are open right now. */
    val active = AtomicInteger()
}

/** One browser that opened the page. The phone's owner must approve it before it can do anything. */
class BrowserClient(val id: String, val ip: String, val userAgent: String) {
    enum class State { PENDING, APPROVED, DENIED }

    @Volatile var state: State = State.PENDING
    val downloaded = AtomicLong()
    val uploaded = AtomicLong()
    /** File index -> progress of that file for this browser. */
    val downloads = ConcurrentHashMap<Int, DownloadStat>()
}

sealed interface BrowserEvent {
    data class Downloading(val name: String, val done: Long, val total: Long) : BrowserEvent
    data class Downloaded(val name: String) : BrowserEvent
    data class Uploading(val name: String, val done: Long, val total: Long) : BrowserEvent
    data class Uploaded(val name: String) : BrowserEvent
    data class Failed(val name: String, val reason: String) : BrowserEvent
}

/**
 * A small HTTP/1.1 server for people who do not have the app.
 *
 *   GET  /<token>/                 the page (BrowserPage)
 *   POST /<token>/api/join         asks to join -> {"sid":...}; the owner sees an approval prompt
 *   GET  /<token>/api/status?sid=  {"state":"pending|approved|denied", "download":bool, "count":n, "upload":bool,
 *                                   "dl":[[index, bytesSent, size, 0 stopped | 1 running | 2 complete], ...]}
 *   GET  /<token>/api/files?sid=   the files on offer
 *   GET  /<token>/dl/<index>?sid=  one file (Range supported, so downloads can resume)
 *   PUT  /<token>/up?sid=&name=    a file from the browser (raw body with Content-Length)
 *
 * Protection: the random token in the path, a per-device approval, a session id bound to the
 * device's IP address. It is plain HTTP though: on a shared Wi-Fi others could read the traffic.
 * On the private hotspot the app creates, Wi-Fi encryption (WPA2/3) covers it.
 *
 * Every connection serves ONE request and is closed (no keep-alive): simple and robust.
 */
class BrowserServer(
    private val token: String,
    initialFiles: List<FileSource>,
    private val uploadSink: FileSink?,
    private val listener: Listener,
    private val maxUploadBytes: Long = 16L * 1024 * 1024 * 1024
) {
    /** Called from server threads: implementations must be thread-safe. */
    interface Listener {
        /** The first connection from [ip], before anything is read from it: proof that the network reaches this phone. */
        fun onContact(ip: String) {}
        fun onJoinRequest(client: BrowserClient) {}
        fun onClientChanged(client: BrowserClient) {}
        fun onEvent(client: BrowserClient, event: BrowserEvent) {}
        /** The listening socket failed while the server was meant to run (Android 17 gives EACCES when local-network access is blocked). */
        fun onServerError(e: IOException) {}
    }

    private class Request(
        val method: String,
        val path: String,
        val query: Map<String, String>,
        val headers: Map<String, String>,
        val ip: String
    )

    /** Files on offer. The owner can add more while the server runs (browsers pick them up on their next poll). */
    private val files = CopyOnWriteArrayList<FileSource>(initialFiles)

    private val clients = ConcurrentHashMap<String, BrowserClient>()
    /** Addresses that ever opened a connection to this server (even without a valid request), oldest first. */
    private val reachedIps = CopyOnWriteArrayList<String>()
    private val openSockets: MutableSet<Socket> = Collections.synchronizedSet(HashSet<Socket>())
    private val sinkLock = Any()
    private val pool: ExecutorService = Executors.newFixedThreadPool(MAX_THREADS)

    @Volatile private var server: ServerSocket? = null
    @Volatile private var running = false

    /** Starts listening. [preferredPort] keeps the link short to type; falls back to any free port. */
    fun start(preferredPort: Int = 8080): Int {
        val socket = bind(preferredPort) ?: bind(0) ?: throw IOException("Cannot open a server socket")
        server = socket
        running = true
        thread(name = "browser-accept", isDaemon = true) { acceptLoop(socket) }
        return socket.localPort
    }

    fun stop() {
        running = false
        runCatching { server?.close() }
        val sockets = synchronized(openSockets) { openSockets.toList() }
        sockets.forEach { runCatching { it.close() } }
        pool.shutdownNow()
    }

    fun snapshot(): List<BrowserClient> = clients.values.toList()

    /** Who has reached this phone so far. Empty = no packet from any device got here: the problem is the network, not the page. */
    fun reached(): List<String> = reachedIps.toList()

    /** Offers more files for download. Safe to call from any thread while the server runs. */
    fun addFiles(more: List<FileSource>) {
        files.addAll(more)
    }

    fun fileCount(): Int = files.size

    /** Download names currently on offer (the app screen uses it to know whether the app itself is already offered). */
    fun offeredNames(): List<String> = files.map { displayName(it) }

    /** Owner's answer. A device can be approved, denied, or cut off later (approved -> denied). */
    fun decide(clientId: String, allow: Boolean) {
        val client = clients[clientId] ?: return
        if (client.state == BrowserClient.State.DENIED) return
        client.state = if (allow) BrowserClient.State.APPROVED else BrowserClient.State.DENIED
        listener.onClientChanged(client)
    }

    // ------------------------------------------------------------------ sockets

    private fun bind(port: Int): ServerSocket? {
        val socket = ServerSocket()
        return try {
            socket.reuseAddress = true
            socket.bind(InetSocketAddress(port))
            socket
        } catch (e: IOException) {
            runCatching { socket.close() }
            null
        }
    }

    private fun acceptLoop(socket: ServerSocket) {
        while (running) {
            val connection = try {
                socket.accept()
            } catch (e: IOException) {
                if (running) listener.onServerError(e)
                break
            }
            try {
                pool.execute { handle(connection) }
            } catch (e: RejectedExecutionException) {
                runCatching { connection.close() }
                break
            }
        }
    }

    private fun handle(socket: Socket) {
        openSockets.add(socket)
        try {
            socket.soTimeout = IO_TIMEOUT_MS
            socket.tcpNoDelay = true
            val input = BufferedInputStream(socket.getInputStream(), 16 * 1024)
            val output = BufferedOutputStream(socket.getOutputStream(), 16 * 1024)
            val ip = (socket.remoteSocketAddress as? InetSocketAddress)?.address?.hostAddress.orEmpty()
            if (reachedIps.size < MAX_REACHED && reachedIps.addIfAbsent(ip)) listener.onContact(ip)
            val request = readRequest(input, ip)
            if (request == null) {
                respondText(output, 400, "Bad Request", "Bad request")
            } else {
                route(request, input, output)
            }
            output.flush()
        } catch (e: Exception) {
            // the browser went away, or the request was invalid: nothing to report
        } finally {
            openSockets.remove(socket)
            runCatching { socket.close() }
        }
    }

    // ------------------------------------------------------------------ parsing

    private fun readRequest(input: InputStream, ip: String): Request? {
        val deadline = System.nanoTime() + HEADER_DEADLINE_NS
        val requestLine = readLine(input, 4096, deadline) ?: return null
        val parts = requestLine.split(' ')
        if (parts.size != 3 || !parts[2].startsWith("HTTP/1.")) return null

        val headers = HashMap<String, String>()
        var count = 0
        while (true) {
            val line = readLine(input, 8192, deadline) ?: return null
            if (line.isEmpty()) break
            if (++count > 64) return null
            val colon = line.indexOf(':')
            if (colon <= 0) return null
            headers[line.substring(0, colon).trim().lowercase()] = line.substring(colon + 1).trim()
        }

        val target = parts[1]
        val question = target.indexOf('?')
        val path = if (question >= 0) target.substring(0, question) else target
        val query = if (question >= 0) parseQuery(target.substring(question + 1)) else emptyMap()
        return Request(parts[0], path, query, headers, ip)
    }

    private fun readLine(input: InputStream, maxLength: Int, deadline: Long): String? {
        val sb = StringBuilder()
        while (true) {
            if (System.nanoTime() > deadline) return null
            val b = input.read()
            if (b < 0) return null
            if (b == '\n'.code) break
            if (b != '\r'.code) {
                if (sb.length >= maxLength) return null
                sb.append(b.toChar())
            }
        }
        return sb.toString()
    }

    private fun parseQuery(raw: String): Map<String, String> {
        val map = HashMap<String, String>()
        for (pair in raw.split('&')) {
            val eq = pair.indexOf('=')
            if (eq <= 0) continue
            try {
                map[URLDecoder.decode(pair.substring(0, eq), "UTF-8")] = URLDecoder.decode(pair.substring(eq + 1), "UTF-8")
            } catch (e: IllegalArgumentException) {
                // malformed escape: ignore this parameter
            }
        }
        return map
    }

    // ------------------------------------------------------------------ routing

    private fun route(req: Request, input: InputStream, out: OutputStream) {
        val segments = req.path.split('/')
        val tokenOk = segments.size >= 2 && segments[0].isEmpty() &&
            MessageDigest.isEqual(segments[1].toByteArray(Charsets.UTF_8), token.toByteArray(Charsets.UTF_8))
        if (!tokenOk) {
            // the address was typed without its secret last part (or an old one was used): say so, without revealing it
            respondText(
                out, 404, "Not Found",
                "Not found\n\nالرابط غير كامل: افتح الرابط كما يظهر على شاشة الهاتف بالكامل (بما فيه الجزء الأخير منه)، أو امسح رمز QR.\n\nThe link is incomplete: open the whole link shown on the phone, or scan the QR code."
            )
            return
        }
        val rest = segments.drop(2)
        when {
            rest.isEmpty() -> respond(out, 301, "Moved Permanently", "text/plain", ByteArray(0), mapOf("Location" to "/$token/"))
            rest == listOf("") -> servePage(req, out)
            rest == listOf("api", "join") -> join(req, out)
            rest == listOf("api", "status") -> status(req, out)
            rest == listOf("api", "files") -> listFiles(req, out)
            rest.size == 2 && rest[0] == "dl" -> download(req, rest[1], out)
            rest == listOf("up") -> upload(req, input, out)
            else -> respondText(out, 404, "Not Found", "Not found")
        }
    }

    private fun servePage(req: Request, out: OutputStream) {
        if (req.method != "GET") {
            methodNotAllowed(out)
            return
        }
        // the page follows the language of the visiting browser, not of this phone
        val language = req.headers["accept-language"].orEmpty().trim().lowercase()
        val page = if (language.isEmpty() || language.startsWith("ar")) BrowserPage.html else BrowserPage.englishHtml
        respond(out, 200, "OK", "text/html; charset=utf-8", page.toByteArray(Charsets.UTF_8))
    }

    private fun knownClient(req: Request, out: OutputStream): BrowserClient? {
        val client = clients[req.query["sid"].orEmpty()]
        if (client == null || client.ip != req.ip) {
            respondJson(out, 403, "Forbidden", "{\"error\":\"forbidden\"}")
            return null
        }
        return client
    }

    private fun approvedClient(req: Request, out: OutputStream): BrowserClient? {
        val client = knownClient(req, out) ?: return null
        if (client.state != BrowserClient.State.APPROVED) {
            respondJson(out, 403, "Forbidden", "{\"error\":\"not approved\"}")
            return null
        }
        return client
    }

    private fun join(req: Request, out: OutputStream) {
        if (req.method != "POST") {
            methodNotAllowed(out)
            return
        }
        val pending = clients.values.count { it.state == BrowserClient.State.PENDING }
        if (pending >= MAX_PENDING || clients.size >= MAX_CLIENTS) {
            respondJson(out, 429, "Too Many Requests", "{\"error\":\"busy\"}")
            return
        }
        val client = BrowserClient(Protocol.newToken(), req.ip, req.headers["user-agent"].orEmpty().take(300))
        clients[client.id] = client
        listener.onJoinRequest(client)
        respondJson(out, 200, "OK", "{\"sid\":\"" + client.id + "\"}")
    }

    private fun status(req: Request, out: OutputStream) {
        val client = knownClient(req, out) ?: return
        val state = when (client.state) {
            BrowserClient.State.PENDING -> "pending"
            BrowserClient.State.APPROVED -> "approved"
            BrowserClient.State.DENIED -> "denied"
        }
        val sb = StringBuilder()
        sb.append("{\"state\":\"").append(state).append("\",\"download\":").append(files.isNotEmpty())
            .append(",\"count\":").append(files.size)
            .append(",\"upload\":").append(uploadSink != null)
            .append(",\"dl\":[")
        var first = true
        for ((index, stat) in client.downloads) {
            val file = files.getOrNull(index) ?: continue
            val sent = minOf(stat.sent.get(), file.size)
            val phase = when {
                stat.active.get() > 0 -> 1
                sent >= file.size -> 2
                else -> 0
            }
            if (!first) sb.append(',')
            first = false
            sb.append('[').append(index).append(',').append(sent).append(',').append(file.size).append(',').append(phase).append(']')
        }
        sb.append("]}")
        respondJson(out, 200, "OK", sb.toString())
    }

    private fun listFiles(req: Request, out: OutputStream) {
        approvedClient(req, out) ?: return
        val sb = StringBuilder("{\"files\":[")
        files.forEachIndexed { index, file ->
            if (index > 0) sb.append(',')
            sb.append("{\"i\":").append(index)
                .append(",\"n\":").append(jsonString(displayName(file)))
                .append(",\"s\":").append(file.size)
                .append('}')
        }
        sb.append("]}")
        respondJson(out, 200, "OK", sb.toString())
    }

    // ------------------------------------------------------------------ download

    private fun download(req: Request, indexText: String, out: OutputStream) {
        if (req.method != "GET") {
            methodNotAllowed(out)
            return
        }
        val client = approvedClient(req, out) ?: return
        val index = indexText.toIntOrNull()
        val file = index?.let { files.getOrNull(it) }
        if (file == null || index == null) {
            respondText(out, 404, "Not Found", "Not found")
            return
        }

        val size = file.size
        var start = 0L
        var end = size - 1
        var partial = false
        val range = req.headers["range"]?.trim()
        if (range != null) {
            val match = RANGE.matchEntire(range)
            if (match != null && (match.groupValues[1].isNotEmpty() || match.groupValues[2].isNotEmpty())) {
                val first = match.groupValues[1]
                val last = match.groupValues[2]
                if (first.isEmpty()) {
                    val suffix = last.toLongOrNull() ?: -1L
                    start = maxOf(0L, size - suffix)
                } else {
                    start = first.toLongOrNull() ?: Long.MAX_VALUE
                    if (last.isNotEmpty()) end = minOf(last.toLongOrNull() ?: Long.MAX_VALUE, size - 1)
                }
                if (size == 0L || start >= size || start > end) {
                    respond(out, 416, "Range Not Satisfiable", "text/plain", ByteArray(0), mapOf("Content-Range" to "bytes */$size"))
                    return
                }
                partial = true
            }
        }

        val length = end - start + 1
        val name = displayName(file)
        val stat = client.downloads.getOrPut(index) { DownloadStat() }
        val headers = LinkedHashMap<String, String>()
        headers["Content-Type"] = "application/octet-stream"
        headers["Content-Length"] = length.toString()
        headers["Accept-Ranges"] = "bytes"
        headers["Content-Disposition"] = contentDisposition(name)
        if (partial) headers["Content-Range"] = "bytes $start-$end/$size"
        stat.active.incrementAndGet()
        try {
            writeHead(out, if (partial) 206 else 200, if (partial) "Partial Content" else "OK", headers)

            file.openAt(start).use { stream ->
                val buffer = ByteArray(Protocol.BUFFER_SIZE)
                var remaining = length
                var done = 0L
                var lastEvent = 0L
                while (remaining > 0) {
                    val n = stream.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
                    if (n < 0) throw IOException("File is shorter than announced: $name")
                    out.write(buffer, 0, n)
                    remaining -= n
                    done += n
                    client.downloaded.addAndGet(n.toLong())
                    stat.sent.addAndGet(n.toLong())
                    val now = System.nanoTime()
                    if (now - lastEvent >= EVENT_INTERVAL_NS) {
                        lastEvent = now
                        listener.onEvent(client, BrowserEvent.Downloading(name, done, length))
                    }
                }
            }
            out.flush()
        } finally {
            stat.active.decrementAndGet()
        }
        listener.onEvent(client, BrowserEvent.Downloaded(name))
    }

    // ------------------------------------------------------------------ upload

    private fun upload(req: Request, input: InputStream, out: OutputStream) {
        if (req.method != "PUT" && req.method != "POST") {
            methodNotAllowed(out)
            return
        }
        val client = approvedClient(req, out) ?: return
        val sink = uploadSink
        if (sink == null) {
            respondJson(out, 403, "Forbidden", "{\"error\":\"uploads are disabled\"}")
            return
        }
        val length = req.headers["content-length"]?.toLongOrNull()
        if (req.headers.containsKey("transfer-encoding") || length == null || length < 0) {
            respondJson(out, 411, "Length Required", "{\"error\":\"content-length required\"}")
            return
        }
        if (length > maxUploadBytes) {
            respondJson(out, 413, "Payload Too Large", "{\"error\":\"too large\"}")
            return
        }
        val name = sanitizeUploadName(req.query["name"].orEmpty())
        if (req.headers["expect"]?.equals("100-continue", ignoreCase = true) == true) {
            out.write("HTTP/1.1 100 Continue\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
            out.flush()
        }

        val destination = synchronized(sinkLock) { sink.open(name) }
        var completed = false
        try {
            destination.use { dest ->
                val buffer = ByteArray(Protocol.BUFFER_SIZE)
                var remaining = length
                var done = 0L
                var lastEvent = 0L
                while (remaining > 0) {
                    val n = input.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
                    if (n < 0) throw IOException("Upload interrupted: $name")
                    dest.write(buffer, 0, n)
                    remaining -= n
                    done += n
                    client.uploaded.addAndGet(n.toLong())
                    val now = System.nanoTime()
                    if (now - lastEvent >= EVENT_INTERVAL_NS) {
                        lastEvent = now
                        listener.onEvent(client, BrowserEvent.Uploading(name, done, length))
                    }
                }
            }
            completed = true
        } catch (e: IOException) {
            listener.onEvent(client, BrowserEvent.Failed(name, e.message ?: "I/O error"))
            throw e
        } finally {
            if (!completed) synchronized(sinkLock) { sink.discard(name) }   // never keep a half-written file
        }
        listener.onEvent(client, BrowserEvent.Uploaded(name))
        respondJson(out, 200, "OK", "{\"ok\":true,\"name\":" + jsonString(name) + "}")
    }

    // ------------------------------------------------------------------ responses

    private fun displayName(file: FileSource): String = file.relPath.substringAfterLast('/')

    private fun contentDisposition(name: String): String {
        val ascii = buildString {
            for (c in name) {
                append(if (c.code in 32..126 && c != '"' && c != '\\' && c != ';' && c != '%') c else '_')
            }
        }
        val encoded = URLEncoder.encode(name, "UTF-8").replace("+", "%20").replace("*", "%2A")
        return "attachment; filename=\"" + ascii + "\"; filename*=UTF-8''" + encoded
    }

    private fun writeHead(out: OutputStream, code: Int, reason: String, headers: Map<String, String>) {
        val sb = StringBuilder("HTTP/1.1 ").append(code).append(' ').append(reason).append("\r\n")
        for ((k, v) in headers) sb.append(k).append(": ").append(v).append("\r\n")
        for ((k, v) in COMMON_HEADERS) sb.append(k).append(": ").append(v).append("\r\n")
        sb.append("\r\n")
        out.write(sb.toString().toByteArray(Charsets.ISO_8859_1))
    }

    private fun respond(
        out: OutputStream,
        code: Int,
        reason: String,
        contentType: String,
        body: ByteArray,
        extra: Map<String, String> = emptyMap()
    ) {
        val headers = LinkedHashMap<String, String>()
        headers["Content-Type"] = contentType
        headers["Content-Length"] = body.size.toString()
        headers.putAll(extra)
        writeHead(out, code, reason, headers)
        out.write(body)
    }

    private fun respondText(out: OutputStream, code: Int, reason: String, text: String) =
        respond(out, code, reason, "text/plain; charset=utf-8", text.toByteArray(Charsets.UTF_8))

    private fun respondJson(out: OutputStream, code: Int, reason: String, json: String) =
        respond(out, code, reason, "application/json; charset=utf-8", json.toByteArray(Charsets.UTF_8))

    private fun methodNotAllowed(out: OutputStream) =
        respondText(out, 405, "Method Not Allowed", "Method not allowed")

    companion object {
        private const val MAX_THREADS = 8
        private const val MAX_PENDING = 5
        private const val MAX_CLIENTS = 30
        private const val MAX_REACHED = 20
        private const val IO_TIMEOUT_MS = 20_000
        private const val HEADER_DEADLINE_NS = 10_000_000_000L
        private const val EVENT_INTERVAL_NS = 200_000_000L

        private val RANGE = Regex("^bytes=(\\d*)-(\\d*)$")

        private val COMMON_HEADERS = mapOf(
            "Connection" to "close",
            "Cache-Control" to "no-store",
            "X-Content-Type-Options" to "nosniff",
            "Referrer-Policy" to "no-referrer",
            "Content-Security-Policy" to
                "default-src 'none'; script-src 'unsafe-inline'; style-src 'unsafe-inline'; " +
                "connect-src 'self'; img-src data:; base-uri 'none'; form-action 'none'"
        )
    }
}

/** A file name from the browser, made safe: no folders, no characters Windows or FAT reject, no hidden dot-files. */
internal fun sanitizeUploadName(raw: String): String {
    val cleaned = raw.replace(Regex("[\\\\/:*?\"<>|\\u0000-\\u001f]"), "_").trim().trimStart('.').take(200)
    return cleaned.ifEmpty { "file" }
}

internal fun jsonString(text: String): String {
    val sb = StringBuilder("\"")
    for (c in text) {
        when {
            c == '"' -> sb.append("\\\"")
            c == '\\' -> sb.append("\\\\")
            c < ' ' -> sb.append("\\u").append(String.format("%04x", c.code))
            else -> sb.append(c)
        }
    }
    return sb.append('"').toString()
}
