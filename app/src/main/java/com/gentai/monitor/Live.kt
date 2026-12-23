package com.gentai.monitor

import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.LinkedBlockingQueue

/**
 * Live data relay: the phone-side equivalent of serve.js's `live` object and `/api/data` handler.
 * The Bluetooth service posts messages here ({ data, point, device, conn, interval, notice, hb }); every
 * open /api/stream gets them as Server-Sent Events, exactly the format the page's viewer code expects.
 */
object Live {
    private const val MAX_HISTORY = 1800
    private const val MAX_LOG = 300

    private val data = JSONObject()
    private val points = ArrayDeque<JSONObject>()
    private var device: Any = JSONObject.NULL
    private var conn: Any = JSONObject.NULL
    private var notice = ""
    private var at = 0L        // last message of any kind (heartbeat included)
    private var dataAt = 0L    // last battery reading
    private val logLines = ArrayDeque<String>()
    private val clients = CopyOnWriteArraySet<SseClient>()
    private val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.getDefault())

    @Synchronized
    fun post(msg: JSONObject) {
        val now = System.currentTimeMillis()
        at = now
        msg.optJSONObject("data")?.let { d -> d.keys().forEach { k -> data.put(k, d.get(k)) } }
        if (msg.has("device")) device = msg.get("device")
        msg.optJSONObject("conn")?.let { conn = it }
        if (msg.has("notice")) notice = msg.optString("notice")
        msg.optJSONObject("point")?.let { p ->
            dataAt = now
            points.addLast(p)
            if (points.size > MAX_HISTORY) points.removeFirst()
            MonitorApp.history.record(p, msg.optJSONObject("data"))
        }
        msg.put("at", now)
        broadcast("update", msg.toString(), localOnly = false)
    }

    /** Bluetooth log line; only the phone's own window shows the log, so remote viewers never get it. */
    fun log(line: String) {
        val s = synchronized(this) {
            val s = "[${timeFmt.format(Date())}] $line"
            logLines.addFirst(s)
            while (logLines.size > MAX_LOG) logLines.removeLast()
            s
        }
        broadcast("log", JSONObject().put("line", s).toString(), localOnly = true)
    }

    /** Register a stream and take its snapshot atomically, so no update is lost or sent twice. */
    @Synchronized
    fun subscribe(local: Boolean): Pair<SseClient, String> {
        val snap = JSONObject()
            .put("data", JSONObject(data.toString()))
            .put("history", JSONArray(points.toList()))
            .put("device", device)
            .put("conn", conn)
            .put("at", if (at > 0) at else JSONObject.NULL)
            .put("dataAt", if (dataAt > 0) dataAt else JSONObject.NULL)
            .put("host", "phone")
        if (local) snap.put("notice", notice).put("log", JSONArray(logLines.toList()))
        val c = SseClient(local)
        clients.add(c)
        return c to snap.toString()
    }

    fun unsubscribe(c: SseClient) {
        clients.remove(c)
    }

    fun viewerCount() = clients.count { !it.local }

    private fun broadcast(event: String, payload: String, localOnly: Boolean) {
        val msg = "event: $event\ndata: $payload\n\n"
        for (c in clients) {
            if (localOnly && !c.local) continue
            if (!c.offer(msg)) clients.remove(c)
        }
    }
}

/**
 * One open /api/stream. Messages are queued here and written by that connection's own thread, so a slow
 * viewer on a bad mobile link never holds up the Bluetooth service.
 */
class SseClient(val local: Boolean) {
    val queue = LinkedBlockingQueue<String>(1000)

    @Volatile
    var dead = false

    fun offer(msg: String): Boolean {
        if (dead) return false
        if (!queue.offer(msg)) dead = true   // viewer stopped reading: drop it, it will reconnect
        return !dead
    }
}
