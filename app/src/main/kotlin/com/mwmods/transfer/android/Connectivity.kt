// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) MWMods

package com.mwmods.transfer.android

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.location.LocationManager
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.Uri
import android.net.wifi.SoftApConfiguration
import android.net.wifi.WifiConfiguration
import android.net.wifi.WifiManager
import android.net.wifi.WifiNetworkSpecifier
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import androidx.core.location.LocationManagerCompat
import com.mwmods.transfer.core.WifiCredentials
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/*
 * What Android allows an app to do by itself (this decides the design):
 *  - Start a private hotspot ................. yes, since Android 8 (LocalOnlyHotspot). Needs the location
 *                                              permission (Android 12-: plus Location switched on) or
 *                                              NEARBY_WIFI_DEVICES (Android 13+). SSID/password are random.
 *  - Switch Wi-Fi on/off ..................... only up to Android 9. Later versions: settings panel, one tap.
 *  - Join a given Wi-Fi network ............... Android 9-: silently. Android 10+: WifiNetworkSpecifier,
 *                                              the system asks the user to tap "Connect" once.
 *  - Start the normal (internet) hotspot ...... no, not on any recent version.
 */

/** What the UI should offer when automatic setup could not finish. */
enum class NetworkFix { NONE, LOCATION_SETTINGS, HOTSPOT_SETTINGS, WIFI_PANEL, APP_SETTINGS }

class NetworkProblem(message: String, val fix: NetworkFix = NetworkFix.NONE) : IOException(message)

object WifiHelper {
    private fun wifiManager(context: Context): WifiManager =
        context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager

    fun isWifiOn(context: Context): Boolean = wifiManager(context).isWifiEnabled

    /** Android 9 and below can switch Wi-Fi on without asking. Returns false when that is not allowed. */
    @Suppress("DEPRECATION")
    fun enableSilentlyIfAllowed(context: Context): Boolean {
        if (Build.VERSION.SDK_INT > 28) return false
        return wifiManager(context).setWifiEnabled(true)
    }

    /** Android 10+: a small sheet with a Wi-Fi switch. Older: the normal Wi-Fi settings. */
    fun wifiPanelIntent(): Intent =
        if (Build.VERSION.SDK_INT >= 29) Intent(Settings.Panel.ACTION_WIFI) else Intent(Settings.ACTION_WIFI_SETTINGS)

    fun hotspotSettingsIntent(): Intent = Intent(Settings.ACTION_WIRELESS_SETTINGS)

    fun locationSettingsIntent(): Intent = Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)

    fun appSettingsIntent(context: Context): Intent =
        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}"))

    /** Runtime permissions that starting our own hotspot needs on this Android version. */
    fun hotspotPermissions(): List<String> = when {
        Build.VERSION.SDK_INT >= 33 -> listOf("android.permission.NEARBY_WIFI_DEVICES")
        Build.VERSION.SDK_INT >= 26 -> listOf(Manifest.permission.ACCESS_FINE_LOCATION)
        else -> emptyList()
    }

    fun missingHotspotPermissions(context: Context): List<String> = hotspotPermissions().filter {
        ContextCompat.checkSelfPermission(context, it) != PackageManager.PERMISSION_GRANTED
    }

    /**
     * Android 17+: local-network protection fails every socket to or from the other phone with EACCES unless the app
     * holds these (the "Nearby devices" group). Needed on every path that talks to the other phone, hotspot or not.
     */
    fun localNetworkPermissions(): List<String> =
        if (Build.VERSION.SDK_INT >= 37) {
            listOf("android.permission.NEARBY_WIFI_DEVICES", "android.permission.ACCESS_LOCAL_NETWORK")
        } else {
            emptyList()
        }

    fun missingLocalNetworkPermissions(context: Context): List<String> = localNetworkPermissions().filter {
        ContextCompat.checkSelfPermission(context, it) != PackageManager.PERMISSION_GRANTED
    }

    /** True when [e] (or one of its causes) is the EACCES that Android 17 gives to a blocked local-network socket. */
    fun isLocalNetworkBlock(e: Throwable): Boolean {
        if (Build.VERSION.SDK_INT < 37) return false
        var t: Throwable? = e
        var depth = 0
        while (t != null && depth < 6) {
            if (t is java.net.SocketException && t.message?.contains("EACCES") == true) return true
            if (t is android.system.ErrnoException && t.errno == android.system.OsConstants.EACCES) return true
            t = t.cause
            depth++
        }
        return false
    }

    /** Android 8-12 refuse to start a local hotspot while the Location switch is off. */
    fun needsLocationSwitch(): Boolean = Build.VERSION.SDK_INT in 26..32

    fun isLocationSwitchOn(context: Context): Boolean {
        val manager = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
        return LocationManagerCompat.isLocationEnabled(manager)
    }
}

