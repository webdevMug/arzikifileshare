package com.arziki.fileshare

import android.app.Application
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.SocketTimeoutException
import java.security.SecureRandom
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class TransferItem(val name: String, val sending: Boolean, total: Long) {
    var total by mutableLongStateOf(total)
    var done by mutableLongStateOf(0L)
    var status by mutableStateOf("active")   // active, done, failed
    var message by mutableStateOf("")
}

data class SharedFile(val id: String, val uri: String, val name: String, val size: Long)

class ApprovalRequest(val name: String, val ip: String, val future: CompletableFuture<Boolean>)

/**
 * Everything the app does lives here (not in an Activity), so downloads, uploads, sharing and the
 * connection keep working while the app is minimized. KeepAliveService keeps the process alive.
 */
class Core(app: Application) {
    val ctx: Context = app.applicationContext
    val prefs = Prefs(ctx)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val main = Handler(Looper.getMainLooper())
    private val host = Host(this, prefs)

    // ---- screen state ----------------------------------------------------------------
    var tab by mutableIntStateOf(0)
    var hostInput by mutableStateOf(prefs.hostText)
    var codeInput by mutableStateOf("")
    var token by mutableStateOf(prefs.token)
    var pcName by mutableStateOf(prefs.pcName)
    var message by mutableStateOf("")
    var busy by mutableStateOf(false)
    var online by mutableStateOf(true)
    var theme by mutableStateOf(prefs.theme)
    var deviceName by mutableStateOf(prefs.deviceName)

    var files by mutableStateOf<List<RemoteFile>>(emptyList())
    var filesLoading by mutableStateOf(false)
    var filesMessage by mutableStateOf("")
    val transfers = mutableStateListOf<TransferItem>()
    val peers = mutableStateListOf<Peer>()

    // sharing (this phone acts like the PC app)
    var sharing by mutableStateOf(false)
    var pairingCode by mutableStateOf(newCode())
    var sharedFiles by mutableStateOf<List<SharedFile>>(emptyList())
    var sharingMessage by mutableStateOf("")
    var pairedDevices by mutableStateOf<List<Pair<String, String>>>(emptyList())
    var pending by mutableStateOf<ApprovalRequest?>(null)
    var lastPeerName by mutableStateOf("")
    var lastPeerSeen by mutableLongStateOf(0L)
    var ips by mutableStateOf<List<String>>(emptyList())

    val connected: Boolean get() = token.isNotEmpty()

    @Volatile private var uiVisible = false
    private var heartbeat: Job? = null
    private var pruneJob: Job? = null

    private val discovery = Discovery(
        ctx,
        { prefs.deviceId },
        { prefs.deviceName },
        { sharing },
        { uiVisible },
        { p -> main.post { upsertPeer(p) } }
    )

    init {
        loadShared()
        refreshPaired()
    }

    // ---- app lifecycle ------------------------------------------------------------------
    fun onAppStart() {
        if (connected) {
            if (tab == 0) tab = 1
            startHeartbeat()
            refreshService()
        }
    }

    fun setUiVisible(v: Boolean) {
        uiVisible = v
        updateDiscovery()
    }

    // ---- discovery ------------------------------------------------------------------------
    private fun updateDiscovery() {
        if (uiVisible || sharing) {
            discovery.start()
            if (pruneJob?.isActive != true) {
                pruneJob = scope.launch {
                    while (true) {
                        delay(3000)
                        val now = SystemClock.elapsedRealtime()
                        peers.removeAll { now - it.seen > 12_000 }
                    }
                }
            }
        } else {
            discovery.stop()
            pruneJob?.cancel()
            pruneJob = null
            peers.clear()
        }
    }

    private fun upsertPeer(p: Peer) {
        val now = SystemClock.elapsedRealtime()
        val i = peers.indexOfFirst { it.id == p.id }
        if (i >= 0) peers[i] = p else peers.add(p)
        peers.removeAll { now - it.seen > 12_000 }
    }

    // ---- helpers ----------------------------------------------------------------------------
    private fun newCode(): String = String.format(Locale.US, "%06d", SecureRandom().nextInt(1_000_000))

