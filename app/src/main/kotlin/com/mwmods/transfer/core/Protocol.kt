// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) MWMods

package com.mwmods.transfer.core

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.SecureRandom

/**
 * Wire format (all integers big-endian, strings are DataOutputStream.writeUTF).
 *
 * Plaintext handshake (the session code is NEVER sent):
 *   client -> server : int MAGIC, byte VERSION, 64 bytes client ephemeral P-256 public key (X||Y)
 *   server -> client : byte STATUS, then (if OK) 64 bytes server ephemeral public key
 *
 * Both sides now derive two AES-256-GCM keys (one per direction) with HKDF-SHA256 from
 * ECDH(shared secret) + the session code from the QR. Everything after this point travels inside
 * authenticated, encrypted records (see Crypto.kt):
 *
 *   client -> server : int MAGIC                       (a wrong code makes the sender drop us)
 *   server -> client : int MAGIC
 *   server -> client : OFFER   (groups, each with its file list)
 *   client -> server : ACCEPT  (ids of the groups the receiver wants, then one byte: how many files at once this phone allows)
 *   client -> server : RESUME  (what the receiver already holds of those files, see below)
 *   server -> client : FRAMES (see below), then one DONE frame
 *   client -> server : byte MSG_FAILURES, then FAILURES (files whose CRC did not match)
 *
 * Several files move at the same time over this one connection. Everything the sender writes after RESUME is a frame:
 * a tag byte, then what the tag says. Frames of different files are mixed freely; a file is told apart by its
 * (int group, int file) in every frame, and its own frames always come in order (BEGIN, DATA..., END or ABORT).
 *   - FRAME_BEGIN  : int group, int file, long start. The file starts; the bytes from [start] to the end of the file follow
 *                    in DATA frames. start = -1 (START_SKIPPED): the file is not coming (it was cancelled before it began),
 *                    nothing else follows for it.
 *   - FRAME_DATA   : int group, int file, int n (> 0), then n bytes of that file.
 *   - FRAME_END    : int group, int file, int CRC32 of the WHOLE file. The file is complete.
 *   - FRAME_ABORT  : int group, int file. The sender stopped this file half way (cancelled there): no CRC follows.
 *   - FRAME_DONE   : int END_MARKER. Every file has ended; the sender now waits for the receiver's final answer.
 *   - FRAME_BEAT   : nothing else. "Still here": written every few seconds when nothing else was, so the receiver (whose
 *                    reads time out) can tell a quiet sender (everything paused, a big file being checked) from a dead one.
 *   - FRAME_CANCELLED / FRAME_PAUSED / FRAME_RESUMED : int group, int file. Notices, see below.
 * How many files move at once is the smaller of what the two phones allow (the receiver says its number with ACCEPT, the
 * sender has its own). One means one after the other, as before.
 *
 * Cancelling one file (either phone, any time): the user can drop a single file without stopping the rest.
 *   - sender -> receiver : FRAME_CANCELLED, a notice "this file was cancelled"; the file itself is dealt with by its own
 *     frames (BEGIN with start -1 before it began, ABORT half way)
 *   - client -> server, any time between RESUME and the final answer : byte MSG_CANCEL, int group, int file
 *   - RESUME offset = -1 : the receiver does not want this file at all
 * A cancelled file counts as neither done nor failed. Files that already ended cannot be cancelled (if the receiver
 * drops one in the very moment its last byte is on the wire, the sender still counts it as sent).
 *
 * Pausing one file (either phone, any time): the sender stops sending that file and keeps its place; the others carry on,
 * and a file that has not begun is passed over until it is resumed. A "line" is what the screen shows: one file, or (an app,
 * its OBB, its data) a whole group, written with file index -1.
 *   - FRAME_PAUSED / FRAME_RESUMED : notice "this line is paused / resumed". Only the sender writes them.
 *   - client -> server, any time between RESUME and the final answer : byte MSG_PAUSE or MSG_RESUME, int group, int file
 *     (a request; the sender is the authority and answers with a notice of the state it ended up in)
 *
 * Resuming: when a transfer breaks, the receiver keeps what arrived (a half-written file, and the files that
 * were complete). The next attempt offers the same files again; the receiver answers RESUME with, for every file
 * it holds, the number of bytes it has and the CRC32 of those bytes. The sender checks that CRC against the same
 * bytes of its own file: if they match it answers BEGIN with start = that number and only sends the rest, otherwise
 * start = 0 and the file goes again from the beginning. The final CRC always covers the whole file.
 *
 * Pure JVM code (no Android APIs) so it can be unit-tested on a desktop JVM.
 */