/** Starts and stops a private, internet-less hotspot (Android 8+). */
class HotspotController(context: Context) {
    private val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager

    @Volatile
    private var reservation: WifiManager.LocalOnlyHotspotReservation? = null

    /** Blocks up to ~20 s: call from a worker thread. Returns the random SSID/password Android picked. */
    @SuppressLint("MissingPermission")
    fun start(): WifiCredentials {
        if (Build.VERSION.SDK_INT < 26) {
            throw NetworkProblem(tr("جهازك لا يدعم تشغيل الشبكة المؤقتة تلقائياً، شغّل الهوتسبوت يدوياً", "Your device can’t start a temporary network automatically, turn on the hotspot manually"), NetworkFix.HOTSPOT_SETTINGS)
        }
        val latch = CountDownLatch(1)
        val started = AtomicReference<WifiManager.LocalOnlyHotspotReservation?>(null)
        val failure = AtomicReference<String?>(null)
        try {
            wifi.startLocalOnlyHotspot(object : WifiManager.LocalOnlyHotspotCallback() {
                override fun onStarted(r: WifiManager.LocalOnlyHotspotReservation) {
                    started.set(r)
                    latch.countDown()
                }

                override fun onFailed(reason: Int) {
                    failure.set(describe(reason))
                    latch.countDown()
                }
            }, Handler(Looper.getMainLooper()))
        } catch (e: SecurityException) {
            throw NetworkProblem(tr("يحتاج التطبيق إذن الأجهزة القريبة أو الموقع لتشغيل الشبكة المؤقتة", "The app needs the Nearby devices or Location permission to start the temporary network"), NetworkFix.APP_SETTINGS)
        } catch (e: IllegalStateException) {
            throw NetworkProblem(tr("تعذّر تشغيل الشبكة المؤقتة الآن", "Couldn’t start the temporary network right now"), NetworkFix.HOTSPOT_SETTINGS)
        }

        if (!latch.await(20, TimeUnit.SECONDS)) {
            throw NetworkProblem(tr("انتهت مهلة تشغيل الشبكة المؤقتة", "Starting the temporary network timed out"), NetworkFix.HOTSPOT_SETTINGS)
        }
        val r = started.get()
            ?: throw NetworkProblem(failure.get() ?: tr("تعذّر تشغيل الشبكة المؤقتة", "Couldn’t start the temporary network"), NetworkFix.HOTSPOT_SETTINGS)
        reservation = r
        val credentials = credentialsOf(r)
        if (credentials == null) {
            stop()
            throw NetworkProblem(tr("تعذّر قراءة بيانات الشبكة المؤقتة", "Couldn’t read the temporary network details"), NetworkFix.HOTSPOT_SETTINGS)
        }
        return credentials
    }

    fun stop() {
        val r = reservation
        reservation = null
        if (r != null) runCatching { r.close() }
    }

    private fun describe(reason: Int): String = when (reason) {
        WifiManager.LocalOnlyHotspotCallback.ERROR_NO_CHANNEL ->
            tr("لا توجد قناة واي فاي متاحة للشبكة المؤقتة", "No Wi-Fi channel is available for the temporary network")
        WifiManager.LocalOnlyHotspotCallback.ERROR_INCOMPATIBLE_MODE ->
            tr("الشبكة المؤقتة لا تعمل مع وضع الجهاز الحالي (قد يكون الهوتسبوت أو وضع الطيران مفعّلاً)", "The temporary network doesn’t work in the device’s current mode (hotspot or airplane mode may be on)")
        WifiManager.LocalOnlyHotspotCallback.ERROR_TETHERING_DISALLOWED ->
            tr("الجهاز يمنع تشغيل نقطة الاتصال", "This device blocks starting a hotspot")
        else -> tr("تعذّر تشغيل الشبكة المؤقتة", "Couldn’t start the temporary network")
    }