    private fun parseHost(raw: String): Pair<String, Int> {
        var s = raw.trim().removePrefix("http://").trimEnd('/')
        var port = DEFAULT_PORT
        val idx = s.lastIndexOf(':')
        if (idx > 0) {
            val p = s.substring(idx + 1).toIntOrNull()
            if (p != null) {
                port = p
                s = s.substring(0, idx)
            }
        }
        return Pair(s, port)
    }

    private fun conn(): Conn {
        val (h, p) = parseHost(prefs.hostText)
        return Conn(h, p, token)
    }

    private fun friendly(e: Exception): String = when (e) {
        is ApiException -> when (e.error) {
            "wrong_code" -> "That code is wrong. Check the 6-digit code on the other device."
            "code_required" -> "Enter the 6-digit code shown on the other device."
            "denied" -> "The request was declined on the other device."
            "busy" -> "The other device is busy with another request. Try again."
            "too_many_attempts" -> "Too many wrong codes. Wait ${e.retryAfter} seconds and try again."
            "unauthorized" -> "Pairing expired. Please connect again."
            "not_our_app" -> "That address isn't running Arziki Files Share."
            "not_found" -> "The other device can't find that file any more. Refresh the list."
            else -> "The other device replied with an error (${e.error})."
        }
        is SocketTimeoutException -> "The other device took too long to answer."
        is IOException -> "Can't reach the other device. Make sure both are on the same WiFi or hotspot, and the app is open there."
        else -> e.message ?: "Something went wrong."
    }

    // ---- connect (client side) ------------------------------------------------------------
    fun connect() {
        val (h, p) = parseHost(hostInput)
        if (h.isBlank()) {
            message = "Enter an address first, or pick a nearby device."
            return
        }
        connectTo(listOf(h), p, codeInput.trim())
    }

    fun connectPeer(p: Peer) {
        hostInput = if (p.port == DEFAULT_PORT) p.ip else "${p.ip}:${p.port}"
        connectTo(listOf(p.ip), p.port, codeInput.trim())
    }

    /** Text read from the QR code shown by the PC (or another phone). */
    fun onQrScanned(raw: String) {
        tab = 0
        try {
            val j = JSONObject(raw)
            if (j.optString("app") != EXPECTED_APP) {
                message = "That QR code isn't from Arziki Files Share."
                return
            }
            val arr = j.optJSONArray("ips")
            val hosts = ArrayList<String>()
            if (arr != null) {
                for (i in 0 until arr.length()) hosts.add(arr.getString(i))
            }
            if (hosts.isEmpty()) {
                message = "That QR code has no address in it."
                return
            }
            connectTo(hosts, j.optInt("port", DEFAULT_PORT), j.optString("code", ""))
        } catch (e: Exception) {
            message = "Couldn't read that QR code."
        }
    }

    private fun connectTo(hosts: List<String>, port: Int, code: String) {
        if (busy) return
        busy = true
        message = if (code.isBlank()) "Waiting for approval on the other device…" else "Connecting…"
        scope.launch {
            try {
                var chosen: String? = null
                var lastErr: Exception? = null
                for (h in hosts) {
                    try {
                        Api.info(Conn(h, port), quick = hosts.size > 1)
                        chosen = h
                        break
                    } catch (e: Exception) {
                        lastErr = e
                    }
                }
                val target = chosen ?: throw (lastErr ?: IOException("No address"))
                val res = Api.pair(Conn(target, port), prefs.deviceId, prefs.deviceName, code)
                val text = if (port == DEFAULT_PORT) target else "$target:$port"
                prefs.hostText = text
                prefs.token = res.token
                prefs.pcName = res.pcName
                hostInput = text
                token = res.token
                pcName = res.pcName
                codeInput = ""
                message = ""
                online = true
                tab = 1
                startHeartbeat()
                refreshFiles()
                refreshService()
            } catch (e: Exception) {
                message = friendly(e)
            }
            busy = false
        }
    }

    fun disconnect() {
        dropPairing()
        message = ""
    }

    private fun dropPairing() {
        heartbeat?.cancel()
        heartbeat = null
        token = ""
        prefs.token = ""
        files = emptyList()
        online = true
        tab = 0
        refreshService()
    }

