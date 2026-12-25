// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) MWMods

package com.mwmods.transfer.android

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.text.format.Formatter
import androidx.core.app.NotificationCompat
import com.mwmods.transfer.core.AskWhy
import com.mwmods.transfer.core.AutoAccept
import com.mwmods.transfer.core.BatchItem
import com.mwmods.transfer.core.BatchPlan
import com.mwmods.transfer.core.BrowserClient
import com.mwmods.transfer.core.BrowserEvent
import com.mwmods.transfer.core.BrowserServer
import com.mwmods.transfer.core.DataAccessPolicy
import com.mwmods.transfer.core.GroupKind
import com.mwmods.transfer.core.GroupOffer
import com.mwmods.transfer.core.HandshakeException
import com.mwmods.transfer.core.LineProgress
import com.mwmods.transfer.core.Meta
import com.mwmods.transfer.core.Protocol
import com.mwmods.transfer.core.SecureChannelException
import com.mwmods.transfer.core.SessionGuest
import com.mwmods.transfer.core.SessionHost
import com.mwmods.transfer.core.SessionLink
import com.mwmods.transfer.core.SessionListener
import com.mwmods.transfer.core.TransferResult
import com.mwmods.transfer.core.VersionMismatchException
import com.mwmods.transfer.core.isRetryable
import java.io.EOFException
import java.io.IOException
import java.io.File
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/**
 * Start with ContextCompat.startForegroundService(intent with ACTION_SEND or ACTION_RECEIVE).
 * Cancel with a plain startService(ACTION_CANCEL). Progress and results go through TransferSession.
 */
class TransferService : Service() {

