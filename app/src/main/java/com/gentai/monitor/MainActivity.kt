package com.gentai.monitor

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.webkit.JavascriptInterface
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.Toast

/**
 * The phone's own dashboard window: the shared index.html, loaded from the built-in server on 127.0.0.1.
 * The page sees role "app", shows the normal controls, and drives the Bluetooth service through the
 * `GentaiApp` JavaScript bridge below (Android's WebView has no Web Bluetooth).
 */
class MainActivity : Activity() {
    companion object {
        private const val URL = "http://127.0.0.1:${WebServer.PORT}/"
        private const val REQ_PERMS = 1
        private const val REQ_SAVE = 2
    }

    private lateinit var web: WebView
    private var pendingSave: String? = null

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        web = WebView(this)
        val root = FrameLayout(this).apply {
            fitsSystemWindows = true   // keep the page clear of the status and navigation bars (edge-to-edge on Android 15)
            addView(web)
        }
        setContentView(root)
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        web.addJavascriptInterface(Bridge(), "GentaiApp")
        web.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                if (request.url.host == "127.0.0.1") return false
                startActivity(Intent(Intent.ACTION_VIEW, request.url))   // links out open in the browser
                return true
            }

            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                if (!request.isForMainFrame) return
                // The service may still be starting its server: explain what we know, then try again shortly.
                retries++
                showProblem("${error.description} (code ${error.errorCode})")
                view.postDelayed({ view.loadUrl(URL) }, 2000)
            }

            override fun onPageFinished(view: WebView, url: String) {
                if (url.startsWith(URL)) retries = 0
            }
        }
        ensurePermissions()
    }

    private var retries = 0

    /** Replaces WebView's bare "Web page not available" with the reason, when the app knows it. */
    private fun showProblem(webError: String) {
        fun esc(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
        val reasons = mutableListOf<String>()
        Status.serviceError?.let { reasons += it }
        Status.serverError?.let { reasons += it }
        if (reasons.isEmpty()) when {
            !Status.serviceRunning -> reasons += "The background monitor service is not running yet" +
                (if (neededPermissions().isNotEmpty()) " (some permissions were not granted)." else ".")
            !Status.serverRunning -> reasons += "The monitor is running but its web server has not started."
            webError.contains("CLEARTEXT", ignoreCase = true) ->
                reasons += "Android blocked the connection to the app's own server (cleartext traffic). Please report this."
            else -> reasons += "The app's server did not answer."
        }
        val html = """
            <!doctype html><html><head><meta name="viewport" content="width=device-width,initial-scale=1">
            <style>body{font:15px/1.5 system-ui,sans-serif;margin:24px;color:#222;background:#f4f4f2}
            @media(prefers-color-scheme:dark){body{color:#ddd;background:#111110}}code{font-size:13px;word-break:break-all}</style></head>
            <body><h2>Starting the dashboard…</h2>
            <p>${reasons.joinToString("<br>") { esc(it) }}</p>
            <p style="opacity:.7">Retrying every 2 seconds (attempt $retries).<br>
            Details: <code>${esc(webError)}</code> at <code>$URL</code><br>
            Service running: ${Status.serviceRunning} · server running: ${Status.serverRunning}</p>
            </body></html>
        """.trimIndent()
        web.loadDataWithBaseURL(null, html, "text/html", "utf-8", null)
    }

    override fun onResume() {
        super.onResume()
        web.onResume()
    }

    override fun onPause() {
        web.onPause()
        super.onPause()
    }

    override fun onDestroy() {
        web.destroy()
        super.onDestroy()
    }

    /* ---------- permissions & start ---------- */

    private fun neededPermissions(): Array<String> {
        val all = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= 31) {
            all += Manifest.permission.BLUETOOTH_SCAN
            all += Manifest.permission.BLUETOOTH_CONNECT
        } else {
            all += Manifest.permission.ACCESS_FINE_LOCATION
        }
        if (Build.VERSION.SDK_INT >= 33) all += Manifest.permission.POST_NOTIFICATIONS
        return all.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }.toTypedArray()
    }

    private fun ensurePermissions() {
        val missing = neededPermissions()
        if (missing.isEmpty()) startMonitor() else requestPermissions(missing, REQ_PERMS)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQ_PERMS) return
        val btMissing = neededPermissions().any { it != Manifest.permission.POST_NOTIFICATIONS }
        if (btMissing) Toast.makeText(this, "Without the Bluetooth permission the app can't read the battery. You can still try the demo.", Toast.LENGTH_LONG).show()
        startMonitor()
    }

    private fun startMonitor() {
        try {
            BatteryService.start(this)
        } catch (e: Exception) {
            Status.serviceError = "Could not start the background monitor: ${e.javaClass.simpleName}: ${e.message}"
        }
        web.loadUrl(URL)
        val bt = getSystemService(BluetoothManager::class.java)?.adapter
        val canAsk = Build.VERSION.SDK_INT < 31 || checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
        if (bt != null && !bt.isEnabled && canAsk) {
            try {
                @Suppress("DEPRECATION")
                startActivity(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))
            } catch (_: SecurityException) {
            }
        }
    }

    /* ---------- file export (the page's CSV buttons) ---------- */

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_SAVE) return
        val text = pendingSave
        pendingSave = null
        val uri: Uri = data?.data ?: return
        if (resultCode != RESULT_OK || text == null) return
        try {
            contentResolver.openOutputStream(uri)?.use { it.write(text.toByteArray(Charsets.UTF_8)) }
            Toast.makeText(this, "Saved", Toast.LENGTH_SHORT).show()
        } catch (e: Exception) {
            Toast.makeText(this, "Could not save: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    /* ---------- bridge for index.html (role "app") ---------- */

    inner class Bridge {
        private fun cmd(action: String, extras: Intent.() -> Unit = {}) = BatteryService.command(this@MainActivity, action, extras)

        @JavascriptInterface
        fun chooseDevice(showAll: Boolean) = runOnUiThread {
            DevicePicker(this@MainActivity, showAll) { address, name ->
                cmd(BatteryService.ACTION_CONNECT) {
                    putExtra(BatteryService.EXTRA_ADDRESS, address)
                    putExtra(BatteryService.EXTRA_NAME, name)
                }
            }.show()
        }

        @JavascriptInterface
        fun disconnect() = cmd(BatteryService.ACTION_DISCONNECT)

        @JavascriptInterface
        fun toggleDemo() = cmd(BatteryService.ACTION_TOGGLE_DEMO)

        @JavascriptInterface
        fun resetTotals() = cmd(BatteryService.ACTION_RESET_TOTALS)

        @JavascriptInterface
        fun setOption(key: String, value: String) {
            when (key) {
                "interval" -> value.toIntOrNull()?.let { ms -> cmd(BatteryService.ACTION_SET_INTERVAL) { putExtra(BatteryService.EXTRA_MS, ms) } }
                "autoConnect" -> {
                    MonitorApp.config.set("autoConnect", value == "true")
                    cmd(BatteryService.ACTION_AUTOCONNECT_CHANGED)
                }
                "allDevices" -> MonitorApp.config.set("allDevices", value == "true")
            }
        }

        @JavascriptInterface
        fun openSettings() = runOnUiThread { startActivity(Intent(this@MainActivity, SettingsActivity::class.java)) }

        @JavascriptInterface
        fun saveText(name: String, text: String, mime: String) = runOnUiThread {
            pendingSave = text
            @Suppress("DEPRECATION")
            startActivityForResult(
                Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType(mime).putExtra(Intent.EXTRA_TITLE, name),
                REQ_SAVE,
            )
        }
    }
}