    @Suppress("DEPRECATION")
    private fun credentialsOf(r: WifiManager.LocalOnlyHotspotReservation): WifiCredentials? {
        if (Build.VERSION.SDK_INT >= 30) {
            val config = r.softApConfiguration
            val ssid = config.ssid ?: return null
            val pass = config.passphrase.orEmpty()
            val security = when (config.securityType) {
                SoftApConfiguration.SECURITY_TYPE_OPEN -> 0
                SoftApConfiguration.SECURITY_TYPE_WPA3_SAE -> 3
                else -> 2
            }
            return WifiCredentials(ssid, pass, security)
        }
        val config = r.wifiConfiguration ?: return null
        val ssid = config.SSID?.trim('"') ?: return null
        val pass = config.preSharedKey?.trim('"').orEmpty()
        return WifiCredentials(ssid, pass, if (pass.isEmpty()) 0 else 2)
    }
}

/**
 * Sender side: finds (or creates) a network the other phone can reach.
 *  1. Already on Wi-Fi, or our own hotspot is on -> use that, nothing else to do.
 *  2. Otherwise start a private hotspot; its name and password travel inside the QR code.
 */
class SenderNetwork(private val context: Context) {
    class Ready(val host: String, val wifi: WifiCredentials?)

    private var hotspot: HotspotController? = null

    /** Blocking. Throws NetworkProblem (with a suggested fix) when setup cannot finish by itself. */
    fun prepare(onStatus: (String) -> Unit): Ready {
        LocalAddress.find()?.let { return Ready(it, null) }

        if (Build.VERSION.SDK_INT < 26) {
            throw NetworkProblem(tr("شغّل الهوتسبوت أو اتصل بشبكة واي فاي ثم أعد المحاولة", "Turn on the hotspot or connect to a Wi-Fi network, then try again"), NetworkFix.HOTSPOT_SETTINGS)
        }
        if (WifiHelper.missingHotspotPermissions(context).isNotEmpty()) {
            throw NetworkProblem(tr("اسمح للتطبيق بالإذن المطلوب لتشغيل الشبكة المؤقتة", "Grant the app the required permission to start the temporary network"), NetworkFix.APP_SETTINGS)
        }
        if (WifiHelper.needsLocationSwitch() && !WifiHelper.isLocationSwitchOn(context)) {
            throw NetworkProblem(tr("يطلب أندرويد تشغيل خدمة الموقع (GPS) لإنشاء الشبكة المؤقتة", "Android requires Location (GPS) to be on to create the temporary network"), NetworkFix.LOCATION_SETTINGS)
        }

        onStatus(tr("جارٍ تشغيل شبكة مؤقتة…", "Starting a temporary network…"))
        val controller = HotspotController(context)
        val credentials = controller.start()
        hotspot = controller

        onStatus(tr("انتظار جاهزية الشبكة…", "Waiting for the network to be ready…"))
        val host = waitForAddress() ?: FALLBACK_HOTSPOT_IP
        return Ready(host, credentials)
    }

    fun release() {
        hotspot?.stop()
        hotspot = null
    }

    private fun waitForAddress(): String? {
        repeat(30) {
            LocalAddress.find()?.let { return it }
            Thread.sleep(300)
        }
        return null
    }

    companion object {
        private const val FALLBACK_HOTSPOT_IP = "192.168.43.1"
    }
}

/**
 * Receiver side: joins the sender's private network and binds this process to it,
 * so the transfer socket goes through that Wi-Fi even though it has no internet.
 */
class WifiJoiner(context: Context) {
    private val app = context.applicationContext
    private val cm = app.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    private val wm = app.getSystemService(Context.WIFI_SERVICE) as WifiManager

    @Volatile
    private var callback: ConnectivityManager.NetworkCallback? = null
    private var legacyNetworkId = -1