    /** While connected, ask the other device for its file list every 5 seconds (keeps it showing "connected"). */
    private fun startHeartbeat() {
        heartbeat?.cancel()
        heartbeat = scope.launch {
            while (connected) {
                try {
                    val list = Api.listFiles(conn())
                    online = true
                    if (list != files) files = list
                } catch (e: ApiException) {
                    if (e.code == 401) {
                        dropPairing()
                        message = friendly(e)
                        break
                    }
                    online = false
                } catch (e: Exception) {
                    online = false
                }
                delay(5000)
            }
        }
    }

    // ---- settings ----------------------------------------------------------------------------
    fun setThemeMode(mode: String) {
        theme = mode
        prefs.theme = mode
    }

    fun saveDeviceName(name: String) {
        val n = name.trim()
        if (n.isNotEmpty()) {
            deviceName = n
            prefs.deviceName = n
        }
    }

    // ---- receive (other device -> this phone) --------------------------------------------------------
    fun refreshFiles() {
        if (!connected) return
        scope.launch {
            filesLoading = true
            filesMessage = ""
            try {
                files = Api.listFiles(conn())
                online = true
            } catch (e: ApiException) {
                if (e.code == 401) {
                    dropPairing()
                    message = friendly(e)
                } else {
                    filesMessage = friendly(e)
                }
            } catch (e: Exception) {
                filesMessage = friendly(e)
            }
            filesLoading = false
        }
    }

    fun download(f: RemoteFile) {
        tab = 4
        scope.launch { runDownload(f) }
    }

    fun downloadAll() {
        if (files.isEmpty()) return
        val list = files
        tab = 4
        scope.launch { for (f in list) runDownload(f) }
    }

    private suspend fun runDownload(f: RemoteFile) {
        val item = TransferItem(f.name, false, f.size)
        transfers.add(0, item)
        refreshService()
        try {
            Api.download(ctx, conn(), f) { item.done = it }
            item.done = item.total
            item.status = "done"
            item.message = "Saved in Downloads/ArzikiFiles"
        } catch (e: Exception) {
            markFailed(item, e)
        }
        refreshService()
    }

    // ---- send (this phone -> other device) --------------------------------------------------------------
    fun sendUris(uris: List<Uri>) {
        if (!connected) {
            message = "Connect to another device first."
            tab = 0
            return
        }
        tab = 4
        scope.launch {
            for (u in uris) {
                val meta = Api.queryMeta(ctx, u)
                val item = TransferItem(meta.name, true, if (meta.size > 0) meta.size else 0L)
                transfers.add(0, item)
                refreshService()
                try {
                    val saved = Api.upload(ctx, conn(), u, meta, { item.total = it }, { item.done = it })
                    item.done = item.total
                    item.status = "done"
                    item.message = "Saved there as $saved"
                } catch (e: Exception) {
                    markFailed(item, e)
                }
            }
            refreshService()
        }
    }

    private fun markFailed(item: TransferItem, e: Exception) {
        item.status = "failed"
        item.message = friendly(e)
        if (e is ApiException && e.code == 401) {
            dropPairing()
            message = friendly(e)
        }
    }

    fun clearHistory() {
        transfers.removeAll { it.status != "active" }
    }

    // ---- sharing (this phone acts like the PC app) -----------------------------------------------------------
    fun startSharing() {
        val err = host.start()
        if (err != null) {
            sharingMessage = err
            return
        }
        sharingMessage = ""
        pairingCode = newCode()
        ips = Net.localIps()
        sharing = true
        updateDiscovery()
        refreshService()
    }

    fun stopSharing() {
        host.stop()
        sharing = false
        updateDiscovery()
        refreshService()
    }

    fun newPairingCode() {
        pairingCode = newCode()
    }

    fun addShared(uris: List<Uri>) {
        val list = ArrayList(sharedFiles)
        for (u in uris) {
            try {
                ctx.contentResolver.takePersistableUriPermission(u, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            } catch (e: Exception) {
                // some providers don't allow it
            }
            val text = u.toString()
            if (list.any { it.uri == text }) continue
            val meta = Api.queryMeta(ctx, u)
            list.add(SharedFile(UUID.randomUUID().toString().replace("-", "").take(12), text, meta.name, if (meta.size >= 0) meta.size else 0L))
        }
        sharedFiles = list
        saveShared()
    }

    fun removeShared(id: String) {
        sharedFiles = sharedFiles.filter { it.id != id }
        saveShared()
    }

    private fun loadShared() {
        try {
            val arr = JSONArray(prefs.sharedJson)
            val list = ArrayList<SharedFile>()
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                list.add(SharedFile(o.getString("id"), o.getString("uri"), o.getString("name"), o.optLong("size", 0L)))
            }
            sharedFiles = list
        } catch (e: Exception) {
            sharedFiles = emptyList()
        }
    }

