package com.gentai.monitor

import android.content.Context
import android.net.Uri
import android.util.Log
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * The phone-side serve.js. Two kinds of visitors:
 *   * the app's own WebView, on 127.0.0.1     -> role "app": full control through the JavaScript bridge
 *   * viewers coming in over Tailscale        -> role "remote": read-only, password required
 *
 *   GET  /             -> index.html (bundled from ../index.html at build time)
 *   GET  /api/session  -> { role: "app" | "remote", host: "phone" }
 *   GET  /api/config   -> config minus secrets (app only)
 *   POST /api/config   -> merge JSON body into config (app only; phone-only keys are ignored)
 *   GET  /api/stream   -> Server-Sent Events: snapshot + live readings
 *   GET  /api/history?from=ms&to=ms -> 30-minute summaries
 *
 * With no remote password the server listens on 127.0.0.1 only. With one, it listens on every interface
 * but answers only Tailscale addresses (100.64.0.0/10, fd7a:115c:a1e0::/48), plus private LAN addresses
 * if "allowLan" is on. A phone on mobile data can have a public IPv6 address, so this filter matters.
 */
class WebServer(private val ctx: Context, private val log: (String) -> Unit) {
    companion object {
        const val PORT = 8766
        private const val TAG = "GentaiMonitor"
        private val FORWARD_HEADERS = listOf(
            "x-forwarded-for", "x-forwarded-host", "x-real-ip", "forwarded", "cf-connecting-ip", "true-client-ip", "tailscale-user-login",
        )
        private const val MAX_BODY = 256 * 1024
    }

    @Volatile private var server: ServerSocket? = null
    private val pool = Executors.newCachedThreadPool()
    private val failures = ConcurrentHashMap<String, Pair<Int, Long>>()   // ip -> (failed attempts, locked until)
    @Volatile private var page: ByteArray? = null

    var remoteEnabled = false
        private set

    private fun fail(msg: String, e: Throwable? = null) {
        Status.serverError = msg
        Log.e(TAG, msg, e)
        log(msg)
    }

    @Synchronized
    fun start() {
        stop()
        // Load the page up front: if the build didn't pack it, say so instead of failing every request silently.
        page = try {
            ctx.assets.open("index.html").use { it.readBytes() }
        } catch (e: IOException) {
            fail("index.html is missing from the app. The build should copy ../index.html into the APK; " +
                "check that the android-app folder is still inside Gentai-Dashboard and rebuild.", e)
            null
        }
        remoteEnabled = MonitorApp.config.string("remotePassword") != null
        val ss = ServerSocket()
        ss.reuseAddress = true
        try {
            // Not InetAddress.getLoopbackAddress(): on Android that is ::1 (IPv6), which refuses the WebView's
            // connections to 127.0.0.1. With remote viewing on, the wildcard address accepts both.
            ss.bind(if (remoteEnabled) InetSocketAddress(PORT) else InetSocketAddress(InetAddress.getByName("127.0.0.1"), PORT))
        } catch (e: IOException) {
            ss.close()
            fail("Web server could not start on port $PORT: ${e.message}", e)
            return
        }
        server = ss
        Status.serverRunning = true
        if (page != null) Status.serverError = null
        Log.i(TAG, "Web server listening on port $PORT (remote=$remoteEnabled)")
        log(if (remoteEnabled) "Web server on port $PORT (remote viewing on, Tailscale${if (MonitorApp.config.bool("allowLan", false)) " + local Wi-Fi" else ""})"
            else "Web server on 127.0.0.1:$PORT (remote viewing off: no password set)")
        thread(name = "http-accept", isDaemon = true) {
            while (!ss.isClosed) {
                val s = try {
                    ss.accept()
                } catch (_: IOException) {
                    break
                }
                pool.execute { handle(s) }
            }
        }
    }

    @Synchronized
    fun stop() {
        try {
            server?.close()
        } catch (_: IOException) {
        }
        server = null
        Status.serverRunning = false
    }

    private class Request(val method: String, val path: String, val query: String?, val headers: Map<String, String>, val body: ByteArray)

