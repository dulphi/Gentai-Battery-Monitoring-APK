package com.gentai.monitor

/** Why the dashboard might not load, for the app window's "can't reach the server" page. */
object Status {
    /** The service could not start (e.g. Android refused to run it in the foreground). */
    @Volatile var serviceError: String? = null

    /** The web server could not start, or the page is missing from the app. */
    @Volatile var serverError: String? = null

    @Volatile var serviceRunning = false
    @Volatile var serverRunning = false
}
