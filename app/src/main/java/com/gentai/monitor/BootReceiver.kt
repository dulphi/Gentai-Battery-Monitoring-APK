package com.gentai.monitor

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log

/** Starts the monitor after a reboot (or app update) when "Start monitoring when the phone restarts" is on. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED && intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        if (!MonitorApp.config.bool("startOnBoot", false)) return
        if (Build.VERSION.SDK_INT >= 31 &&
            ctx.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED
        ) return
        try {
            BatteryService.start(ctx)
        } catch (e: Exception) {
            Log.w("BootReceiver", "Could not start the monitor", e)
        }
    }
}
