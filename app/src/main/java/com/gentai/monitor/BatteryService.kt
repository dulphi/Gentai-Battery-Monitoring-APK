package com.gentai.monitor

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.Executors
import kotlin.coroutines.cancellation.CancellationException
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * The part of the PC setup that "must stay open": owns the Bluetooth link, polls the BMS, keeps the energy
 * totals, feeds the history database, and runs the web server. Runs as a foreground service so Android keeps
 * it alive with the screen off.
 *
 * All connection logic runs on one thread (`ctl`), so state needs no locking. It mirrors the page's
 * connect / auto-connect / polling code, with the same retry rules.
 */
@SuppressLint("MissingPermission")
class BatteryService : Service() {
    companion object {
        const val ACTION_CONNECT = "com.gentai.monitor.CONNECT"
        const val ACTION_DISCONNECT = "com.gentai.monitor.DISCONNECT"
        const val ACTION_TOGGLE_DEMO = "com.gentai.monitor.TOGGLE_DEMO"
        const val ACTION_RESET_TOTALS = "com.gentai.monitor.RESET_TOTALS"
        const val ACTION_SET_INTERVAL = "com.gentai.monitor.SET_INTERVAL"
        const val ACTION_AUTOCONNECT_CHANGED = "com.gentai.monitor.AUTOCONNECT_CHANGED"
        const val ACTION_RESTART_SERVER = "com.gentai.monitor.RESTART_SERVER"
        const val ACTION_STOP = "com.gentai.monitor.STOP"
        const val EXTRA_ADDRESS = "address"
        const val EXTRA_NAME = "name"
        const val EXTRA_MS = "ms"

        private const val CHANNEL = "monitor"
        private const val NOTIFICATION_ID = 1
        private const val TIPS = "Check that: 1) the battery's own phone app is fully closed (the BMS accepts only one connection at a time); " +
            "2) no PC dashboard is connected to it; 3) the battery is awake and within a few metres. Then try again."

        /** Start the service (from the launcher, boot, or a foreground activity). */
        fun start(ctx: Context) {
            ctx.startForegroundService(Intent(ctx, BatteryService::class.java))
        }

        /** Send a command to the running service. */
        fun command(ctx: Context, action: String, extras: Intent.() -> Unit = {}) {
            ctx.startForegroundService(Intent(ctx, BatteryService::class.java).setAction(action).apply(extras))
        }
    }

    private val exec = Executors.newSingleThreadExecutor { r -> Thread(r, "battery-ctl") }
    private val scope = CoroutineScope(SupervisorJob() + exec.asCoroutineDispatcher())
    private lateinit var server: WebServer
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    private var link: BleLink? = null
    private var session: BmsSession? = null
    private var notifyChr: BluetoothGattCharacteristic? = null
    private var found: Pair<Driver, Transport>? = null   // the driver/transport that worked last time goes first
    private var wantConnected = false
    private var connectJob: Job? = null
    private var pollJob: Job? = null
    private var demoJob: Job? = null
    private var demoMode = false
    private var misses = 0
    private var deviceLabel = "Not connected"
    private var connState = ""
    private var connText = "Idle"
    private var lastNotify = 0L

    private val cfg get() = MonitorApp.config
    private fun interval() = cfg.int("interval", 2000).coerceIn(500, 60_000).toLong()
    private fun log(msg: String) = Live.log(msg)