object Protocol {
    const val MAGIC = 0x4D574431        // "MWD1"
    const val END_MARKER = 0x454E4421   // "END!"
    const val VERSION = 7

    // Two-way sessions (Session.kt): the first byte a phone sends inside the encrypted channel.
    const val MODE_PULL = 0       // the host sends a queued batch to the guest
    const val MODE_PUSH = 1       // the guest sends a batch to the host
    const val MODE_CONTROL = 2    // long-lived channel: the host tells the guest "come and pull"
    const val CTRL_NOTIFY = 1     // host -> guest on the control channel: a new batch is waiting

    // Frames the sender writes after RESUME (see the wire description above).
    const val FRAME_BEGIN = 1
    const val FRAME_DATA = 2
    const val FRAME_END = 3
    const val FRAME_ABORT = 4
    const val FRAME_DONE = 5
    const val FRAME_BEAT = 6
    const val FRAME_CANCELLED = 7
    const val FRAME_PAUSED = 8
    const val FRAME_RESUMED = 9
    const val START_SKIPPED = -1L
    const val RESUME_CANCELLED = -1L

    // Receiver -> sender messages.
    const val MSG_CANCEL = 1      // "I do not want this file (any more)"
    const val MSG_FAILURES = 2    // the final answer
    const val MSG_PAUSE = 3       // "hold this file"
    const val MSG_RESUME = 4      // "carry on with this file"

    /** The most files that can move at once (the setting is 1..this). */
    const val MAX_PARALLEL = 6

    const val STATUS_OK = 0
    const val STATUS_BAD_VERSION = 2

    const val BUFFER_SIZE = 64 * 1024
    const val SOCKET_BUFFER = 256 * 1024
    const val HANDSHAKE_TIMEOUT_MS = 10_000
    const val IO_TIMEOUT_MS = 30_000
    const val USER_DECISION_TIMEOUT_MS = 120_000

    /** The receiver may be reading a big half-written file to prove what it has, the sender likewise: allow it. */
    const val RESUME_TIMEOUT_MS = 5 * 60_000

    /** A sender that moved no byte for this long is stuck on a dead connection: it drops it so the batch can be retried. */
    const val STALL_TIMEOUT_MS = 40_000L

    /** While a file is paused the sender says "still here" this often, so the receiver (whose reads time out after [IO_TIMEOUT_MS]) knows the connection is alive. */
    const val HOLD_BEAT_MS = 5_000L

    // Two-way sessions: single bytes on the control channel.
    const val CTRL_RETRY = 2      // host -> guest: "send your last failed batch again"
    const val CTRL_BYE = 3        // either way: "I am leaving on purpose" (a connection that just vanishes is a lost network)

    internal const val MAX_GROUPS = 10_000
    internal const val MAX_FILES_PER_GROUP = 200_000
    internal const val MAX_META_ENTRIES = 32

    private val PACKAGE_REGEX = Regex("^[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+$")

    /** A relative path is safe if it cannot escape the destination folder. */
    fun isSafeRelPath(path: String): Boolean {
        if (path.isEmpty() || path.length > 1024) return false
        if (path.startsWith("/") || path.contains('\\') || path.contains('\u0000')) return false
        return path.split('/').none { it.isEmpty() || it == "." || it == ".." }
    }