    private fun handle(sock: Socket) {
        sock.use {
            try {
                sock.soTimeout = 15_000
                val input = BufferedInputStream(sock.getInputStream())
                val out = BufferedOutputStream(sock.getOutputStream())
                val req = readRequest(input) ?: return
                route(sock, req, out)
            } catch (_: IOException) {
                // client went away
            } catch (e: Exception) {
                Log.e(TAG, "Web server error", e)
                log("Web server error: ${e.message}")
            }
        }
    }

    private fun route(sock: Socket, req: Request, out: OutputStream) {
        val local = isLocal(sock, req)
        if (!local) {
            val peer = sock.inetAddress
            val allowed = Net.isTailscale(peer) || (MonitorApp.config.bool("allowLan", false) && Net.isPrivate(peer))
            if (!allowed) {
                return text(out, 403, "This dashboard only accepts viewers through Tailscale. (Local Wi-Fi viewers can be allowed in the app's settings.)")
            }
            if (!checkRemoteAuth(peer.hostAddress ?: "?", req, out)) return
        }
        when (req.path) {
            "/api/session" -> json(out, 200, JSONObject().put("role", if (local) "app" else "remote").put("host", "phone"))

            "/api/config" -> {
                if (!local) return json(out, 403, JSONObject().put("error", "only available on the phone"))
                when (req.method) {
                    "GET" -> json(out, 200, MonitorApp.config.publicJson())
                    "POST" -> try {
                        json(out, 200, MonitorApp.config.merge(JSONObject(String(req.body, Charsets.UTF_8)), fromPage = true))
                    } catch (e: Exception) {
                        json(out, 400, JSONObject().put("error", e.message))
                    }
                    else -> send(out, 405, "text/plain", ByteArray(0), mapOf("Allow" to "GET, POST"))
                }
            }

            "/api/history" -> {   // read-only, so remote viewers may use it too
                val q = Uri.parse("http://x/?" + (req.query ?: ""))
                val from = q.getQueryParameter("from")?.toDoubleOrNull()?.toLong() ?: 0L
                val to = q.getQueryParameter("to")?.toDoubleOrNull()?.toLong() ?: (System.currentTimeMillis() + History.BUCKET_MS)
                try {
                    json(out, 200, MonitorApp.history.query(from, to))
                } catch (e: Exception) {
                    json(out, 500, JSONObject().put("error", e.message))
                }
            }

            "/api/stream" -> stream(sock, out, local)

            "/", "/index.html" -> page?.let { send(out, 200, "text/html; charset=utf-8", it) }
                ?: text(out, 500, Status.serverError ?: "index.html is missing from the app.")

            else -> text(out, 404, "Not found")
        }
    }

    private fun stream(sock: Socket, out: OutputStream, local: Boolean) {
        val (client, snapshot) = Live.subscribe(local)
        try {
            sock.soTimeout = 0
            out.write(
                ("HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nCache-Control: no-cache, no-transform\r\n" +
                    "Connection: keep-alive\r\nX-Accel-Buffering: no\r\n\r\n").toByteArray(Charsets.ISO_8859_1),
            )
            out.write("retry: 3000\n\nevent: snapshot\ndata: $snapshot\n\n".toByteArray(Charsets.UTF_8))
            out.flush()
            while (!client.dead) {
                val msg = client.queue.poll(20, TimeUnit.SECONDS) ?: ": keep-alive\n\n"
                out.write(msg.toByteArray(Charsets.UTF_8))
                out.flush()
            }
        } catch (_: IOException) {
        } finally {
            client.dead = true
            Live.unsubscribe(client)
        }
    }

    /* ---------- who is asking? ---------- */

    private fun isLocal(sock: Socket, req: Request): Boolean {
        val loopback = sock.inetAddress.isLoopbackAddress
        val forwarded = FORWARD_HEADERS.any { req.headers.containsKey(it) }
        val host = (req.headers["host"] ?: "").replace(Regex(":\\d+$"), "").lowercase()
        return loopback && !forwarded && (host == "localhost" || host == "127.0.0.1" || host == "[::1]")
    }

    /* ---------- remote password (HTTP Basic auth, any user name) ---------- */

