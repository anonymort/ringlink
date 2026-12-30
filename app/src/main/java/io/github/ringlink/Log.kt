package io.github.ringlink

import android.util.Log

/** Release diagnostics are explicit, structured and redacted in the dashboard. */
object L {
    private fun trace(priority: Int, msg: String) {
        if (BuildConfig.DEBUG) Log.println(priority, "RingLink", msg.replace(
            Regex("(?i)(?:[a-f0-9]{2}:){5}[a-f0-9]{2}"), "[ring]"))
    }
    fun i(msg: String) = trace(Log.INFO, msg)
    fun d(msg: String) = trace(Log.DEBUG, msg)
    fun w(msg: String) = trace(Log.WARN, msg)
    fun e(msg: String, t: Throwable? = null) = trace(Log.ERROR, msg + (t?.javaClass?.simpleName ?: ""))
}
