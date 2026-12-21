package com.electrowiz.silentalarm.keepalive

import android.content.Context
import java.io.File

/**
 * Plain marker files in the app's files dir that gate the root watchdog loop.
 *
 * The watchdog is a `sh` loop running under root and cannot read DataStore, so
 * the app mirrors the two conditions that justify reviving the process into
 * marker files (root can read the app-private directory). Both absent means
 * "stay quiet": the loop makes no `am` call, so there is no process cold start
 * and no idle notification flash.
 */
internal object WatchdogMarkers {
    /** Notification keep-alive is on and at least one alarm is enabled. */
    const val KEEP_ALIVE = "watchdog_keepalive"

    /** A ringing session was interrupted by process death and must resume. */
    const val RING_RESUME = "ring_resume"

    fun set(context: Context, name: String, present: Boolean) {
        try {
            val file = File(context.applicationContext.filesDir, name)
            if (present) file.writeText("1") else file.delete()
        } catch (_: Exception) {
            // Best-effort: a failed marker write must never crash the caller.
        }
    }
}
