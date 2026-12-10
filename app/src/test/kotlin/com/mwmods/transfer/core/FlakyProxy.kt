// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) MWMods

package com.mwmods.transfer.core

import java.io.IOException
import java.net.ServerSocket
import java.net.Socket
import java.util.Collections
import kotlin.concurrent.thread

/**
 * A TCP forwarder between a receiver and a sender that can cut the connection like a Wi-Fi that dropped:
 * abruptly, in the middle of a file, with nothing said.
 */
class FlakyProxy(private val targetPort: Int) : AutoCloseable {
    private val server = ServerSocket(0)
    val port: Int get() = server.localPort

    private class Pair(val client: Socket, val target: Socket)

    private val pairs: MutableList<Pair> = Collections.synchronizedList(ArrayList())

    /** Bytes that travelled sender -> receiver since the last [resetCount]. */
    @Volatile var bytesToClient = 0L
        private set

    @Volatile private var cutAt = -1L
    @Volatile private var cutAllConnections = false

    /** While true, new connections are accepted and closed at once (a network that is down). */
    @Volatile var blocked = false

    @Volatile var cuts = 0
        private set

    init {
        thread(isDaemon = true, name = "proxy-accept") {
            while (true) {
                val client = try {
                    server.accept()
                } catch (e: IOException) {
                    break
                }
                if (blocked) {
                    runCatching { client.close() }
                    continue
                }
                val target = try {
                    Socket("127.0.0.1", targetPort)
                } catch (e: IOException) {
                    runCatching { client.close() }
                    continue
                }
                client.tcpNoDelay = true
                target.tcpNoDelay = true
                val pair = Pair(client, target)
                pairs.add(pair)
                pump(pair, client, target, toClient = false)
                pump(pair, target, client, toClient = true)
            }
        }
    }

    private fun pump(pair: Pair, from: Socket, to: Socket, toClient: Boolean) {
        thread(isDaemon = true, name = "proxy-pump") {
            val buf = ByteArray(8 * 1024)
            try {
                val input = from.getInputStream()
                val output = to.getOutputStream()
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    if (toClient) {
                        val total = synchronized(this@FlakyProxy) {
                            bytesToClient += n
                            bytesToClient
                        }
                        if (cutAt in 0..total) {
                            cutAt = -1
                            cuts++
                            if (cutAllConnections) severAll() else sever(pair)
                            break
                        }
                    }
                    output.write(buf, 0, n)
                    output.flush()
                }
            } catch (e: IOException) {
                // the other pump (or a cut) closed it
            } finally {
                sever(pair)
            }
        }
    }

    /** Cuts the connection that carries the bytes once [bytes] more have gone to the receiver; the others stay up. */
    fun cutAfter(bytes: Long, allConnections: Boolean = false) {
        cutAllConnections = allConnections
        cutAt = bytesToClient + bytes
    }

    fun resetCount() {
        synchronized(this) { bytesToClient = 0 }
    }

    private fun sever(pair: Pair) {
        pairs.remove(pair)
        // an abrupt close: no goodbye reaches the peer (it sees a reset or an end of stream)
        runCatching { pair.client.close() }
        runCatching { pair.target.close() }
    }

    fun severAll() {
        val all = synchronized(pairs) { pairs.toList() }
        all.forEach { sever(it) }
    }

    override fun close() {
        runCatching { server.close() }
        severAll()
    }
}