    /** Package names are used to build destination paths, so they are strictly validated. */
    fun isValidPackageName(name: String): Boolean =
        name.length <= 255 && PACKAGE_REGEX.matches(name)

    /** 64-bit random secret for the browser link (16 hex chars): short enough to type if scanning is impossible. */
    fun newBrowserToken(): String {
        val bytes = ByteArray(8)
        SecureRandom().nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it) }
    }

    /** 128-bit random session code, hex encoded (32 chars). Goes into the QR code. */
    fun newToken(): String {
        val bytes = ByteArray(16)
        SecureRandom().nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it) }
    }
}

enum class GroupKind(val code: Int) {
    FILE(0),      // ordinary files / folders -> Downloads/<app>
    APP(1),       // APK (+ split APKs) of an installed app
    APP_DATA(2),  // contents of Android/data/<package>
    OBB(3);       // contents of Android/obb/<package>

    companion object {
        fun fromCode(code: Int): GroupKind =
            values().firstOrNull { it.code == code } ?: throw IOException("Unknown group kind: $code")
    }
}

/** Keys used in GroupOffer.meta. Keep values short (writeUTF limit is 64 KB). */
object Meta {
    const val PACKAGE = "package"
    const val VERSION_CODE = "versionCode"
    const val LABEL = "label"
    /** Base64 of a small PNG of the app's icon (APP / OBB / APP_DATA offers), so the receiver can show it before the app exists there. */
    const val ICON = "icon"
    const val VERSION_NAME = "versionName"
}

data class FileEntry(val relPath: String, val size: Long)

data class GroupOffer(
    val id: Int,
    val kind: GroupKind,
    val title: String,
    val meta: Map<String, String>,
    val files: List<FileEntry>
) {
    val totalBytes: Long get() = files.sumOf { it.size }
}

/** Single source of truth for "is this offer safe to act on" (used by sender and receiver). */
fun GroupOffer.isWellFormed(): Boolean {
    if (!files.all { Protocol.isSafeRelPath(it.relPath) }) return false
    val needsPackage = kind != GroupKind.FILE   // APP, APP_DATA and OBB all identify an app
    return !needsPackage || Protocol.isValidPackageName(meta[Meta.PACKAGE].orEmpty())
}

data class FailedFile(val groupId: Int, val fileIndex: Int)

data class TransferResult(val acceptedGroupIds: Set<Int>, val failed: List<FailedFile>) {
    val ok: Boolean get() = failed.isEmpty()
}

/** Wrong code, wrong protocol, or a stray connection. The sender keeps waiting after this. */
open class HandshakeException(message: String) : IOException(message)

/** The other phone runs a different version of the protocol: both phones need the same app version. */
class VersionMismatchException : HandshakeException("Incompatible app versions")

/** A failure that trying again cannot fix (a malformed offer, an impossible resume point). */
class NonRetryableException(message: String) : IOException(message)

/**
 * Everything was sent, but the receiver's final answer never arrived (the connection broke in the very last
 * moment). The data is complete on the other side, so this is not a reason to send it all again.
 */
class AckLostException(val accepted: Set<Int>, cause: Throwable) : IOException("Final answer lost: ${cause.message}", cause)

/** A Wi-Fi network the sender created for this transfer. security: 0 = open, 2 = WPA2, 3 = WPA3. */
data class WifiCredentials(val ssid: String, val passphrase: String, val security: Int = 2) {
    /** The standard "join this Wi-Fi" QR: the camera apps of Android and iPhone understand it. */
    fun toWifiQr(): String {
        fun esc(text: String) = text
            .replace("\\", "\\\\")
            .replace(";", "\\;")
            .replace(",", "\\,")
            .replace(":", "\\:")
            .replace("\"", "\\\"")
        val type = when (security) {
            0 -> "nopass"
            3 -> "SAE"
            else -> "WPA"
        }
        val password = if (security == 0) "" else "P:" + esc(passphrase) + ";"
        return "WIFI:T:" + type + ";S:" + esc(ssid) + ";" + password + ";"
    }
}