    private var worker: Thread? = null
    @Volatile private var sessionHost: SessionHost? = null
    @Volatile private var sessionGuest: SessionGuest? = null
    @Volatile private var lastResult: TransferResult? = null
    /** Apps received during this connection, so their install buttons stay on screen across batches. */
    private val sessionApps = ArrayList<ReceivedApp>()
    @Volatile private var senderNetwork: SenderNetwork? = null
    @Volatile private var joiner: WifiJoiner? = null
    @Volatile private var browserStop: CountDownLatch? = null
    @Volatile private var userCancelled = false
    @Volatile private var peerGone = false
    /** A round broke and has not been carried on yet (guarded by [listenerLock]). */
    private var interrupted = false
    /** The other phone is out of reach right now (guarded by [listenerLock]). */
    private var peerLost = false
    private var lastDoneBytes = 0L
    private var lastTotalBytes = 0L
    /** What the batch being received holds, for the progress screen; [planRole] is the role it was made for (guarded by [listenerLock]). */
    private var plan: List<BatchItem> = emptyList()
    private var planRole: Role? = null
    private val listenerLock = Any()
    @Volatile private var role = Role.SEND
    private var lastNotifyMs = 0L
    private var wifiLock: WifiManager.WifiLock? = null
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_SEND -> begin(Role.SEND)
            ACTION_RECEIVE -> begin(Role.RECEIVE)
            ACTION_BROWSER -> begin(Role.SEND, browser = true)
            ACTION_CANCEL -> cancel()
            else -> stopSelf()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        CrashLog.service(false)
        sessionHost?.cancel()
        sessionGuest?.cancel()
        releaseNetwork()
        releaseLocks()
        super.onDestroy()
    }

    // ------------------------------------------------------------------ lifecycle

    private fun begin(newRole: Role, browser: Boolean = false) {
        // startForegroundService() obliges us to call startForeground() quickly, so do it first
        role = newRole
        enterForeground()
        CrashLog.service(true)
        if (worker?.isAlive == true) return

        userCancelled = false
        acquireLocks()
        worker = thread(name = "transfer-$newRole") {
            try {
                when {
                    browser -> runBrowser()
                    newRole == Role.SEND -> runSend()
                    else -> runReceive()
                }
            } catch (e: Throwable) {
                fail(e)
            } finally {
                releaseNetwork()
                releaseLocks()
                leaveForeground()
                stopSelf()
            }
        }
    }

    private fun cancel() {
        userCancelled = true
        sessionHost?.cancel()
        sessionGuest?.cancel()
        TransferSession.accept(emptyList())   // unblocks a pending "what do you want to receive?" screen
        browserStop?.countDown()
        if (worker?.isAlive != true) {
            leaveForeground()
            stopSelf()
        }
    }

    private fun fail(e: Throwable) {
        if (!userCancelled) CrashLog.error(tr("فشل النقل", "Transfer failed"), e)   // kept in the diagnostics log: the reason is not always visible
        if (userCancelled) {
            TransferSession.reset()
        } else if (e is NetworkProblem) {
            TransferSession.post(TransferState.Failed(e.message ?: tr("تعذّر تجهيز الاتصال", "Couldn’t prepare the connection"), e.fix))
        } else if (WifiHelper.isLocalNetworkBlock(e)) {
            TransferSession.post(
                TransferState.Failed(
                    tr("أندرويد 17 منع التطبيق من الاتصال بالجهاز الآخر (حماية الشبكة المحلية). اسمح له بإذن «الأجهزة القريبة» من أذونات التطبيق ثم أعد المحاولة", "Android 17 blocked the app from reaching the other device (local network protection). Grant “Nearby devices” in the app’s permissions, then try again"),
                    NetworkFix.APP_SETTINGS
                )
            )
        } else {
            TransferSession.post(TransferState.Failed(describe(e)))
        }
    }

    private fun describe(e: Throwable): String = when (e) {
        is VersionMismatchException -> tr("إصدار التطبيق على الجهاز الآخر مختلف. حدّث التطبيق على الجهازين إلى آخر نسخة ثم أعد المحاولة", "The other device has a different app version. Update the app on both devices to the latest version, then try again")
        is HandshakeException -> tr("رمز الاتصال غير صحيح، أو أن الجهاز الآخر رفض الاتصال", "Wrong connection code, or the other device declined the connection")
        is SecureChannelException -> tr("فشل التحقق الأمني من البيانات المستلمة", "Security check of the received data failed")
        is SocketTimeoutException -> tr("انتهت مهلة الاتصال", "Connection timed out")
        is ConnectException, is NoRouteToHostException -> tr("تعذّر الوصول إلى الجهاز الآخر، تأكد أنهما على نفس الشبكة", "Couldn’t reach the other device, make sure both are on the same network")
        is EOFException, is SocketException -> tr("انقطع الاتصال بالجهاز الآخر", "Lost connection to the other device")
        else -> e.message ?: e.javaClass.simpleName
    }

    // ------------------------------------------------------------------ send / receive

    private fun runSend() {
        val groups = TransferSession.pendingSend
        if (groups.isEmpty()) {
            TransferSession.post(TransferState.Failed(tr("لم يتم اختيار أي شيء للإرسال", "Nothing was selected to send")))
            return
        }

        // 1) a network the other phone can reach: the current Wi-Fi, or a private hotspot we start ourselves
        TransferSession.post(TransferState.Preparing(tr("جارٍ تجهيز الاتصال…", "Preparing the connection…")))
        updateNotification(tr("جارٍ تجهيز الاتصال…", "Preparing the connection…"), -1)
        val network = SenderNetwork(applicationContext)
        senderNetwork = network
        val ready = network.prepare { status ->
            TransferSession.post(TransferState.Preparing(status))
            updateNotification(status, -1)
        }

        // 2) listen, and show the QR code (address + secret code + Wi-Fi name/password when we made one).
        // The connection then stays open: this phone can also receive, and send more, without a new scan.
        val token = Protocol.newToken()
        val resolver = AndroidDestinationResolver(applicationContext, resumable = true)
        resolver.prepare()   // forgets only what is more than a day old: a transfer that broke can still be continued
        startNewSession()
        val host = SessionHost(
            token, groups, resolver, userChooser(), sessionListener(resolver),
            parallelFiles = { AppSettings.load(applicationContext).parallelFiles }   // read at the start of every batch
        )
        sessionGuest = null
        sessionHost = host
        // batches that did not get through when the previous connection ended follow the first one
        val rest = TransferSession.restartExtra
        TransferSession.restartExtra = emptyList()
        rest.forEach { host.send(it) }
        val port = host.start()
        TransferSession.post(TransferState.WaitingForReceiver(SessionLink(ready.host, port, token, ready.wifi)))
        updateNotification(tr("بانتظار الجهاز الآخر…", "Waiting for the other device…"), -1)

        TransferSession.moreSender = { more ->
            host.send(more)
            publishQueued()
        }
        TransferSession.retrier = { host.retry() }
        TransferSession.itemCanceller = { item -> cancelItem(item) }
        TransferSession.itemPauser = { item, paused -> pauseItem(item, paused) }
        try {
            host.run()
        } finally {
            TransferSession.moreSender = null
            TransferSession.retrier = null
            TransferSession.itemCanceller = null
            TransferSession.itemPauser = null
            TransferSession.postQueued(0)
            TransferSession.unsentBatches = if (userCancelled) emptyList() else host.unsentBatches()
        }
        if (userCancelled) TransferSession.reset()
    }

    /**
     * Browser mode: serve a web page for people without the app, until the owner stops it.
     * Needs the same kind of network as a normal send (existing Wi-Fi, or our private hotspot).
     */
    private fun runBrowser() {
        val files = TransferSession.pendingBrowserFiles
        val acceptUploads = TransferSession.pendingBrowserUploads
        if (files.isEmpty() && !acceptUploads) {
            TransferSession.post(TransferState.Failed(tr("لم يتم اختيار أي شيء للمشاركة", "Nothing was selected to share")))
            return
        }

        TransferSession.post(TransferState.Preparing(tr("جارٍ تجهيز الاتصال…", "Preparing the connection…")))
        updateNotification(tr("جارٍ تجهيز الاتصال…", "Preparing the connection…"), -1)
        val network = SenderNetwork(applicationContext)
        senderNetwork = network
        val ready = network.prepare { status ->
            TransferSession.post(TransferState.Preparing(status))
            updateNotification(status, -1)
        }

        val uploadSink = if (acceptUploads) {
            AndroidDestinationResolver(applicationContext)
                .sinkFor(GroupOffer(0, GroupKind.FILE, "", emptyMap(), emptyList()))
        } else {
            null
        }
        if (acceptUploads && uploadSink == null && files.isEmpty()) {
            throw NetworkProblem(tr("اسمح للتطبيق بالوصول إلى التخزين لاستلام الملفات", "Allow storage access so the app can receive files"), NetworkFix.APP_SETTINGS)
        }
        // sharing still works without storage access; only receiving needs it
        val uploadsOff = acceptUploads && uploadSink == null

        val token = Protocol.newBrowserToken()
        val holder = AtomicReference<BrowserServer?>(null)
        val urlRef = AtomicReference("")
        val ifaceRef = AtomicReference<String?>(null)
        val altUrlsRef = AtomicReference<List<String>>(emptyList())
        val lastActivity = AtomicReference<String?>(if (uploadsOff) tr("الاستلام متوقف: اسمح للتطبيق بالوصول إلى التخزين", "Receiving is off: allow storage access for the app") else null)

        fun publish() {
            val running = holder.get() ?: return
            if (urlRef.get().isEmpty()) return   // a first connection can arrive before the address is known: the screen needs it for the QR
            val devices = running.snapshot()
                .filter { it.state != BrowserClient.State.DENIED }
                .map { BrowserDevice(it.id, it.ip, it.userAgent, it.state, it.downloaded.get(), it.uploaded.get()) }
            TransferSession.post(
                TransferState.BrowserSharing(
                    url = urlRef.get(),
                    wifi = ready.wifi,
                    canDownload = running.fileCount() > 0,
                    canUpload = uploadSink != null,
                    devices = devices,
                    activity = lastActivity.get(),
                    offered = running.offeredNames(),
                    reached = running.reached(),
                    iface = ifaceRef.get(),
                    altUrls = altUrlsRef.get()
                )
            )
        }

        val serverFailure = AtomicReference<Throwable?>(null)
        val server = BrowserServer(token, files, uploadSink, object : BrowserServer.Listener {
            override fun onContact(ip: String) = publish()

            override fun onServerError(e: IOException) {
                serverFailure.set(e)
                browserStop?.countDown()
            }

            override fun onJoinRequest(client: BrowserClient) = publish()

            override fun onClientChanged(client: BrowserClient) = publish()

            override fun onEvent(client: BrowserClient, event: BrowserEvent) {
                lastActivity.set(describeEvent(event))
                publish()
            }
        })
        holder.set(server)

        val stop = CountDownLatch(1)
        browserStop = stop
        try {
            val port = server.start(8080)
            urlRef.set("http://" + ready.host + ":" + port + "/" + token + "/")
            // the phone's other private addresses (a second Wi-Fi interface, a hotspot...): offered when the first one does not open
            val addresses = LocalAddress.all()
            ifaceRef.set(addresses.firstOrNull { it.ip == ready.host }?.iface)
            altUrlsRef.set(
                addresses.filter { it.ip != ready.host }.map { "http://" + it.ip + ":" + port + "/" + token + "/" }
            )
            TransferSession.browserDecider = { id, allow -> server.decide(id, allow) }
            TransferSession.browserAdder = { more ->
                server.addFiles(more)
                publish()
            }
            publish()
            updateNotification(tr("المشاركة عبر المتصفح تعمل", "Browser sharing is running"), -1)
            stop.await()
        } finally {
            TransferSession.browserDecider = null
            TransferSession.browserAdder = null
            server.stop()
        }
        serverFailure.get()?.let { throw it }   // reported by fail(): the page would otherwise just never open
        TransferSession.reset()
    }

    private fun describeEvent(event: BrowserEvent): String = when (event) {
        is BrowserEvent.Downloading -> tr("جارٍ إرسال «", "Sending “") + event.name + tr("» ", "” ") + percentOf(event.done, event.total) + "%"
        is BrowserEvent.Downloaded -> tr("تم إرسال «", "Sent “") + event.name + tr("»", "”")
        is BrowserEvent.Uploading -> tr("جارٍ استلام «", "Receiving “") + event.name + tr("» ", "” ") + percentOf(event.done, event.total) + "%"
        is BrowserEvent.Uploaded -> tr("تم استلام «", "Received “") + event.name + tr("»", "”")
        is BrowserEvent.Failed -> tr("تعذّر «", "Failed “") + event.name + tr("»: ", "”: ") + event.reason
    }

    private fun percentOf(done: Long, total: Long): Int = if (total > 0) (done * 100 / total).toInt() else 100

    private fun runReceive() {
        val link = TransferSession.pendingReceive
        if (link == null) {
            TransferSession.post(TransferState.Failed(tr("لا يوجد رمز اتصال", "No connection code")))
            return
        }
        val wifi = link.wifi
        if (wifi != null) {
            val tip = if (Build.VERSION.SDK_INT >= 29) tr("إذا ظهرت نافذة من أندرويد اضغط «اتصال»", "If an Android prompt appears, tap “Connect”") else null
            TransferSession.post(TransferState.Preparing(tr("الاتصال بشبكة المرسل…", "Connecting to the sender’s network…"), tip))
            updateNotification(tr("الاتصال بشبكة المرسل…", "Connecting to the sender’s network…"), -1)
            val j = WifiJoiner(applicationContext)
            joiner = j
            val connected = try {
                j.join(wifi, link.host)
            } catch (e: NetworkProblem) {
                throw e
            } catch (e: Exception) {
                false
            }
            if (!connected) {
                throw NetworkProblem(
                    tr("تعذّر الاتصال بشبكة المرسل. تأكد أن الواي فاي يعمل ثم أعد المحاولة", "Couldn’t connect to the sender’s network. Make sure Wi-Fi is on, then try again"),
                    if (WifiHelper.isWifiOn(applicationContext)) NetworkFix.NONE else NetworkFix.WIFI_PANEL
                )
            }
        }

        val resolver = AndroidDestinationResolver(applicationContext, resumable = true)
        resolver.prepare()   // forgets only what is more than a day old: a transfer that broke can still be continued
        startNewSession()

        val guest = SessionGuest(
            link, resolver, userChooser(), sessionListener(resolver),
            retryPolicy = AppSettings.load(applicationContext).retryPolicy(),
            parallelFiles = { AppSettings.load(applicationContext).parallelFiles }   // read at the start of every batch
        )
        sessionHost = null
        sessionGuest = guest
        role = Role.RECEIVE
        // what this phone wanted to send and did not get through before the connection was lost
        val again = TransferSession.restartPush
        TransferSession.restartPush = emptyList()
        again.forEach { guest.send(it) }

        // This phone can receive what the other one sends, and send back, until someone ends the connection.
        // "Send" is allowed from the very first screen (before anything arrives, and while receiving): the
        // batch is queued and starts when the transfer in progress is over. Set before the screen appears.
        TransferSession.moreSender = { more ->
            guest.send(more)
            publishQueued()
        }
        TransferSession.retrier = { guest.retry() }
        TransferSession.itemCanceller = { item -> cancelItem(item) }
        TransferSession.itemPauser = { item, paused -> pauseItem(item, paused) }
        TransferSession.post(TransferState.Running(Role.RECEIVE, 0, 0))
        updateNotification(tr("جارٍ الاتصال…", "Connecting…"), -1)
        try {
            guest.run()
        } finally {
            TransferSession.moreSender = null
            TransferSession.retrier = null
            TransferSession.itemCanceller = null
            TransferSession.itemPauser = null
            TransferSession.postQueued(0)
            TransferSession.unsentBatches = if (userCancelled) emptyList() else guest.unsentBatches()
        }
        if (userCancelled) TransferSession.reset()
    }

    // ------------------------------------------------------------------ two-way session helpers

    private fun startNewSession() {
        lastResult = null
        peerGone = false
        synchronized(listenerLock) {
            interrupted = false
            peerLost = false
            lastDoneBytes = 0L
            lastTotalBytes = 0L
            plan = emptyList()
            planRole = null
        }
        synchronized(sessionApps) { sessionApps.clear() }
    }

    /** Tells the screen how many batches wait for their turn (this phone's own, not started yet). */
    private fun publishQueued() {
        TransferSession.postQueued(sessionHost?.pendingSends() ?: sessionGuest?.pendingSends() ?: 0)
    }

    /**
     * What the other phone offers. Normally the "what do you want to receive?" screen asks the user. With "receive by
     * itself" on (settings) the offer is accepted at once, except what still needs the user's word (see [AutoAccept]).
     * The setting is read at every offer, so turning it on or off during a connection counts for the next batch.
     */
    private fun userChooser(): (List<GroupOffer>) -> Collection<Int> = { offers ->
        val settings = AppSettings.load(applicationContext)
        val free = freeStorageBytes()
        val decision = AutoAccept.decide(
            offers = offers,
            enabled = settings.autoReceive,
            includeApps = settings.autoReceiveApps,
            canReceive = { canReceiveHere(it) },
            freeBytes = free
        )
        if (decision.ask.isEmpty()) {
            decision.accepted
        } else {
            val note = when (decision.why) {
                AskWhy.APPS ->
                    tr("الاستلام التلقائي مفعّل: الملفات العادية تُستلم مباشرة بعد قرارك هنا، أما التطبيقات وبيانات ", "Auto-receive is on: regular files are received right after your choice here, but apps and game ") +
                        tr("الألعاب فتحتاج موافقتك (يمكنك تغيير ذلك من الإعدادات).", "data need your approval (you can change this in Settings).")
                AskWhy.SPACE ->
                    tr("لم يبدأ الاستلام التلقائي لأن المساحة الفارغة على هاتفك (", "Auto-receive didn’t start because the free space on your phone (") + Formatter.formatFileSize(this, free) +
                        tr(") قد لا تكفي لهذه الملفات. اختر ما تريد استلامه.", ") may not be enough for these files. Choose what to receive.")
                else -> null
            }
            decision.accepted + TransferSession.askUser(decision.ask, Protocol.USER_DECISION_TIMEOUT_MS - 10_000L, note)
        }
    }

    /** Game data does not work on every Android version; those groups are shown as unavailable and never received. */
    private fun canReceiveHere(offer: GroupOffer): Boolean =
        !(offer.kind == GroupKind.APP_DATA || offer.kind == GroupKind.OBB) ||
            DataAccessPolicy.isSupported(Build.VERSION.SDK_INT, offer.kind)

    private fun appsSnapshot(): List<ReceivedApp> = synchronized(sessionApps) { sessionApps.toList() }

    private fun rememberReceivedApps(
        resolver: AndroidDestinationResolver,
        offers: List<GroupOffer>,
        result: TransferResult,
        cancelledGroups: Set<Int>
    ): List<ReceivedApp> {
        // an app the user cancelled is not offered for install, and the splits that did arrive are not kept
        for (group in offers) {
            if (group.kind == GroupKind.APP && group.id in cancelledGroups) {
                group.files.forEach { runCatching { File(resolver.stagingDir, it.relPath).delete() } }
            }
        }
        val found = offers
            .filter { it.kind == GroupKind.APP && it.id in result.acceptedGroupIds && it.id !in cancelledGroups }
            .mapNotNull { group ->
                // one corrupt split makes the whole app uninstallable, so it is not offered
                if (result.failed.any { it.groupId == group.id }) return@mapNotNull null
                val files = group.files.map { File(resolver.stagingDir, it.relPath) }
                // name and icon came with the offer; an older sender, or an icon that did not fit, is made up for
                // by reading them from the APK that just arrived
                var icon = group.meta[Meta.ICON]
                var label = group.meta[Meta.LABEL]?.takeIf { it.isNotBlank() }
                var versionName = group.meta[Meta.VERSION_NAME]
                if (icon == null || label == null) {
                    val base = files.firstOrNull { it.name.equals("base.apk", true) }
                        ?: files.firstOrNull { it.name.endsWith(".apk", true) }
                    val read = base?.let { AppIcons.readApk(applicationContext, it) }
                    if (read != null) {
                        icon = icon ?: read.icon
                        label = label ?: read.label
                        versionName = versionName ?: read.versionName
                    }
                }
                ReceivedApp(
                    packageName = group.meta[Meta.PACKAGE].orEmpty(),
                    label = label ?: group.title,
                    apkFiles = files,
                    icon = icon,
                    versionName = versionName,
                    versionCode = group.meta[Meta.VERSION_CODE]?.toLongOrNull() ?: 0L
                )
            }
        synchronized(sessionApps) {
            for (app in found) {
                sessionApps.removeAll { it.packageName == app.packageName }
                sessionApps.add(app)
            }
        }
        return found
    }

    /**
     * Game data / OBB that waited in the app's own folder and arrived complete may now be moved: they get their
     * marker, and DataMover moves them as soon as their app is installed (right away when it already is).
     */
    private fun markWaitingData(
        resolver: AndroidDestinationResolver,
        offers: List<GroupOffer>,
        result: TransferResult,
        cancelledGroups: Set<Int>
    ) {
        var any = false
        for (group in offers) {
            val area = DataArea.of(group.kind) ?: continue
            if (group.id in cancelledGroups) continue   // cancelled: what arrived of it does not move to the app
            if (group.id !in result.acceptedGroupIds || result.failed.any { it.groupId == group.id }) continue
            val pkg = group.meta[Meta.PACKAGE].orEmpty()
            if (PendingData.keyOf(area, pkg) !in resolver.stagedData) continue
            PendingData.markComplete(applicationContext, area, pkg, group.meta[Meta.LABEL] ?: group.title)
            any = true
        }
        if (any) DataMover.refresh(applicationContext)
    }

    // ------------------------------------------------------------------ cancelling one file

    /** Shows the list again (after a line changed), but only while it is on screen: never over a "reconnecting" screen. Hold [listenerLock]. */
    private fun repostPlan() {
        if (TransferSession.state.value is TransferState.Running) {
            TransferSession.post(TransferState.Running(role, lastDoneBytes, lastTotalBytes, plan))
        }
    }

    /**
     * Tells the batch that is moving to drop what [item] stands for (a file, or all the files of an app / game data).
     * true = done, false = too late (it had just finished), null = nothing is moving right now: the wish stays on the
     * list and goes to the next round (see onRoundPlan).
     */
    private fun cancelInRound(item: BatchItem): Boolean? {
        val files = if (item.fileIndex >= 0) item.fileIndex..item.fileIndex else 0 until item.fileCount
        var result: Boolean? = false
        for (file in files) {
            val one = sessionHost?.cancelFile(item.groupId, file) ?: sessionGuest?.cancelFile(item.groupId, file)
            if (one == null) return null
            if (one) result = true
        }
        return result
    }

    /** The user confirmed "cancel this file" on a line of the list. */
    private fun cancelItem(item: BatchItem) {
        thread(name = "cancel-file") {   // a group can hold thousands of files: never on the main thread
            synchronized(listenerLock) {
                if (peerGone) return@thread
                val line = plan.firstOrNull { it.key == item.key && it.size == item.size && it.title == item.title } ?: return@thread   // the line the user saw, not one of a newer batch
                if (line.cancelled || line.isComplete) return@thread
                plan = BatchPlan.withCancelledKey(plan, line.key, true)   // the screen shows it at once
                repostPlan()
            }
            if (cancelInRound(item) == false) {
                // it had just finished: the file is kept, the line goes back
                synchronized(listenerLock) {
                    plan = BatchPlan.withCancelledKey(plan, item.key, false)
                    repostPlan()
                }
            }
        }
    }

    // ------------------------------------------------------------------ pausing one file

    /**
     * Tells the batch that is moving to hold (or let go of) the line [item]: a file, or with fileIndex -1 a whole app / data
     * group. true = done, false = it cannot be paused (it just ended), null = nothing is moving right now.
     */
    private fun pauseInRound(item: BatchItem, paused: Boolean): Boolean? =
        sessionHost?.pauseFile(item.groupId, item.fileIndex, paused) ?: sessionGuest?.pauseFile(item.groupId, item.fileIndex, paused)

    /**
     * The user tapped ⏸ / ▶ on a line of the list. One line is one call that never blocks (unlike cancelling an app with
     * thousands of files), so it runs here, in the order of the taps, and the screen changes at once.
     */
    private fun pauseItem(item: BatchItem, paused: Boolean) {
        synchronized(listenerLock) {
            if (peerGone) return
            val line = plan.firstOrNull { it.key == item.key && it.size == item.size && it.title == item.title } ?: return   // the line the user saw, not one of a newer batch
            if (line.cancelled || line.isComplete || line.paused == paused) return
            plan = BatchPlan.withPausedKey(plan, line.key, paused)
            repostPlan()
            // a resume made while the round is between two files, or an instant after it ended, has nothing to resume
            if (pauseInRound(item, paused) != true) {
                plan = BatchPlan.withPausedKey(plan, item.key, !paused)
                repostPlan()
            }
            refreshPausedNotification()
        }
    }

    /** The notification says so while the batch waits at a paused line. Hold [listenerLock]. */
    private fun refreshPausedNotification() {
        if (BatchPlan.holding(plan)) {   // every line still to move is paused: nothing moves until one is resumed
            val live = BatchPlan.live(plan)
            val percent = if (live.totalBytes > 0) (live.doneBytes * 100 / live.totalBytes).toInt() else -1
            updateNotification(tr("متوقف مؤقتاً", "Paused"), percent)
        } else {
            lastNotifyMs = 0L   // the next progress report brings the usual text back
        }
    }

    /**
     * Callbacks come from several session threads. They run one at a time, and nothing is shown after the
     * other phone left: a late progress or failure of a round that was cut by the departure must not turn
     * "the other phone left" back into a transfer screen.
     */
    private fun sessionListener(resolver: AndroidDestinationResolver): SessionListener = object : SessionListener {
        override fun onRoundStarted(sending: Boolean) {
            synchronized(listenerLock) {
                if (peerGone) return
                val newRole = if (sending) Role.SEND else Role.RECEIVE
                // The same batch tried again after a break keeps its list (and where it had got to) on screen, so the
                // screen does not fall back to the plain one while the two phones check what is already there.
                val sameBatchAgain = interrupted && newRole == planRole && plan.isNotEmpty()
                if (!sameBatchAgain) {
                    plan = emptyList()
                    planRole = null
                } else {
                    plan = BatchPlan.withoutPaused(plan)   // a round that starts over holds nothing
                }
                interrupted = false
                role = newRole
                if (sameBatchAgain) {
                    TransferSession.post(TransferState.Running(role, lastDoneBytes, BatchPlan.totalBytes(plan), plan))
                } else {
                    TransferSession.post(TransferState.Running(role, 0, 0))
                }
                publishQueued()
            }
        }

        /** Both phones know what was accepted: the screen lists those files, each with its own progress line. */
        override fun onRoundPlan(sending: Boolean, groups: List<GroupOffer>) {
            val cancelledBefore: List<BatchItem>
            synchronized(listenerLock) {
                if (peerGone) return
                role = if (sending) Role.SEND else Role.RECEIVE
                val items = BatchPlan.items(groups)
                // The same batch again (after a break): the list keeps what the user cancelled, its bytes already there
                // stay counted and it does not jump back. Anything else is a new batch with a new list.
                val same = BatchPlan.sameLayout(items, plan)
                val shown = BatchPlan.withoutPaused(if (same) plan else items)   // every round starts with nothing paused
                val done = if (same) lastDoneBytes else 0L
                plan = shown
                planRole = role
                lastDoneBytes = done
                lastTotalBytes = BatchPlan.totalBytes(shown)
                TransferSession.post(TransferState.Running(role, done, lastTotalBytes, shown))
                cancelledBefore = shown.filter { it.cancelled }
            }
            // what was cancelled before the break goes to the new round too, so those files stay out
            for (item in cancelledBefore) cancelInRound(item)
        }

        /** One file of the batch was cancelled, here or on the other phone: its line says so, and it leaves the totals. */
        override fun onFileCancelled(sending: Boolean, groupId: Int, fileIndex: Int) {
            synchronized(listenerLock) {
                if (peerGone) return
                val marked = BatchPlan.withCancelled(plan, groupId, fileIndex)
                if (marked === plan) return
                plan = marked
                repostPlan()
            }
        }

        /** A line was paused or resumed, here or on the other phone: its row shows it, and the batch waits at it. */
        override fun onFilePaused(sending: Boolean, groupId: Int, fileIndex: Int, paused: Boolean) {
            synchronized(listenerLock) {
                if (peerGone) return
                val marked = BatchPlan.withPaused(plan, groupId, fileIndex, paused)
                if (marked === plan) return
                plan = marked
                repostPlan()
                refreshPausedNotification()
            }
        }

        /** Several files move at once: every line of the list gets its own bytes (called just before [onProgress]). */
        override fun onLinesProgress(sending: Boolean, lines: List<LineProgress>) {
            synchronized(listenerLock) {
                if (peerGone) return
                val updated = BatchPlan.withProgress(plan, lines)
                if (updated === plan) return
                plan = updated
                repostPlan()
            }
        }

        override fun onProgress(sending: Boolean, doneBytes: Long, totalBytes: Long) {
            synchronized(listenerLock) {
                if (peerGone) return
                role = if (sending) Role.SEND else Role.RECEIVE
                lastDoneBytes = doneBytes
                lastTotalBytes = totalBytes
                TransferSession.post(TransferState.Running(role, doneBytes, totalBytes, plan))
                val now = SystemClock.elapsedRealtime()
                if (now - lastNotifyMs >= 1_000) {
                    lastNotifyMs = now
                    // a cancelled file is not part of the work: the percent counts what is still going to travel
                    val live = if (plan.isEmpty()) null else BatchPlan.live(plan)
                    val percent = when {
                        live != null -> if (live.totalBytes > 0) (live.doneBytes * 100 / live.totalBytes).toInt() else 100
                        totalBytes > 0 -> (doneBytes * 100 / totalBytes).toInt()
                        else -> -1
                    }
                    updateNotification(if (sending) tr("جارٍ الإرسال…", "Sending…") else tr("جارٍ الاستلام…", "Receiving…"), percent)
                }
            }
        }

        override fun onRoundFinished(sending: Boolean, result: TransferResult, offers: List<GroupOffer>) {
            synchronized(listenerLock) {
                if (peerGone) return
                interrupted = false
                if (!sending) {
                    // whole lines (an app, a game's data) the user cancelled, here or on the other phone
                    val cancelledGroups = plan.filter { it.cancelled && it.fileIndex == -1 }.map { it.groupId }.toSet()
                    val found = rememberReceivedApps(resolver, offers, result, cancelledGroups)
                    AppLibrary.saveAsync(applicationContext, found)   // so the apps also show in the Library
                    markWaitingData(resolver, offers, result, cancelledGroups)
                }
                // every line cancelled: nothing was moved, and the screen says so instead of "done"
                val allCancelled = plan.isNotEmpty() && plan.all { it.cancelled }
                val shown = if (allCancelled) result.copy(acceptedGroupIds = emptySet()) else result
                lastResult = shown
                lastDoneBytes = 0L
                lastTotalBytes = 0L
                plan = emptyList()
                planRole = null
                role = if (sending) Role.SEND else Role.RECEIVE
                TransferSession.post(TransferState.Finished(role, shown, appsSnapshot(), sessionOpen = true))
                publishQueued()
                updateNotification(tr("الاتصال قائم، يمكنك إرسال أو استلام المزيد", "Connected, you can send or receive more"), -1)
            }
        }

        /** The round broke and this phone tries again by itself in [delayMs]: what arrived is kept. */
        override fun onRoundRetrying(sending: Boolean, error: Throwable, attempt: Int, maxAttempts: Int, delayMs: Long) {
            synchronized(listenerLock) {
                if (peerGone) return
                interrupted = true
                role = if (sending) Role.SEND else Role.RECEIVE
                TransferSession.post(
                    TransferState.Interrupted(
                        role, InterruptKind.AUTO, describe(error), attempt, maxAttempts,
                        nextTryAtMs = SystemClock.elapsedRealtime() + delayMs,
                        doneBytes = lastDoneBytes, totalBytes = lastTotalBytes
                    )
                )
                updateNotification(tr("انقطع النقل، ستُعاد المحاولة تلقائياً…", "Transfer interrupted, retrying automatically…"), -1)
            }
        }

        override fun onRoundFailed(sending: Boolean, error: Throwable) {
            synchronized(listenerLock) {
                if (peerGone) return
                role = if (sending) Role.SEND else Role.RECEIVE
                if (isRetryable(error)) {
                    interrupted = true
                    // The phone that shows the code cannot dial: it waits for the other one to ask again by itself
                    // (kind AUTO without a countdown). The phone that scanned has used its automatic tries: the
                    // user decides (kind MANUAL).
                    val waiting = sessionHost != null
                    TransferSession.post(
                        TransferState.Interrupted(
                            role, if (waiting) InterruptKind.AUTO else InterruptKind.MANUAL, describe(error),
                            doneBytes = lastDoneBytes, totalBytes = lastTotalBytes
                        )
                    )
                    updateNotification(tr("انقطع النقل", "Transfer interrupted"), -1)
                } else {
                    interrupted = false
                    plan = emptyList()
                    planRole = null
                    TransferSession.post(
                        TransferState.Finished(
                            role, TransferResult(emptySet(), emptyList()), appsSnapshot(),
                            sessionOpen = true, note = describe(error)
                        )
                    )
                }
                publishQueued()
            }
        }

        /** The control connection to the other phone is gone (Wi-Fi dropped, phone asleep...): the app looks for it. */
        override fun onPeerLost() {
            synchronized(listenerLock) {
                if (peerGone) return
                peerLost = true
                TransferSession.post(
                    TransferState.Interrupted(
                        role, InterruptKind.PEER_LOST, tr("فُقد الاتصال بالجهاز الآخر", "Lost connection to the other device"),
                        doneBytes = lastDoneBytes, totalBytes = lastTotalBytes
                    )
                )
                updateNotification(tr("فُقد الاتصال، جارٍ البحث عن الجهاز الآخر…", "Connection lost, looking for the other device…"), -1)
            }
        }

        override fun onPeerBack() {
            synchronized(listenerLock) {
                if (peerGone) return
                peerLost = false
                val done = lastResult
                if (interrupted) {
                    // the broken batch starts again in a moment (and goes on from where it stopped)
                    TransferSession.post(
                        TransferState.Interrupted(
                            role, InterruptKind.AUTO, tr("عاد الاتصال، جارٍ استكمال النقل", "Connection restored, resuming the transfer"),
                            doneBytes = lastDoneBytes, totalBytes = lastTotalBytes
                        )
                    )
                } else if (done != null) {
                    TransferSession.post(TransferState.Finished(role, done, appsSnapshot(), sessionOpen = true))
                } else {
                    // a batch that is still moving keeps its list on screen
                    TransferSession.post(
                        if (plan.isNotEmpty()) TransferState.Running(role, lastDoneBytes, lastTotalBytes, plan)
                        else TransferState.Running(role, 0, 0)
                    )
                }
                updateNotification(tr("عاد الاتصال", "Connection restored"), -1)
            }
        }

        override fun onPeerGone() {
            synchronized(listenerLock) {
                peerGone = true
                plan = emptyList()
                planRole = null
                if (userCancelled) return
                TransferSession.postQueued(0)

                // What did not get through can be carried on: a phone that scanned connects again; the phone that
                // showed the code shows a new one for the rest. What already arrived is not sent twice.
                val unsentHere = (sessionHost?.unsentBatches() ?: sessionGuest?.unsentBatches()).orEmpty()
                TransferSession.unsentBatches = unsentHere
                val restart = when {
                    sessionHost != null -> if (unsentHere.isNotEmpty()) RestartKind.RESEND else RestartKind.NONE
                    interrupted || unsentHere.isNotEmpty() -> RestartKind.RECONNECT
                    else -> RestartKind.NONE
                }
                val note = when {
                    peerLost || interrupted -> tr("انقطع الاتصال بالجهاز الآخر ولم يعد", "The other device disconnected and didn’t come back")
                    else -> tr("غادر الجهاز الآخر وانتهى الاتصال", "The other device left and the connection ended")
                }
                TransferSession.post(
                    TransferState.Finished(
                        role, lastResult ?: TransferResult(emptySet(), emptyList()), appsSnapshot(),
                        sessionOpen = false, note = note, restart = restart
                    )
                )
            }
        }
    }

    /** Stops our hotspot / leaves the sender's Wi-Fi and gives the phone back its normal network. */
    private fun releaseNetwork() {
        senderNetwork?.release()
        senderNetwork = null
        joiner?.leave()
        joiner = null
    }

    // ------------------------------------------------------------------ notification

    private fun enterForeground() {
        ensureChannel()
        val notification = buildNotification(tr("جارٍ التحضير…", "Preparing…"), -1)
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    @Suppress("DEPRECATION")
    private fun leaveForeground() {
        if (Build.VERSION.SDK_INT >= 24) stopForeground(STOP_FOREGROUND_REMOVE) else stopForeground(true)
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, tr("نقل الملفات", "File transfer"), NotificationManager.IMPORTANCE_LOW)
            )
        }
    }

    private fun updateNotification(text: String, percent: Int) {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.notify(NOTIFICATION_ID, buildNotification(text, percent))
    }

    private fun immutableFlags(): Int =
        if (Build.VERSION.SDK_INT >= 23) PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        else PendingIntent.FLAG_UPDATE_CURRENT

    private fun buildNotification(text: String, percent: Int): Notification {
        val open = packageManager.getLaunchIntentForPackage(packageName)
            ?.let { PendingIntent.getActivity(this, 0, it, immutableFlags()) }
        val cancel = PendingIntent.getService(
            this, 1, Intent(this, TransferService::class.java).setAction(ACTION_CANCEL), immutableFlags()
        )
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(if (role == Role.SEND) android.R.drawable.stat_sys_upload else android.R.drawable.stat_sys_download)
            .setContentTitle(tr("نقل الملفات", "File transfer"))
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(open)
            .addAction(0, tr("إلغاء", "Cancel"), cancel)
        if (percent >= 0) builder.setProgress(100, percent, false) else builder.setProgress(0, 0, true)
        return builder.build()
    }

    // ------------------------------------------------------------------ locks

    @Suppress("DEPRECATION")
    private fun acquireLocks() {
        val wifi = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        val mode = if (Build.VERSION.SDK_INT >= 29) WifiManager.WIFI_MODE_FULL_LOW_LATENCY else WifiManager.WIFI_MODE_FULL_HIGH_PERF
        wifiLock = wifi?.createWifiLock(mode, "transfer:wifi")?.also {
            it.setReferenceCounted(false)
            it.acquire()
        }
        val power = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "transfer:cpu").also {
            it.setReferenceCounted(false)
            it.acquire(2 * 60 * 60 * 1000L)
        }
    }

    private fun releaseLocks() {
        wifiLock?.let { if (it.isHeld) it.release() }
        wakeLock?.let { if (it.isHeld) it.release() }
        wifiLock = null
        wakeLock = null
    }

    companion object {
        const val ACTION_SEND = "com.mwmods.transfer.SEND"
        const val ACTION_RECEIVE = "com.mwmods.transfer.RECEIVE"
        const val ACTION_BROWSER = "com.mwmods.transfer.BROWSER"
        const val ACTION_CANCEL = "com.mwmods.transfer.CANCEL"
        private const val CHANNEL_ID = "transfer"
        private const val NOTIFICATION_ID = 4711
    }
}
