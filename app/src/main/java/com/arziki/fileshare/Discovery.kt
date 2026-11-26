package com.arziki.fileshare

import android.content.Context
import android.net.wifi.WifiManager
import android.os.SystemClock
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketAddress
import java.net.SocketTimeoutException

const val DISCOVERY_PORT = 48501

data class Peer(val id: String, val name: String, val ip: String, val port: Int, val seen: Long)

/**
 * Finds other Arziki Files Share devices (PC or phone) on the same WiFi / hotspot.
 * Same messages as the PC app (see PROTOCOL.md): "discover" requests and "announce" replies.
 */
class Discovery(
    private val ctx: Context,
    private val ownId: () -> String,
    private val ownName: () -> String,
    private val isSharing: () -> Boolean,
    private val wantProbe: () -> Boolean,
    private val onPeer: (Peer) -> Unit
) {
    @Volatile private var running = false
    @Volatile private var generation = 0
    private var socket: DatagramSocket? = null
    private var lock: WifiManager.MulticastLock? = null

    @Synchronized
    fun start() {
        if (running) return
        running = true
        generation++
        val gen = generation
        try {
            val wifi = ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            val l = wifi.createMulticastLock("arziki-discovery")
            l.setReferenceCounted(false)
            l.acquire()
            lock = l
        } catch (e: Exception) {
            // not fatal
        }
        val s: DatagramSocket = try {
            val sock = DatagramSocket(null as SocketAddress?)
            sock.reuseAddress = true
            sock.setBroadcast(true)
            sock.soTimeout = 1000
            sock.bind(InetSocketAddress(DISCOVERY_PORT))
            sock
        } catch (e: Exception) {
            running = false
            releaseLock()
            return
        }
        socket = s
        Thread({ listen(s, gen) }, "arziki-disc-listen").start()
        Thread({ sendLoop(s, gen) }, "arziki-disc-send").start()
    }

    @Synchronized
    fun stop() {
        if (!running) return
        running = false
        generation++
        try { socket?.close() } catch (e: Exception) { }
        socket = null
        releaseLock()
    }

    private fun releaseLock() {
        try { lock?.release() } catch (e: Exception) { }
        lock = null
    }

    private fun announcePayload(): ByteArray =
        JSONObject()
            .put("app", EXPECTED_APP)
            .put("type", "announce")
            .put("protocol", 1)
            .put("name", ownName())
            .put("id", ownId())
            .put("port", DEFAULT_PORT)
            .toString()
            .toByteArray(Charsets.UTF_8)

    private fun listen(s: DatagramSocket, gen: Int) {
        val buf = ByteArray(2048)
        while (running && gen == generation) {
            try {
                val pkt = DatagramPacket(buf, buf.size)
                s.receive(pkt)
                val text = String(pkt.data, 0, pkt.length, Charsets.UTF_8)
                val j = JSONObject(text)
                if (j.optString("app") != EXPECTED_APP) continue
                val type = j.optString("type")
                if (type == "announce") {
                    val id = j.optString("id")
                    if (id.isNotEmpty() && id != ownId()) {
                        val ip = pkt.address?.hostAddress ?: continue
                        onPeer(Peer(id, j.optString("name", "Device"), ip, j.optInt("port", DEFAULT_PORT), SystemClock.elapsedRealtime()))
                    }
                } else if (type == "discover" && isSharing()) {
                    val data = announcePayload()
                    s.send(DatagramPacket(data, data.size, pkt.address, pkt.port))
                }
            } catch (e: SocketTimeoutException) {
                // just loop
            } catch (e: Exception) {
                if (!running || gen != generation) break
            }
        }
    }

    private fun sendLoop(s: DatagramSocket, gen: Int) {
        val discover = JSONObject().put("app", EXPECTED_APP).put("type", "discover").toString().toByteArray(Charsets.UTF_8)
        while (running && gen == generation) {
            try {
                val targets = Net.broadcastAddresses()
                if (isSharing()) {
                    val data = announcePayload()
                    for (t in targets) trySend(s, data, t)
                }
                if (wantProbe()) {
                    for (t in targets) trySend(s, discover, t)
                }
            } catch (e: Exception) {
                // ignore
            }
            try {
                Thread.sleep(3000)
            } catch (e: InterruptedException) {
                break
            }
        }
    }

    private fun trySend(s: DatagramSocket, data: ByteArray, to: InetAddress) {
        try {
            s.send(DatagramPacket(data, data.size, to, DISCOVERY_PORT))
        } catch (e: Exception) {
            // some interfaces refuse broadcasts
        }
    }
}