    private fun saveShared() {
        val arr = JSONArray()
        for (f in sharedFiles) {
            arr.put(JSONObject().put("id", f.id).put("uri", f.uri).put("name", f.name).put("size", f.size))
        }
        prefs.sharedJson = arr.toString()
    }

    private fun refreshPaired() {
        pairedDevices = host.pairedList()
    }

    fun forgetDevice(id: String) {
        host.forget(id)
        refreshPaired()
    }

    // ---- callbacks used by the phone's server (run on server threads) -----------------------------------------
    fun onPairedChanged() {
        main.post { refreshPaired() }
    }

    fun onPeerSeen(name: String) {
        main.post {
            lastPeerName = name
            lastPeerSeen = SystemClock.elapsedRealtime()
        }
    }

    fun newServerTransfer(name: String, sending: Boolean, total: Long): TransferItem {
        val item = TransferItem(name, sending, total)
        main.post {
            transfers.add(0, item)
            refreshService()
        }
        return item
    }

    fun finishServerTransfer(item: TransferItem, ok: Boolean, msg: String) {
        main.post {
            item.status = if (ok) "done" else "failed"
            item.message = msg
            if (ok) item.done = item.total
            refreshService()
        }
    }

    /** 1 = allowed, 0 = denied/timed out, -1 = another request is already waiting. */
    fun requestApproval(name: String, ip: String): Int {
        val future = CompletableFuture<Boolean>()
        val req = ApprovalRequest(name, ip, future)
        var busyFlag = false
        val latch = CountDownLatch(1)
        main.post {
            if (pending != null) busyFlag = true else pending = req
            latch.countDown()
        }
        latch.await(2, TimeUnit.SECONDS)
        if (busyFlag) return -1
        notifyApproval(name)
        val allowed = try {
            future.get(30, TimeUnit.SECONDS)
        } catch (e: Exception) {
            false
        }
        main.post { if (pending === req) pending = null }
        return if (allowed) 1 else 0
    }

    fun respondApproval(allow: Boolean) {
        val p = pending
        pending = null
        p?.future?.complete(allow)
    }

    private fun notifyApproval(name: String) {
        try {
            val nm = ctx.getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(
                NotificationChannel("approve", "Connection requests", NotificationManager.IMPORTANCE_HIGH)
            )
            val open = Intent(ctx, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_NEW_TASK)
            val pi = PendingIntent.getActivity(ctx, 1, open, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            val n = Notification.Builder(ctx, "approve")
                .setSmallIcon(R.drawable.ic_stat)
                .setContentTitle("Connection request")
                .setContentText("$name wants to connect. Tap to allow or deny.")
                .setContentIntent(pi)
                .setAutoCancel(true)
                .build()
            nm.notify(2, n)
        } catch (e: Exception) {
            // notifications may be turned off
        }
    }

    // ---- background service ------------------------------------------------------------------------------------
    fun hasActiveTransfers(): Boolean = transfers.any { it.status == "active" }

    fun statusText(): String {
        val parts = ArrayList<String>()
        if (sharing) parts.add("Sharing on " + (Net.localIps().firstOrNull() ?: "this network"))
        if (connected) parts.add(if (online) "Connected to $pcName" else "Waiting for $pcName")
        val active = transfers.count { it.status == "active" }
        if (active > 0) parts.add("$active transfer(s) running")
        return if (parts.isEmpty()) "Arziki Files Share" else parts.joinToString(" • ")
    }

    /** Starts, updates or stops the foreground service depending on what is going on. */
    fun refreshService() {
        val need = sharing || connected || hasActiveTransfers()
        val intent = Intent(ctx, KeepAliveService::class.java)
        try {
            if (need) ContextCompat.startForegroundService(ctx, intent) else ctx.stopService(intent)
        } catch (e: Exception) {
            // Android can refuse to start a service while the app is in the background
        }
    }

    /** "Stop" button in the notification. */
    fun shutdown() {
        stopSharing()
        disconnect()
    }
}