/**
 * What goes into the QR code:
 *   mwtransfer://<ipv4>:<port>/<code>                          both phones already share a network
 *   mwtransfer://<ipv4>:<port>/<code>?ssid=..&pass=..&sec=2    the sender made a Wi-Fi network, the receiver joins it
 */
data class SessionLink(
    val host: String,
    val port: Int,
    val token: String,
    val wifi: WifiCredentials? = null
) {
    fun toUri(): String {
        val base = "mwtransfer://$host:$port/$token"
        val w = wifi ?: return base
        val query = StringBuilder("?ssid=").append(URLEncoder.encode(w.ssid, "UTF-8"))
        if (w.security != 0) query.append("&pass=").append(URLEncoder.encode(w.passphrase, "UTF-8"))
        query.append("&sec=").append(w.security)
        return base + query
    }

    companion object {
        private val REGEX = Regex("^mwtransfer://([0-9A-Za-z.\\-]{1,253}):(\\d{1,5})/([0-9a-f]{32})(?:\\?(.*))?$")

        fun parse(text: String): SessionLink? {
            val m = REGEX.matchEntire(text.trim()) ?: return null
            val port = m.groupValues[2].toInt()
            if (port !in 1..65535) return null

            var wifi: WifiCredentials? = null
            val query = m.groupValues[4]
            if (query.isNotEmpty()) {
                val params = HashMap<String, String>()
                for (pair in query.split('&')) {
                    val eq = pair.indexOf('=')
                    if (eq <= 0) continue
                    val value = try {
                        URLDecoder.decode(pair.substring(eq + 1), "UTF-8")
                    } catch (e: IllegalArgumentException) {
                        return null
                    }
                    params[pair.substring(0, eq)] = value
                }
                val ssid = params["ssid"]
                if (ssid != null) {
                    val security = params["sec"]?.toIntOrNull() ?: 2
                    val pass = params["pass"].orEmpty()
                    if (ssid.isEmpty() || ssid.length > 32) return null
                    if (security !in intArrayOf(0, 2, 3)) return null
                    if (security == 2 && pass.length !in 8..63) return null
                    if (security == 3 && pass.length !in 1..63) return null
                    wifi = WifiCredentials(ssid, pass, security)
                }
            }
            return SessionLink(m.groupValues[1], port, m.groupValues[3], wifi)
        }
    }
}

// ---------------------------------------------------------------- wire read/write

internal fun DataOutputStream.writeOffer(groups: List<GroupOffer>) {
    writeInt(groups.size)
    for (g in groups) {
        writeInt(g.id)
        writeByte(g.kind.code)
        writeUTF(g.title)
        writeInt(g.meta.size)
        for ((k, v) in g.meta) {
            writeUTF(k)
            writeUTF(v)
        }
        writeInt(g.files.size)
        for (f in g.files) {
            writeUTF(f.relPath)
            writeLong(f.size)
        }
    }
    flush()
}

internal fun DataInputStream.readOffer(): List<GroupOffer> {
    val groupCount = readInt()
    if (groupCount !in 0..Protocol.MAX_GROUPS) throw IOException("Bad group count: $groupCount")
    val groups = ArrayList<GroupOffer>(groupCount)
    repeat(groupCount) {
        val id = readInt()
        val kind = GroupKind.fromCode(readUnsignedByte())
        val title = readUTF()
        val metaCount = readInt()
        if (metaCount !in 0..Protocol.MAX_META_ENTRIES) throw IOException("Bad meta count: $metaCount")
        val meta = LinkedHashMap<String, String>()
        repeat(metaCount) {
            val key = readUTF()
            val value = readUTF()
            meta[key] = value
        }
        val fileCount = readInt()
        if (fileCount !in 0..Protocol.MAX_FILES_PER_GROUP) throw IOException("Bad file count: $fileCount")
        val files = ArrayList<FileEntry>(fileCount)
        repeat(fileCount) {
            val path = readUTF()
            val size = readLong()
            if (size < 0) throw IOException("Bad file size for $path")
            files.add(FileEntry(path, size))
        }
        groups.add(GroupOffer(id, kind, title, meta, files))
    }
    return groups
}

