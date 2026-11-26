package com.arziki.fileshare

import android.content.ContentValues
import android.net.Uri
import android.os.Environment
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.Executors

/**
 * Small HTTP server that lets a phone act like the Windows app (same protocol, see PROTOCOL.md),
 * so another phone or PC can pair with it, download its shared files and upload files to it.
 */
class Host(private val core: Core, private val prefs: Prefs) {

    private class Req(
        val method: String,
        val path: String,
        val query: Map<String, String>,
        val headers: Map<String, String>
    )

    private class Fail(var count: Int = 0, var lockedUntil: Long = 0L)

    private val pool = Executors.newCachedThreadPool()
    @Volatile private var server: ServerSocket? = null
    private val lock = Any()
    private val fails = HashMap<String, Fail>()

    // ---- start / stop ----------------------------------------------------------
    fun start(): String? {
        if (server != null) return null
        return try {
            val s = ServerSocket()
            s.reuseAddress = true
            s.bind(InetSocketAddress(DEFAULT_PORT))
            server = s
            pool.execute { acceptLoop(s) }
            null
        } catch (e: Exception) {
            "Can't start sharing: port $DEFAULT_PORT is already in use."
        }
    }

    fun stop() {
        try { server?.close() } catch (e: Exception) { }
        server = null
    }

    private fun acceptLoop(s: ServerSocket) {
        while (true) {
            val c = try { s.accept() } catch (e: Exception) { break }
            pool.execute { handle(c) }
        }
    }

    // ---- paired devices -----------------------------------------------------------
    private fun sha(t: String): String =
        MessageDigest.getInstance("SHA-256").digest(t.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

    private fun loadPaired(): JSONObject = try { JSONObject(prefs.pairedJson) } catch (e: Exception) { JSONObject() }

    private fun addDevice(id: String, name: String): String {
        val raw = ByteArray(24)
        SecureRandom().nextBytes(raw)
        val token = Base64.encodeToString(raw, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)
        synchronized(lock) {
            val p = loadPaired()
            p.put(id, JSONObject().put("name", name).put("hash", sha(token)))
            prefs.pairedJson = p.toString()
        }
        core.onPairedChanged()
        return token
    }

    private fun verify(token: String): String? {
        if (token.isBlank()) return null
        val h = sha(token).toByteArray(Charsets.UTF_8)
        synchronized(lock) {
            val p = loadPaired()
            val keys = p.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val hash = p.optJSONObject(k)?.optString("hash", "") ?: ""
                if (MessageDigest.isEqual(hash.toByteArray(Charsets.UTF_8), h)) return k
            }
        }
        return null
    }