    private fun checkRemoteAuth(ip: String, req: Request, out: OutputStream): Boolean {
        val pw = MonitorApp.config.string("remotePassword")
        if (pw == null) {
            text(out, 403, "Remote access is turned off. In the Gentai Monitor app on the phone, open Settings and set a remote password.")
            return false
        }
        val now = System.currentTimeMillis()
        val f = failures[ip]
        if (f != null && f.first >= 10 && f.second > now) {
            send(out, 429, "text/plain", "Too many attempts, try again later.".toByteArray(), mapOf("Retry-After" to "900"))
            return false
        }
        val m = Regex("^Basic (.+)$").find(req.headers["authorization"] ?: "")
        val given = m?.let {
            try {
                String(Base64.getDecoder().decode(it.groupValues[1].trim()), Charsets.UTF_8).replace(Regex("^[^:]*:"), "")
            } catch (_: IllegalArgumentException) {
                ""
            }
        }
        if (given != null) {
            val sha = MessageDigest.getInstance("SHA-256")
            val a = sha.digest(given.toByteArray(Charsets.UTF_8))
            val b = MessageDigest.getInstance("SHA-256").digest(pw.toByteArray(Charsets.UTF_8))
            if (MessageDigest.isEqual(a, b)) {
                failures.remove(ip)
                return true
            }
            val n = (if (f != null && f.second > now) f.first else 0) + 1
            failures[ip] = n to now + 15 * 60 * 1000L
        }
        send(out, 401, "text/plain", "Password required.".toByteArray(),
            mapOf("WWW-Authenticate" to "Basic realm=\"Gentai dashboard\", charset=\"UTF-8\""))
        return false
    }

    /* ---------- HTTP plumbing ---------- */

    private fun readLine(input: InputStream, budget: IntArray): String? {
        val buf = ByteArrayOutputStream()
        while (true) {
            val c = input.read()
            if (c == -1) return if (buf.size() == 0) null else buf.toString("ISO-8859-1")
            if (--budget[0] < 0) throw IOException("headers too large")
            if (c == '\n'.code) break
            if (c != '\r'.code) buf.write(c)
        }
        return buf.toString("ISO-8859-1")
    }

    private fun readRequest(input: InputStream): Request? {
        val budget = intArrayOf(16 * 1024)
        val first = readLine(input, budget) ?: return null
        val parts = first.split(" ")
        if (parts.size < 2) return null
        val headers = HashMap<String, String>()
        while (true) {
            val line = readLine(input, budget) ?: break
            if (line.isEmpty()) break
            val i = line.indexOf(':')
            if (i > 0) headers[line.substring(0, i).trim().lowercase()] = line.substring(i + 1).trim()
        }
        val len = headers["content-length"]?.toIntOrNull() ?: 0
        if (len > MAX_BODY) throw IOException("body too large")
        val body = ByteArray(maxOf(0, len))
        var read = 0
        while (read < body.size) {
            val n = input.read(body, read, body.size - read)
            if (n < 0) break
            read += n
        }
        val target = parts[1]
        val q = target.indexOf('?')
        return Request(
            parts[0].uppercase(),
            if (q >= 0) target.substring(0, q) else target,
            if (q >= 0) target.substring(q + 1) else null,
            headers,
            body,
        )
    }

    private fun json(out: OutputStream, code: Int, obj: JSONObject) =
        send(out, code, "application/json; charset=utf-8", obj.toString().toByteArray(Charsets.UTF_8))

    private fun text(out: OutputStream, code: Int, msg: String) =
        send(out, code, "text/plain; charset=utf-8", msg.toByteArray(Charsets.UTF_8))

    private fun send(out: OutputStream, code: Int, type: String, body: ByteArray, extra: Map<String, String> = emptyMap()) {
        val reason = when (code) {
            200 -> "OK"; 400 -> "Bad Request"; 401 -> "Unauthorized"; 403 -> "Forbidden"; 404 -> "Not Found"
            405 -> "Method Not Allowed"; 429 -> "Too Many Requests"; else -> "Error"
        }
        val sb = StringBuilder("HTTP/1.1 $code $reason\r\n")
            .append("Content-Type: $type\r\n")
            .append("Content-Length: ${body.size}\r\n")
            .append("Cache-Control: no-store\r\n")
            .append("Connection: close\r\n")
        extra.forEach { (k, v) -> sb.append("$k: $v\r\n") }
        sb.append("\r\n")
        out.write(sb.toString().toByteArray(Charsets.ISO_8859_1))
        out.write(body)
        out.flush()
    }
}
