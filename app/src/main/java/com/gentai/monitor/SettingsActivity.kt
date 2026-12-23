package com.gentai.monitor

import android.app.Activity
import android.content.Intent
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.text.InputType
import android.util.TypedValue
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import org.json.JSONObject

/** Phone-only settings: remote password, Tailscale address, background running, start on boot. */
class SettingsActivity : Activity() {
    private lateinit var address: TextView

    private fun dp(v: Int) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val cfg = MonitorApp.config
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(12), dp(20), dp(24))
        }
        fun header(text: String) = col.addView(TextView(this).apply {
            this.text = text
            setTypeface(typeface, Typeface.BOLD)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            setPadding(0, dp(20), 0, dp(6))
        })
        fun para(text: String) = col.addView(TextView(this).apply {
            this.text = text
            setPadding(0, 0, 0, dp(8))
        })
        fun button(text: String, onClick: () -> Unit) = col.addView(Button(this).apply {
            this.text = text
            setOnClickListener { onClick() }
        })

        header("Remote viewing (Tailscale)")
        para("Install Tailscale on this phone and on each viewer's device, and sign in to the same tailnet. " +
            "Viewers open the address below and enter this password. They get a read-only view. Leave the password empty to turn remote viewing off.")
        address = TextView(this).apply {
            setTextIsSelectable(true)
            setTypeface(Typeface.MONOSPACE)
            setPadding(0, dp(4), 0, dp(12))
        }
        col.addView(address)

        val pw = EditText(this).apply {
            hint = "Remote password"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setText(cfg.string("remotePassword") ?: "")
        }
        col.addView(pw)
        col.addView(CheckBox(this).apply {
            text = "Show password"
            setOnCheckedChangeListener { _, on ->
                pw.inputType = InputType.TYPE_CLASS_TEXT or (if (on) InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD else InputType.TYPE_TEXT_VARIATION_PASSWORD)
                pw.setSelection(pw.text.length)
            }
        })
        val lan = Switch(this).apply {
            text = "Also allow viewers on the same Wi-Fi (without Tailscale)"
            isChecked = cfg.bool("allowLan", false)
            setPadding(0, dp(8), 0, dp(8))
        }
        col.addView(lan)
        val boot = Switch(this).apply {
            text = "Start monitoring when the phone restarts"
            isChecked = cfg.bool("startOnBoot", false)
            setPadding(0, dp(8), 0, dp(8))
        }
        col.addView(boot)
        button("Save") {
            val p = pw.text.toString()
            cfg.merge(JSONObject()
                .put("remotePassword", p.ifEmpty { JSONObject.NULL })
                .put("allowLan", lan.isChecked)
                .put("startOnBoot", boot.isChecked), fromPage = false)
            BatteryService.command(this, BatteryService.ACTION_RESTART_SERVER)
            Toast.makeText(this, if (p.isEmpty()) "Saved. Remote viewing is off." else "Saved. Remote viewing is on.", Toast.LENGTH_SHORT).show()
            refreshAddress()
        }
        button("Open Tailscale") {
            val launch = packageManager.getLaunchIntentForPackage("com.tailscale.ipn")
            startActivity(launch ?: Intent(Intent.ACTION_VIEW, Uri.parse("https://play.google.com/store/apps/details?id=com.tailscale.ipn")))
        }

        header("Keep running in the background")
        para("Android may pause the monitor to save power, which leaves gaps in the history and stops remote viewers' updates. " +
            "Let the app run without battery restrictions:")
        button("Allow background running") {
            val pm = getSystemService(PowerManager::class.java)
            if (pm.isIgnoringBatteryOptimizations(packageName)) {
                Toast.makeText(this, "Already allowed.", Toast.LENGTH_SHORT).show()
            } else {
                @Suppress("BatteryLife")
                startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
            }
        }
        para("Some phones (Samsung, Xiaomi, Huawei, OnePlus…) have their own extra battery saver. If readings still stop with the screen off, " +
            "also set this app to \"Unrestricted\" in the phone's battery settings.")

        header("Stop")
        button("Stop monitoring and exit") {
            BatteryService.command(this, BatteryService.ACTION_STOP)
            finishAffinity()
        }

        setContentView(ScrollView(this).apply {
            fitsSystemWindows = true
            addView(col)
        })
    }

    override fun onResume() {
        super.onResume()
        refreshAddress()
    }

    private fun refreshAddress() {
        val ips = Net.tailscaleAddresses()
        val pwSet = MonitorApp.config.string("remotePassword") != null
        address.text = when {
            ips.isEmpty() -> "Tailscale isn't connected on this phone. Install the Tailscale app, sign in, and turn it on."
            else -> ips.joinToString("\n") { "http://$it:${WebServer.PORT}" } +
                "\n(or http://<this phone's Tailscale name>:${WebServer.PORT} with MagicDNS)" +
                (if (pwSet) "" else "\n\nRemote viewing is off until you set a password.")
        }
        address.visibility = View.VISIBLE
    }
}