internal fun DataOutputStream.writeAccept(ids: Collection<Int>, parallel: Int = 1) {
    writeInt(ids.size)
    for (id in ids) writeInt(id)
    writeByte(parallel.coerceIn(1, Protocol.MAX_PARALLEL))
    flush()
}

/** What the receiver wants: [ids] of the offered groups, and how many files at once it allows. */
internal class Accepted(val ids: Set<Int>, val parallel: Int)

internal fun DataInputStream.readAccept(offered: List<GroupOffer>): Accepted {
    val known = offered.map { it.id }.toSet()
    val count = readInt()
    if (count !in 0..offered.size) throw IOException("Bad accept count: $count")
    val accepted = LinkedHashSet<Int>()
    repeat(count) {
        val id = readInt()
        if (id !in known) throw IOException("Receiver accepted unknown group $id")
        accepted.add(id)
    }
    val parallel = readUnsignedByte()
    if (parallel !in 1..Protocol.MAX_PARALLEL) throw IOException("Bad parallel count: $parallel")
    return Accepted(accepted, parallel)
}

internal fun DataOutputStream.writeFailures(failed: List<FailedFile>) {
    writeInt(failed.size)
    for (f in failed) {
        writeInt(f.groupId)
        writeInt(f.fileIndex)
    }
    flush()
}

internal fun DataInputStream.readFailures(maxCount: Int): List<FailedFile> {
    val count = readInt()
    if (count !in 0..maxCount) throw IOException("Bad failure count: $count")
    val list = ArrayList<FailedFile>(count)
    repeat(count) { list.add(FailedFile(readInt(), readInt())) }
    return list
}

/**
 * What the receiver holds of one file from an earlier attempt: [offset] bytes whose CRC32 is [crc]. offset == size means
 * the file is complete; offset == [Protocol.RESUME_CANCELLED] means the user cancelled the file.
 */
class ResumeEntry(val groupId: Int, val fileIndex: Int, val offset: Long, val crc: Int)

internal fun DataOutputStream.writeResume(entries: List<ResumeEntry>) {
    writeInt(entries.size)
    for (e in entries) {
        writeInt(e.groupId)
        writeInt(e.fileIndex)
        writeLong(e.offset)
        writeInt(e.crc)
    }
    flush()
}

internal fun DataInputStream.readResume(maxCount: Int): List<ResumeEntry> {
    val count = readInt()
    if (count !in 0..maxCount) throw NonRetryableException("Bad resume count: $count")
    val list = ArrayList<ResumeEntry>(count)
    repeat(count) {
        val groupId = readInt()
        val fileIndex = readInt()
        val offset = readLong()
        val crc = readInt()
        list.add(ResumeEntry(groupId, fileIndex, offset, crc))
    }
    return list
}

/** A line that the receiver's user paused or resumed: a request to the sender, which holds the stream. */
internal fun DataOutputStream.writePauseMessage(groupId: Int, fileIndex: Int, paused: Boolean) {
    writeByte(if (paused) Protocol.MSG_PAUSE else Protocol.MSG_RESUME)
    writeInt(groupId)
    writeInt(fileIndex)
}

/** A file that one phone cancelled: the receiver tells the sender with this message, the sender tells the receiver with a notice. */
internal fun DataOutputStream.writeCancelMessage(groupId: Int, fileIndex: Int) {
    writeByte(Protocol.MSG_CANCEL)
    writeInt(groupId)
    writeInt(fileIndex)
}
