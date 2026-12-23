package com.gentai.monitor

import android.app.Application
import java.io.File

/** Holds the process-wide config file and history database. */
class MonitorApp : Application() {
    lateinit var config: Config
        private set
    lateinit var history: History
        private set

    override fun onCreate() {
        super.onCreate()
        instance = this
        config = Config(File(filesDir, "config.json"))
        history = History(this)
    }

    companion object {
        private lateinit var instance: MonitorApp
        val config: Config get() = instance.config
        val history: History get() = instance.history
    }
}
