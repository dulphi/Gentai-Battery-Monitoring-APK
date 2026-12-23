package com.gentai.monitor

import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import android.widget.ArrayAdapter
import android.widget.Toast

/**
 * Bluetooth device chooser (the phone's version of the browser's Web Bluetooth picker). Uses the same filters
 * as the page: HumsiENK packs advertise as DCH… / HS… / ECO…; JBD boards advertise the FF00 service or
 * SP… / JBD… names. "Show all devices" lists everything.
 */
@SuppressLint("MissingPermission")
class DevicePicker(
    private val act: Activity,
    private val showAll: Boolean,
    private val onPick: (address: String, name: String?) -> Unit,
) {
    companion object {
        private val NAME_PREFIXES = listOf("DCH", "HS", "ECO", "GENTAI", "Gentai", "GT", "SP", "JBD", "xiaoxiang", "DP")
        private val SERVICES = listOf("0001", "ff00", "ffe0").map { ParcelUuid(uuid16(it)) }
        private const val SCAN_MS = 20_000L
    }

    private class Entry(val address: String, var name: String?, var rssi: Int)

    private val entries = mutableListOf<Entry>()
    private val labels = mutableListOf<String>()

    private fun looksLikeBms(name: String?, services: List<ParcelUuid>?): Boolean =
        (name != null && NAME_PREFIXES.any { name.startsWith(it) }) || services.orEmpty().any { it in SERVICES }

    fun show() {
        val bt = act.getSystemService(BluetoothManager::class.java)?.adapter
        if (bt == null || !bt.isEnabled) {
            Toast.makeText(act, "Turn on Bluetooth first.", Toast.LENGTH_LONG).show()
            return
        }
        val scanner = bt.bluetoothLeScanner ?: run {
            Toast.makeText(act, "Bluetooth scanning is not available.", Toast.LENGTH_LONG).show()
            return
        }
        val adapter = ArrayAdapter(act, android.R.layout.simple_list_item_1, labels)
        val handler = Handler(Looper.getMainLooper())
        var scanning = true

        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, r: ScanResult) {
                val name = r.scanRecord?.deviceName ?: r.device.name
                if (!showAll && !looksLikeBms(name, r.scanRecord?.serviceUuids)) return
                act.runOnUiThread {
                    val e = entries.firstOrNull { it.address == r.device.address }
                    if (e == null) entries += Entry(r.device.address, name, r.rssi)
                    else { e.rssi = r.rssi; if (name != null) e.name = name }
                    labels.clear()
                    entries.mapTo(labels) { "${it.name ?: "(no name)"}\n${it.address} · ${it.rssi} dBm" }
                    adapter.notifyDataSetChanged()
                }
            }

            override fun onScanFailed(errorCode: Int) {
                act.runOnUiThread { Toast.makeText(act, "Bluetooth scan failed (error $errorCode).", Toast.LENGTH_LONG).show() }
            }
        }

        val stop = {
            if (scanning) {
                scanning = false
                try {
                    scanner.stopScan(callback)
                } catch (_: Exception) {
                }
            }
        }

        val dialog = AlertDialog.Builder(act)
            .setTitle(if (showAll) "Scanning all Bluetooth devices…" else "Looking for your battery…")
            .setAdapter(adapter) { _, which ->
                stop()
                val e = entries[which]
                onPick(e.address, e.name)
            }
            .setNegativeButton("Cancel", null)
            .create()
        dialog.setOnDismissListener { stop(); handler.removeCallbacksAndMessages(null) }
        dialog.show()

        try {
            scanner.startScan(null, ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(), callback)
        } catch (e: SecurityException) {
            dialog.dismiss()
            Toast.makeText(act, "The app needs the Bluetooth permission to look for the battery.", Toast.LENGTH_LONG).show()
            return
        }
        handler.postDelayed({
            stop()
            dialog.setTitle(if (entries.isEmpty()) "No battery found. Is it awake and nearby?" else "Choose your battery")
        }, SCAN_MS)
    }
}