    /* ---------- lifecycle ---------- */

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, "Battery monitor", NotificationManager.IMPORTANCE_LOW).apply {
                description = "Shown while the app reads the battery in the background"
                setShowBadge(false)
            },
        )
        if (!goForeground()) return
        Status.serviceRunning = true
        Status.serviceError = null
        wakeLock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "GentaiMonitor:ble")
            .apply { setReferenceCounted(false); acquire() }
        server = WebServer(this, ::log)
        server.start()
        updateWifiLock()

        Live.post(JSONObject().put("device", deviceLabel).put("conn", connJson()))
        scope.launch {   // heartbeat: lets viewers tell "phone gone" apart from "battery not answering"
            while (isActive) {
                delay(10_000); Live.post(JSONObject().put("hb", 1))
            }
        }
        scope.launch {
            while (isActive) {
                delay(60_000); MonitorApp.history.tick()
            }
        }
        scope.launch { startAuto() }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!goForeground()) return START_NOT_STICKY
        if (intent == null) return START_STICKY   // restarted by Android after being killed
        val action = intent.action ?: return START_STICKY
        scope.launch {
            when (action) {
                ACTION_CONNECT -> intent.getStringExtra(EXTRA_ADDRESS)?.let { connectChosen(it, intent.getStringExtra(EXTRA_NAME)) }
                ACTION_DISCONNECT -> { stopDemo(); disconnect() }
                ACTION_TOGGLE_DEMO -> if (demoMode) {
                    stopDemo(); deviceLabel = "Not connected"; setConn("", "Idle")
                } else startDemo()
                ACTION_RESET_TOTALS -> resetTotals()
                ACTION_SET_INTERVAL -> {
                    cfg.set("interval", intent.getIntExtra(EXTRA_MS, 2000))
                    if (pollJob?.isActive == true) startPolling()
                    if (demoMode) { stopDemo(); startDemo() }
                }
                ACTION_AUTOCONNECT_CHANGED -> if (cfg.bool("autoConnect", true)) startAuto() else if (session == null) connectJob?.cancel()
                ACTION_RESTART_SERVER -> { server.start(); updateWifiLock() }
                ACTION_STOP -> {
                    stopDemo(); disconnect()
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                }
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        Status.serviceRunning = false
        scope.cancel()
        link?.close()
        if (::server.isInitialized) server.stop()
        MonitorApp.history.flush()
        wakeLock?.release()
        wifiLock?.release()
        exec.shutdown()
        super.onDestroy()
    }

    private fun goForeground(): Boolean = try {
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIFICATION_ID, buildNotification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        } else {
            startForeground(NOTIFICATION_ID, buildNotification())
        }
        true
    } catch (e: Exception) {
        // Android 12+ refuses in some background situations, Android 14+ without the Bluetooth permission.
        Status.serviceError = "Android would not start the background monitor: ${e.javaClass.simpleName}: ${e.message}"
        android.util.Log.e("GentaiMonitor", "startForeground failed", e)
        log("Could not start in the foreground: ${e.message}")
        stopSelf()
        false
    }

    /** Keep Wi-Fi awake for remote viewers while the screen is off (only when remote viewing is on). */
    private fun updateWifiLock() {
        if (server.remoteEnabled) {
            if (wifiLock == null) {
                @Suppress("DEPRECATION")
                wifiLock = getSystemService(WifiManager::class.java)
                    ?.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "GentaiMonitor:viewers")
                    ?.apply { setReferenceCounted(false); acquire() }
            }
        } else {
            wifiLock?.release(); wifiLock = null
        }
    }

    /* ---------- status (page + notification) ---------- */

    private fun connJson() = JSONObject().put("state", connState).put("text", connText)

    private fun setConn(state: String, text: String) {
        connState = state; connText = text
        Live.post(JSONObject().put("conn", connJson()).put("device", deviceLabel))
        refreshNotification(force = true)
    }

    private fun notice(msg: String) = Live.post(JSONObject().put("notice", msg))

    private var lastReading: JSONObject? = null

    private fun buildNotification(): Notification {
        val r = lastReading
        val text = if (r != null && (connState == "ok" || demoMode)) {
            val cur = r.optDouble("current", 0.0)
            val flow = when {
                cur > 0.3 -> "charging %.1f A".format(cur)
                cur < -0.3 -> "discharging %.1f A".format(-cur)
                else -> "idle"
            }
            "${r.optInt("soc")} % · %.2f V · $flow".format(r.optDouble("voltage", 0.0))
        } else {
            "$deviceLabel · $connText"
        }
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 1, Intent(this, BatteryService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE)
        val viewers = Live.viewerCount()
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_battery)
            .setContentTitle(if (viewers > 0) "Gentai battery · $viewers viewing" else "Gentai battery")
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(open)
            .addAction(Notification.Action.Builder(Icon.createWithResource(this, R.drawable.ic_stat_battery), "Stop", stop).build())
            .apply { if (Build.VERSION.SDK_INT >= 31) setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE) }
            .build()
    }

    private fun refreshNotification(force: Boolean = false) {
        val now = System.currentTimeMillis()
        if (!force && now - lastNotify < 15_000) return
        lastNotify = now
        try {
            getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, buildNotification())
        } catch (_: Exception) {
        }
    }

    /* ---------- connect ---------- */

    private fun adapter(): BluetoothAdapter? = getSystemService(BluetoothManager::class.java)?.adapter

    /** The user picked a battery in the device chooser. */
    private fun connectChosen(address: String, name: String?) {
        stopDemo()
        connectJob?.cancel()
        stopPolling()
        closeLink()
        notice("")
        val ad = adapter()
        if (ad == null || !ad.isEnabled) {
            setConn("err", "Bluetooth is off"); return
        }
        deviceLabel = name ?: address
        connectJob = scope.launch {
            try {
                openGatt(ad.getRemoteDevice(address))
                cfg.merge(JSONObject().put("deviceAddress", address).put("deviceName", name ?: JSONObject.NULL), fromPage = false)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                closeLink()
                setConn("err", "Not connected")
                log("Connect error: ${e.message}")
                notice("Could not connect: ${e.message}")
            }
        }
    }

    /**
     * Reconnect to the saved battery, retrying with a growing pause (5 s, 10 s ... up to 60 s) while it is
     * out of range or asleep. On a phone the saved battery can be reopened without the chooser at any time.
     */
    private fun startAuto(initialDelay: Long = 0) {
        connectJob?.cancel()
        connectJob = scope.launch {
            if (initialDelay > 0) delay(initialDelay)
            var tries = 0
            while (isActive) {
                val address = cfg.string("deviceAddress") ?: return@launch
                if (!cfg.bool("autoConnect", true) || demoMode || session != null) return@launch
                val ad = adapter()
                if (ad == null || !ad.isEnabled) {
                    setConn("err", "Bluetooth is off")
                    notice("Turn on Bluetooth to reconnect to ${cfg.string("deviceName") ?: "the battery"}.")
                    delay(10_000)
                    continue
                }
                deviceLabel = cfg.string("deviceName") ?: address
                tries++
                setConn("busy", "Auto-connecting…")
                log("Auto-connecting to $deviceLabel (attempt $tries)")
                try {
                    openGatt(ad.getRemoteDevice(address), connectTries = 2)
                    notice("")
                    return@launch
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    log("Auto-connect failed: ${e.message}")
                    closeLink()
                    val wait = min(60_000L, 5_000L * tries)
                    setConn("err", "Retrying in ${wait / 1000} s")
                    notice("Waiting for $deviceLabel… make sure it is in range and the battery's own phone app is closed.")
                    delay(wait)
                }
            }
        }
    }

    private suspend fun openGatt(dev: BluetoothDevice, connectTries: Int = 4) {
        setConn("busy", "Connecting…")
        val l = gattConnect(dev, connectTries)
        log("GATT connected to ${dev.name ?: "(no name)"}")
        // Try every driver over every Bluetooth layout it supports; the last one that worked goes first.
        val all = DRIVERS.flatMap { d -> d.transports.map { d to it } }
        val order = found?.let { f -> listOf(f) + all.filter { it.second != f.second } } ?: all
        var info: JSONObject? = null
        for ((driver, t) in order) {
            val svc = l.service(t.svc) ?: continue
            var n: BluetoothGattCharacteristic? = null
            try {
                n = svc.getCharacteristic(t.notify) ?: throw IOException("notify characteristic ${shortUuid(t.notify)} missing")
                val w = svc.getCharacteristic(t.write) ?: throw IOException("write characteristic ${shortUuid(t.write)} missing")
                val s = BmsSession(l, driver, w, ::log)
                l.setNotifyHandler(n.uuid, s::onChunk)
                l.enableNotify(n)
                log("Trying ${t.name}…")
                info = driver.start(s)
                session = s; notifyChr = n; found = driver to t
                log("${driver.name} BMS answered over ${t.name}")
                break
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log("${t.name}: ${e.message}")
                n?.let { l.setNotifyHandler(it.uuid, null); l.disableNotify(it) }
            }
        }
        if (info == null) throw IOException(describeDevice(l))
        l.onDisconnect = { scope.launch { onLinkLost(l) } }
        setConn("ok", "Connected")
        Live.post(JSONObject().put("data", info))
        startPolling()
    }

    // The first connection attempt often fails right after another app let go of the battery
    // (status 133 on many phones). Retry with a fresh link each time.
    private suspend fun gattConnect(dev: BluetoothDevice, tries: Int): BleLink {
        for (i in 1..tries) {
            closeLink()
            val l = BleLink(this, dev)
            link = l
            try {
                withTimeoutOrNull(15_000) { l.connect(); true } ?: throw IOException("connection timed out")
                return l
            } catch (e: CancellationException) {
                closeLink()
                throw e
            } catch (e: Exception) {
                log("Connection attempt $i/$tries failed: ${e.message}")
                closeLink()
                if (i >= tries) throw IOException("Could not open a Bluetooth link to ${dev.name ?: "the battery"} (${e.message}). $TIPS")
                setConn("busy", "Connecting… (try ${i + 1}/$tries)")
                delay(1500L * i)
            }
        }
        throw IOException("unreachable")
    }

    // No transport answered: list what the device offers so the BMS type can be identified.
    private fun describeDevice(l: BleLink): String {
        val services = l.services
        val lines = services.map { s ->
            val chars = s.characteristics.joinToString(", ") { c ->
                val p = c.properties
                val f = listOfNotNull(
                    "read".takeIf { p and BluetoothGattCharacteristic.PROPERTY_READ != 0 },
                    "write".takeIf { p and BluetoothGattCharacteristic.PROPERTY_WRITE != 0 },
                    "writeNoResp".takeIf { p and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE != 0 },
                    "notify".takeIf { p and BluetoothGattCharacteristic.PROPERTY_NOTIFY != 0 },
                    "indicate".takeIf { p and BluetoothGattCharacteristic.PROPERTY_INDICATE != 0 },
                )
                "${shortUuid(c.uuid)} [${f.joinToString(" ")}]"
            }
            "service ${shortUuid(s.uuid)}: ${chars.ifEmpty { "no characteristics" }}"
        }
        log("Device ${l.device.name ?: "(no name)"} offers:\n  " + lines.joinToString("\n  ").ifEmpty { "none of the known BMS services" })
        val ids = services.map { shortUuid(it.uuid) }
        val hint = when {
            "FFF0" in ids && lines.any { "FFFA" in it } -> " It looks like a TDT BMS (the type WattCycle uses): try the WattCycle dashboard."
            services.isEmpty() -> " It offers none of the usual BMS services, so it is probably not the battery. Tick Show all devices and pick another entry."
            else -> ""
        }
        return "${l.device.name ?: "This device"} did not answer as a HumsiENK or JBD BMS" +
            (if (ids.isNotEmpty()) " (services: ${ids.joinToString(", ")})." else ".") + hint +
            " The Bluetooth log at the bottom lists what it offers."
    }

    private fun closeLink() {
        link?.close()
        link = null
        session = null
        notifyChr = null
    }

    private fun onLinkLost(l: BleLink) {
        if (l !== link) return
        log("Disconnected")
        stopPolling()
        closeLink()
        setConn("err", "Disconnected")
        if (!wantConnected) return
        notice("Connection lost. Reconnecting…")
        connectJob?.cancel()
        connectJob = scope.launch {
            delay(1500)
            try {
                openGatt(l.device)
                notice("")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                closeLink()
                log("Reconnect failed: ${e.message}")
                if (cfg.bool("autoConnect", true) && cfg.string("deviceAddress") != null) {
                    startAuto(5_000)
                } else {
                    setConn("err", "Disconnected")
                    notice("Reconnect failed: ${e.message} Press Connect battery to try again.")
                }
            }
        }
    }

    private fun disconnect() {
        wantConnected = false
        connectJob?.cancel(); connectJob = null
        stopPolling()
        closeLink()
        deviceLabel = "Not connected"
        setConn("", "Idle")
    }

    /* ---------- polling ---------- */

    private fun startPolling() {
        wantConnected = true
        stopPolling()
        misses = 0
        pollJob = scope.launch {
            while (isActive) {
                val started = System.currentTimeMillis()
                poll()
                delay(max(0L, interval() - (System.currentTimeMillis() - started)))
            }
        }
    }

    private fun stopPolling() {
        pollJob?.cancel(); pollJob = null
    }

    private suspend fun poll() {
        val s = session ?: return
        try {
            val r = withTimeoutOrNull(20_000) { s.driver.read(s) } ?: throw IOException("poll stuck for 20 s")
            if (misses >= 3) {
                setConn("ok", "Connected"); notice("")
            }
            misses = 0
            ingest(r)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            misses++
            log("Poll failed: ${e.message}")
            if (misses == 3) {
                setConn("busy", "Battery not answering")
                notice("The battery is not answering. Make sure the battery's own phone app is closed (the BMS accepts only one connection at a time), then check the log below.")
            }
            if (misses >= 6) {
                // Link is up on paper but dead in practice: drop it; onLinkLost() reconnects.
                log("No answer for 6 polls, forcing a Bluetooth reconnect")
                misses = 0
                link?.disconnect()
            }
        }
    }

    /* ---------- ingest ---------- */

    // Energy totals. The BMS measures one net current, so "in" is the integral of positive current and "out"
    // the integral of negative current. Gaps longer than 30 s (disconnect) are not bridged.
    private var totInAh = 0.0
    private var totInWh = 0.0
    private var totOutAh = 0.0
    private var totOutWh = 0.0
    private var totSince = System.currentTimeMillis()
    private var totLastT = 0L

    private fun totalsJson() = JSONObject().put("inAh", totInAh).put("inWh", totInWh).put("outAh", totOutAh).put("outWh", totOutWh).put("since", totSince)

    private fun ingest(r: JSONObject) {
        val now = System.currentTimeMillis()
        if (totLastT > 0 && r.has("current")) {
            val cur = r.optDouble("current", 0.0)
            val h = min(now - totLastT, 30_000L) / 3.6e6
            val p = if (r.has("power")) r.optDouble("power", 0.0) else r.optDouble("voltage", 0.0) * cur
            if (cur > 0) { totInAh += cur * h; totInWh += p * h } else if (cur < 0) { totOutAh -= cur * h; totOutWh -= p * h }
        }
        totLastT = now
        r.put("totals", totalsJson())
        val point = JSONObject().put("t", now)
            .put("current", r.opt("current")).put("voltage", r.opt("voltage"))
            .put("power", r.opt("power")).put("soc", r.opt("soc"))
        if (demoMode) point.put("demo", true)   // demo readings are never stored in the history database
        Live.post(JSONObject().put("data", r).put("point", point).put("device", deviceLabel).put("interval", interval()))
        lastReading = r
        refreshNotification()
    }

    private fun resetTotals() {
        totInAh = 0.0; totInWh = 0.0; totOutAh = 0.0; totOutWh = 0.0
        totSince = System.currentTimeMillis()
        Live.post(JSONObject().put("data", JSONObject().put("totals", totalsJson())))
    }

    /* ---------- demo mode ---------- */

    private fun startDemo() {
        disconnect()
        notice("Showing simulated data. Press Connect battery to read a real pack.")
        deviceLabel = "Demo · Gentai 12.8 V 100 Ah LiFePO₄"
        setConn("busy", "Demo")
        Live.post(JSONObject().put("data", JSONObject().put("bmsType", "HumsiENK (demo)").put("fw", "DEMO-V1.0")
            .put("bmsName", "BMC4S-DEMO").put("mfgDate", JSONObject.NULL)))
        demoMode = true
        val r1 = { x: Double -> Math.round(x * 10) / 10.0 }
        val r3 = { x: Double -> Math.round(x * 1000) / 1000.0 }
        demoJob = scope.launch {
            var soc = 78.0
            var t = 0
            while (isActive) {
                t++
                val current = r1(sin(t / 25.0) * 18 + sin(t / 4.0) * 2 - 4)
                soc = max(5.0, min(100.0, soc + current * 2 / 3600))
                val base = 3.22 + soc / 100 * 0.12 + current * 0.0015
                val cells = listOf(0.004, -0.006, 0.011, 0.0).map { r3(base + it + (Math.random() - .5) * 0.003) }
                val voltage = cells.sum()
                ingest(JSONObject()
                    .put("cells", JSONArray(cells))
                    .put("temps", JSONArray(listOf(24.5 + Math.random(), 26 + abs(current) / 10, 25.1)))
                    .put("current", current).put("voltage", voltage).put("remaining", soc).put("design", 100)
                    .put("soc", Math.round(soc)).put("cycles", 142).put("power", voltage * current).put("problem", 0)
                    .put("chargeFet", true).put("dischargeFet", true)
                    .put("balancing", JSONArray(if (current > 8) listOf(3) else emptyList()))
                    .put("alarms", JSONArray()).put("soh", 98).put("heater", false)
                    .put("tempNames", JSONArray(listOf("Cell 1", "Cell 2", "MOSFET"))))
                delay(interval())
            }
        }
    }

    private fun stopDemo() {
        if (!demoMode) return
        demoMode = false
        demoJob?.cancel(); demoJob = null
        lastReading = null
        notice("")
    }
}
