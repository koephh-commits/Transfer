// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) MWMods

package com.mwmods.transfer.core

import java.io.ByteArrayOutputStream
import java.io.DataInputStream

/** One file as a raw reader of the wire saw it: where it began, its bytes, and the CRC that came with them. */
internal class RawFile(val groupId: Int, val fileIndex: Int, val start: Long, val data: ByteArray, val crc: Int)

private fun DataInputStream.skipNotice(tag: Int): Boolean = when (tag) {
    Protocol.FRAME_BEAT -> true
    Protocol.FRAME_CANCELLED, Protocol.FRAME_PAUSED, Protocol.FRAME_RESUMED -> {
        readInt()
        readInt()
        true
    }
    else -> false
}

/** Reads frames up to the END of the first file that was begun (a batch of ONE file is what the callers send). Beats and notices are skipped. */
internal fun DataInputStream.readOneFile(): RawFile {
    var group = -1
    var file = -1
    var start = 0L
    val data = ByteArrayOutputStream()
    while (true) {
        val tag = readUnsignedByte()
        if (skipNotice(tag)) continue
        when (tag) {
            Protocol.FRAME_BEGIN -> {
                group = readInt()
                file = readInt()
                start = readLong()
            }
            Protocol.FRAME_DATA -> {
                readInt()
                readInt()
                val n = readInt()
                val chunk = ByteArray(n)
                readFully(chunk)
                data.write(chunk)
            }
            Protocol.FRAME_END -> {
                readInt()
                readInt()
                return RawFile(group, file, start, data.toByteArray(), readInt())
            }
            else -> throw AssertionError("Unexpected frame $tag")
        }
    }
}

/** Reads (and ignores) frames up to DONE and checks its end marker. */
internal fun DataInputStream.readDone() {
    while (true) {
        val tag = readUnsignedByte()
        if (skipNotice(tag)) continue
        if (tag == Protocol.FRAME_DONE) {
            if (readInt() != Protocol.END_MARKER) throw AssertionError("Bad end marker")
            return
        }
        throw AssertionError("Unexpected frame $tag")
    }
}