    /** Blocking (up to [timeoutMs]). true = connected and bound. Call [leave] when the transfer ends. */
    fun join(wifi: WifiCredentials, hostIp: String, timeoutMs: Long = 45_000): Boolean {
        if (LocalAddress.sharesSubnetWith(hostIp)) return true   // already on that network

        val request = if (Build.VERSION.SDK_INT >= 29) {
            specifierRequest(wifi)
        } else {
            enableLegacy(wifi)
            NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build()
        }

        val latch = CountDownLatch(1)
        val found = AtomicReference<Network?>(null)
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                consider(network, cm.getLinkProperties(network))
            }

            override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
                consider(network, linkProperties)
            }

            override fun onUnavailable() {
                latch.countDown()
            }

            private fun consider(network: Network, properties: LinkProperties?) {
                if (found.get() == null && properties != null && reaches(properties, hostIp)) {
                    found.set(network)
                    latch.countDown()
                }
            }
        }
        callback = cb
        if (Build.VERSION.SDK_INT >= 26) cm.requestNetwork(request, cb, timeoutMs.toInt()) else cm.requestNetwork(request, cb)

        latch.await(timeoutMs, TimeUnit.MILLISECONDS)
        val network = found.get()
        if (network == null) {
            leave()
            return false
        }
        bind(network)
        return true
    }

    fun leave() {
        unbind()
        val cb = callback
        callback = null
        if (cb != null) runCatching { cm.unregisterNetworkCallback(cb) }
        if (legacyNetworkId >= 0) {
            val id = legacyNetworkId
            legacyNetworkId = -1
            @Suppress("DEPRECATION")
            runCatching {
                wm.removeNetwork(id)
                wm.reconnect()   // back to the user's usual Wi-Fi
            }
        }
    }

    @RequiresApi(29)
    private fun specifierRequest(wifi: WifiCredentials): NetworkRequest {
        val specifier = WifiNetworkSpecifier.Builder().setSsid(wifi.ssid)
        when (wifi.security) {
            3 -> specifier.setWpa3Passphrase(wifi.passphrase)
            2 -> specifier.setWpa2Passphrase(wifi.passphrase)
        }
        return NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)   // the sender's network has no internet
            .setNetworkSpecifier(specifier.build())
            .build()
    }

    /** Android 9 and below: add the network and switch to it silently. */
    @Suppress("DEPRECATION")
    private fun enableLegacy(wifi: WifiCredentials) {
        if (!wm.isWifiEnabled) {
            wm.setWifiEnabled(true)
            var waited = 0
            while (!wm.isWifiEnabled && waited < 5_000) {
                Thread.sleep(250)
                waited += 250
            }
        }
        val config = WifiConfiguration()
        config.SSID = "\"${wifi.ssid}\""
        if (wifi.security == 0) {
            config.allowedKeyManagement.set(WifiConfiguration.KeyMgmt.NONE)
        } else {
            config.preSharedKey = "\"${wifi.passphrase}\""
            config.allowedKeyManagement.set(WifiConfiguration.KeyMgmt.WPA_PSK)
        }
        val id = wm.addNetwork(config)
        if (id < 0) throw NetworkProblem(tr("تعذّرت إضافة شبكة المرسل إلى هذا الجهاز", "Couldn’t add the sender’s network to this device"))
        legacyNetworkId = id
        wm.disconnect()
        wm.enableNetwork(id, true)
        wm.reconnect()
    }

    @Suppress("DEPRECATION")
    private fun bind(network: Network) {
        if (Build.VERSION.SDK_INT >= 23) cm.bindProcessToNetwork(network) else ConnectivityManager.setProcessDefaultNetwork(network)
    }

    @Suppress("DEPRECATION")
    private fun unbind() {
        runCatching {
            if (Build.VERSION.SDK_INT >= 23) cm.bindProcessToNetwork(null) else ConnectivityManager.setProcessDefaultNetwork(null)
        }
    }

    /** Does this network contain [host]? (Same IPv4 subnet as one of its addresses.) */
    private fun reaches(properties: LinkProperties, host: String): Boolean {
        val target = try {
            InetAddress.getByName(host).address
        } catch (e: Exception) {
            return false
        }
        for (linkAddress in properties.linkAddresses) {
            val address = linkAddress.address
            if (address is Inet4Address && LocalAddress.sameSubnet(address.address, target, linkAddress.prefixLength)) {
                return true
            }
        }
        return false
    }
}
