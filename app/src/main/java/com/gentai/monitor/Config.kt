package com.gentai.monitor

import org.json.JSONObject
import java.io.File
import java.time.Instant

/**
 * config.json in the app's private storage. Same idea as serve.js's config.json: the page reads and writes
 * its own keys (trendMetric, ...) through /api/config, the app adds its own:
 *
 *   deviceAddress, deviceName   last battery (Bluetooth MAC address instead of the browser's device id)
 *   interval, autoConnect, allDevices
 *   remotePassword              password for Tailscale viewers (never sent to the page)
 *   allowLan                    also accept viewers on the local Wi-Fi, not only Tailscale
 *   startOnBoot                 start the monitor after the phone restarts
 */
class Config(private val file: File) {
    companion object {
        /** Never sent to the page. */
        val SECRET_KEYS = setOf("remotePassword")

        /** Only the native settings screen may change these; the page's POST /api/config ignores them. */
        val NATIVE_KEYS = setOf("remotePassword", "allowLan", "startOnBoot", "deviceAddress", "deviceName")
    }

    private val json: JSONObject = try {
        JSONObject(file.readText())
    } catch (_: Exception) {
        JSONObject()
    }

    @Synchronized
    fun publicJson(): JSONObject {
        val copy = JSONObject(json.toString())
        SECRET_KEYS.forEach { copy.remove(it) }
        return copy
    }

    /** Merge [patch] into the config. A JSON null clears a key. Returns the public view. */
    @Synchronized
    fun merge(patch: JSONObject, fromPage: Boolean): JSONObject {
        for (k in patch.keys()) {
            if (fromPage && k in NATIVE_KEYS) continue
            val v = patch.opt(k)
            if (v == null || v == JSONObject.NULL) json.remove(k) else json.put(k, v)
        }
        json.put("updatedAt", Instant.now().toString())
        save()
        return publicJson()
    }

    fun set(key: String, value: Any?) = merge(JSONObject().put(key, value ?: JSONObject.NULL), fromPage = false)

    @Synchronized
    fun string(k: String): String? =
        if (json.has(k) && !json.isNull(k)) json.optString(k).takeIf { it.isNotEmpty() } else null

    @Synchronized
    fun bool(k: String, def: Boolean): Boolean =
        if (json.has(k) && !json.isNull(k)) json.optBoolean(k, def) else def

    @Synchronized
    fun int(k: String, def: Int): Int =
        if (json.has(k) && !json.isNull(k)) json.optInt(k, def) else def

    private fun save() {
        // Write-then-rename so a crash never leaves a half-written file.
        val tmp = File(file.path + ".tmp")
        tmp.writeText(json.toString(2))
        if (!tmp.renameTo(file)) {
            file.delete()
            tmp.renameTo(file)
        }
    }
}