    fun pairedList(): List<Pair<String, String>> {
        val out = ArrayList<Pair<String, String>>()
        synchronized(lock) {
            val p = loadPaired()
            val keys = p.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                out.add(Pair(k, p.optJSONObject(k)?.optString("name", "Unknown") ?: "Unknown"))
            }
        }
        return out
    }

    fun forget(id: String) {
        synchronized(lock) {
            val p = loadPaired()
            p.remove(id)
            prefs.pairedJson = p.toString()
        }
    }

    private fun nameOf(id: String): String =
        synchronized(lock) { loadPaired().optJSONObject(id)?.optString("name", "Unknown") ?: "Unknown" }

    // ---- wrong-code lockout (5 wrong tries -> 60 s) ------------------------------------
    @Synchronized
    private fun lockRemaining(ip: String): Int {
        val f = fails[ip] ?: return 0
        val now = System.currentTimeMillis()
        return if (f.lockedUntil > now) ((f.lockedUntil - now) / 1000).toInt() + 1 else 0
    }

    @Synchronized
    private fun registerFail(ip: String) {
        val f = fails.getOrPut(ip) { Fail() }
        f.count++
        if (f.count >= 5) {
            f.lockedUntil = System.currentTimeMillis() + 60_000
            f.count = 0
        }
    }

    @Synchronized
    private fun clearFail(ip: String) {
        fails.remove(ip)
    }

    // ---- HTTP plumbing ----------------------------------------------------------------
    private fun handle(sock: Socket) {
        try {
            sock.soTimeout = 60_000
            val input = BufferedInputStream(sock.getInputStream(), 64 * 1024)
            val out = BufferedOutputStream(sock.getOutputStream(), 64 * 1024)
            val req = readRequest(input) ?: return
            route(req, input, out, sock.inetAddress?.hostAddress ?: "")
            out.flush()
        } catch (e: Exception) {
            // connection dropped or bad request
        } finally {
            try { sock.close() } catch (e: Exception) { }
        }
    }

    private fun readLine(input: InputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val b = input.read()
            if (b < 0) return if (sb.isEmpty()) null else sb.toString()
            if (b == '\n'.code) break
            if (b != '\r'.code) sb.append(b.toChar())
            if (sb.length > 8192) return null
        }
        return sb.toString()
    }

    private fun readRequest(input: InputStream): Req? {
        val first = readLine(input) ?: return null
        val parts = first.split(" ")
        if (parts.size < 2) return null
        val target = parts[1]
        val q = target.indexOf('?')
        val path = if (q >= 0) target.substring(0, q) else target
        val query = HashMap<String, String>()
        if (q >= 0) {
            for (kv in target.substring(q + 1).split("&")) {
                val i = kv.indexOf('=')
                if (i > 0) {
                    query[URLDecoder.decode(kv.substring(0, i), "UTF-8")] = URLDecoder.decode(kv.substring(i + 1), "UTF-8")
                }
            }
        }
        val headers = HashMap<String, String>()
        while (true) {
            val line = readLine(input) ?: return null
            if (line.isEmpty()) break
            val i = line.indexOf(':')
            if (i > 0) headers[line.substring(0, i).trim().lowercase()] = line.substring(i + 1).trim()
            if (headers.size > 100) return null
        }
        return Req(parts[0].uppercase(), path, query, headers)
    }

    private fun statusText(code: Int): String = when (code) {
        200 -> "OK"
        206 -> "Partial Content"
        400 -> "Bad Request"
        401 -> "Unauthorized"
        403 -> "Forbidden"
        404 -> "Not Found"
        411 -> "Length Required"
        413 -> "Payload Too Large"
        416 -> "Range Not Satisfiable"
        429 -> "Too Many Requests"
        else -> "Error"
    }

    private fun respond(
        out: OutputStream,
        code: Int,
        body: ByteArray,
        ctype: String = "application/json",
        extra: Map<String, String> = emptyMap()
    ) {
        val sb = StringBuilder()
        sb.append("HTTP/1.1 ").append(code).append(' ').append(statusText(code)).append("\r\n")
        sb.append("Content-Type: ").append(ctype).append("\r\n")
        sb.append("Content-Length: ").append(body.size).append("\r\n")
        sb.append("Connection: close\r\n")
        for ((k, v) in extra) sb.append(k).append(": ").append(v).append("\r\n")
        sb.append("\r\n")
        out.write(sb.toString().toByteArray(Charsets.ISO_8859_1))
        out.write(body)
        out.flush()
    }

    private fun json(out: OutputStream, code: Int, obj: JSONObject) {
        respond(out, code, obj.toString().toByteArray(Charsets.UTF_8))
    }

    private fun sendError(out: OutputStream, code: Int, err: String, retryAfter: Int = 0) {
        val o = JSONObject().put("error", err)
        if (retryAfter > 0) o.put("retry_after", retryAfter)
        json(out, code, o)
    }

    private fun readFully(input: InputStream, n: Int): ByteArray {
        val buf = ByteArray(n)
        var off = 0
        while (off < n) {
            val r = input.read(buf, off, n - off)
            if (r < 0) throw IOException("closed")
            off += r
        }
        return buf
    }

    private fun authenticate(req: Req, ip: String): String? {
        val auth = req.headers["authorization"] ?: ""
        val token = if (auth.lowercase().startsWith("bearer ")) auth.substring(7).trim() else (req.query["token"] ?: "")
        val id = verify(token) ?: return null
        core.onPeerSeen(nameOf(id))
        return id
    }

    // ---- routes -------------------------------------------------------------------------
    private fun route(req: Req, input: InputStream, out: OutputStream, ip: String) {
        when {
            req.method == "GET" && req.path == "/" ->
                respond(out, 200, "Arziki Files Share is running.".toByteArray(), "text/plain; charset=utf-8")
            req.method == "GET" && req.path == "/api/info" ->
                json(out, 200, JSONObject()
                    .put("app", EXPECTED_APP)
                    .put("protocol", 1)
                    .put("name", prefs.deviceName)
                    .put("id", prefs.deviceId)
                    .put("display_name", "Arziki Files Share")
                    .put("version", APP_VERSION))
            req.method == "POST" && req.path == "/api/pair" -> pair(req, input, out, ip)
            req.method == "GET" && req.path == "/api/files" -> listFiles(req, out, ip)
            req.method == "GET" && req.path.startsWith("/api/files/") -> download(req, out, ip)
            req.method == "POST" && req.path == "/api/upload" -> upload(req, input, out, ip)
            else -> sendError(out, 404, "not_found")
        }
    }

    private fun pair(req: Req, input: InputStream, out: OutputStream, ip: String) {
        val len = req.headers["content-length"]?.toIntOrNull() ?: -1
        if (len < 0 || len > 65536) return sendError(out, 413, "bad_body")
        val body = readFully(input, len)
        val j = try {
            JSONObject(String(body, Charsets.UTF_8))
        } catch (e: Exception) {
            return sendError(out, 400, "bad_json")
        }
        val wait = lockRemaining(ip)
        if (wait > 0) return sendError(out, 429, "too_many_attempts", wait)

        val name = j.optString("device_name", "").take(60).ifBlank { "Unknown device" }
        val deviceId = j.optString("device_id", "").take(64).ifBlank { UUID.randomUUID().toString().replace("-", "") }
        val code = j.optString("code", "").trim()

        if (code.isNotEmpty()) {
            val ok = MessageDigest.isEqual(code.toByteArray(Charsets.UTF_8), core.pairingCode.toByteArray(Charsets.UTF_8))
            if (ok) {
                clearFail(ip)
                val token = addDevice(deviceId, name)
                return json(out, 200, JSONObject().put("token", token).put("pc_name", prefs.deviceName))
            }
            registerFail(ip)
            return sendError(out, 403, "wrong_code")
        }

        // No code: ask the person holding this phone.
        when (core.requestApproval(name, ip)) {
            -1 -> sendError(out, 429, "busy")
            1 -> {
                val token = addDevice(deviceId, name)
                json(out, 200, JSONObject().put("token", token).put("pc_name", prefs.deviceName))
            }
            else -> sendError(out, 403, "denied")
        }
    }

    private fun listFiles(req: Req, out: OutputStream, ip: String) {
        authenticate(req, ip) ?: return sendError(out, 401, "unauthorized")
        val arr = JSONArray()
        for (f in core.sharedFiles) {
            arr.put(JSONObject().put("id", f.id).put("name", f.name).put("size", f.size))
        }
        json(out, 200, JSONObject().put("files", arr))
    }

    private fun download(req: Req, out: OutputStream, ip: String) {
        val devId = authenticate(req, ip) ?: return sendError(out, 401, "unauthorized")
        val id = req.path.removePrefix("/api/files/")
        val sf = core.sharedFiles.firstOrNull { it.id == id } ?: return sendError(out, 404, "not_found")
        val uri = Uri.parse(sf.uri)
        val meta = Api.queryMeta(core.ctx, uri)
        val size = if (meta.size >= 0) meta.size else sf.size

        var start = 0L
        var end = size - 1
        var status = 200
        var contentRange: String? = null
        val m = Regex("""bytes=(\d*)-(\d*)""").matchEntire((req.headers["range"] ?: "").trim())
        if (m != null && (m.groupValues[1].isNotEmpty() || m.groupValues[2].isNotEmpty())) {
            val first = m.groupValues[1]
            val last = m.groupValues[2]
            if (first.isEmpty()) {
                start = maxOf(0L, size - last.toLong())
            } else {
                start = first.toLong()
                if (last.isNotEmpty()) end = minOf(last.toLong(), size - 1)
            }
            if (start >= size || start > end) {
                return respond(out, 416, ByteArray(0), extra = mapOf("Content-Range" to "bytes */$size"))
            }
            status = 206
            contentRange = "bytes $start-$end/$size"
        }
        val total = if (size == 0L) 0L else end - start + 1

        val stream: InputStream = (try {
            core.ctx.contentResolver.openInputStream(uri)
        } catch (e: Exception) {
            null
        }) ?: return sendError(out, 404, "not_found")

        val sb = StringBuilder()
        sb.append("HTTP/1.1 ").append(status).append(' ').append(statusText(status)).append("\r\n")
        sb.append("Content-Type: application/octet-stream\r\n")
        sb.append("Content-Length: ").append(total).append("\r\n")
        sb.append("Accept-Ranges: bytes\r\n")
        sb.append("Connection: close\r\n")
        if (contentRange != null) sb.append("Content-Range: ").append(contentRange).append("\r\n")
        sb.append("\r\n")

        val item = core.newServerTransfer(sf.name, true, total)
        var sent = 0L
        var ok = false
        try {
            out.write(sb.toString().toByteArray(Charsets.ISO_8859_1))
            stream.use { i ->
                var toSkip = start
                while (toSkip > 0) {
                    val s = i.skip(toSkip)
                    if (s > 0) {
                        toSkip -= s
                    } else {
                        if (i.read() < 0) break
                        toSkip--
                    }
                }
                val buf = ByteArray(256 * 1024)
                var last = 0L
                while (sent < total) {
                    val n = i.read(buf, 0, minOf(buf.size.toLong(), total - sent).toInt())
                    if (n < 0) break
                    out.write(buf, 0, n)
                    sent += n
                    val now = SystemClock.elapsedRealtime()
                    if (now - last > 150) {
                        item.done = sent
                        last = now
                    }
                }
            }
            out.flush()
            ok = sent == total
        } catch (e: Exception) {
            ok = false
        }
        core.finishServerTransfer(item, ok, if (ok) "Sent to ${nameOf(devId)}" else "Sending was interrupted")
    }

    private fun safeName(n: String): String {
        var s = n.replace('\\', '/').substringAfterLast('/')
        s = s.replace(Regex("[<>:\"|?*\\u0000-\\u001f]"), "_").trim().trim('.')
        return if (s.isBlank()) "file" else s.take(200)
    }

    private fun upload(req: Req, input: InputStream, out: OutputStream, ip: String) {
        val devId = authenticate(req, ip) ?: return sendError(out, 401, "unauthorized")
        val name = safeName(req.query["name"] ?: req.headers["x-file-name"] ?: "")
        val length = req.headers["content-length"]?.toLongOrNull() ?: return sendError(out, 411, "content_length_required")
        if (length < 0) return sendError(out, 400, "bad_length")

        val resolver = core.ctx.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, name)
            put(MediaStore.Downloads.MIME_TYPE, "application/octet-stream")
            put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/ArzikiFiles")
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        val target = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: return sendError(out, 500, "cannot_save")

        val item = core.newServerTransfer(name, false, length)
        var ok = false
        try {
            val o = resolver.openOutputStream(target) ?: throw IOException("cannot write")
            o.use {
                var remaining = length
                val buf = ByteArray(256 * 1024)
                var last = 0L
                while (remaining > 0) {
                    val n = input.read(buf, 0, minOf(buf.size.toLong(), remaining).toInt())
                    if (n < 0) throw IOException("connection closed early")
                    it.write(buf, 0, n)
                    remaining -= n
                    val now = SystemClock.elapsedRealtime()
                    if (now - last > 150) {
                        item.done = length - remaining
                        last = now
                    }
                }
            }
            val done = ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }
            resolver.update(target, done, null, null)
            ok = true
        } catch (e: Exception) {
            ok = false
        } finally {
            if (!ok) {
                try { resolver.delete(target, null, null) } catch (e: Exception) { }
            }
        }
        if (ok) {
            val savedName: String? = try {
                resolver.query(target, arrayOf(MediaStore.MediaColumns.DISPLAY_NAME), null, null, null)?.use {
                    if (it.moveToFirst()) it.getString(0) else null
                }
            } catch (e: Exception) {
                null
            }
            val saved = savedName ?: name
            core.finishServerTransfer(item, true, "Received from ${nameOf(devId)} (saved as $saved)")
            json(out, 200, JSONObject().put("ok", true).put("saved_as", saved))
        } else {
            core.finishServerTransfer(item, false, "Receiving failed")
        }
    }
}
