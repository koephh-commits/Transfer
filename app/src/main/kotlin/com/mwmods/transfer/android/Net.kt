// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) MWMods

package com.mwmods.transfer.android

import android.graphics.Bitmap
import android.graphics.Color
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.SocketException

object LocalAddress {
    // mobile-data / tunnel interfaces: never reachable by a phone sitting next to us
    private val EXCLUDED = listOf("rmnet", "ccmni", "pdp", "ppp", "tun", "dummy", "v4-", "clat")

    // Wi-Fi client, hotspot (ap0 / swlan0 / softap0), Wi-Fi Direct, ethernet, USB tethering - best first
    private val PREFERRED = listOf("wlan", "ap", "swlan", "softap", "p2p", "eth", "rndis")

    /**
     * IPv4 address the other phone can connect to: the Wi-Fi address when we are a client,
     * or the hotspot address (usually 192.168.x.1) when we are the hotspot. null = no usable network.
     */
    fun find(): String? = all().firstOrNull()?.ip

    /** One private IPv4 address of this phone and the network interface (wlan0, swlan0...) it belongs to. */
    data class Candidate(val iface: String, val ip: String)

    /** Every private IPv4 address this phone has, the one [find] would pick first. */
    fun all(): List<Candidate> {
        val interfaces = try {
            NetworkInterface.getNetworkInterfaces()?.toList()
        } catch (e: SocketException) {
            null
        } ?: return emptyList()

        val found = ArrayList<Pair<Int, Candidate>>()
        for (nif in interfaces) {
            val name = nif.name.lowercase()
            val usable = try {
                nif.isUp && !nif.isLoopback
            } catch (e: SocketException) {
                false
            }
            if (!usable || EXCLUDED.any { name.startsWith(it) }) continue

            val rank = PREFERRED.indexOfFirst { name.startsWith(it) }
            val score = if (rank >= 0) PREFERRED.size - rank else 0
            for (address in nif.inetAddresses.toList()) {
                if (address is Inet4Address && address.isSiteLocalAddress) {
                    val ip = address.hostAddress ?: continue
                    found.add(score to Candidate(nif.name, ip))
                }
            }
        }
        // best interface first; equal scores keep the order the system listed them (same pick as before)
        return found.sortedByDescending { it.first }.map { it.second }.distinctBy { it.ip }
    }

    /** True when one of our own network interfaces is in the same IPv4 subnet as [hostIp]. */
    fun sharesSubnetWith(hostIp: String): Boolean {
        val target = try {
            InetAddress.getByName(hostIp).address
        } catch (e: Exception) {
            return false
        }
        if (target.size != 4) return false
        val interfaces = try {
            NetworkInterface.getNetworkInterfaces()?.toList()
        } catch (e: SocketException) {
            null
        } ?: return false

        for (nif in interfaces) {
            val name = nif.name.lowercase()
            val usable = try {
                nif.isUp && !nif.isLoopback
            } catch (e: SocketException) {
                false
            }
            if (!usable || EXCLUDED.any { name.startsWith(it) }) continue
            for (ia in nif.interfaceAddresses) {
                val address = ia.address
                if (address is Inet4Address && sameSubnet(address.address, target, ia.networkPrefixLength.toInt())) {
                    return true
                }
            }
        }
        return false
    }

    fun sameSubnet(a: ByteArray, b: ByteArray, prefixLength: Int): Boolean {
        if (a.size != 4 || b.size != 4) return false
        var bits = prefixLength
        for (i in 0 until 4) {
            val mask = when {
                bits >= 8 -> 0xFF
                bits <= 0 -> 0
                else -> (0xFF shl (8 - bits)) and 0xFF
            }
            if ((a[i].toInt() and mask) != (b[i].toInt() and mask)) return false
            bits -= 8
        }
        return true
    }
}

object QrCodes {
    fun render(text: String, sizePx: Int = 640): Bitmap {
        val hints = mapOf<EncodeHintType, Any>(
            EncodeHintType.MARGIN to 1,
            EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.M
        )
        val matrix = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, sizePx, sizePx, hints)
        val width = matrix.width
        val height = matrix.height
        val pixels = IntArray(width * height)
        for (y in 0 until height) {
            val row = y * width
            for (x in 0 until width) {
                pixels[row + x] = if (matrix.get(x, y)) Color.BLACK else Color.WHITE
            }
        }
        return Bitmap.createBitmap(pixels, width, height, Bitmap.Config.ARGB_8888)
    }
}
