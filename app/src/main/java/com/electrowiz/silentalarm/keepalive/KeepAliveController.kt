package com.electrowiz.silentalarm.keepalive

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import com.electrowiz.silentalarm.data.AlarmPreferences
import com.electrowiz.silentalarm.data.AlarmScheduler
import com.electrowiz.silentalarm.daemon.PrivilegedShell
import com.electrowiz.silentalarm.daemon.ShellManager
import com.electrowiz.silentalarm.service.AlarmAudioService
import com.electrowiz.silentalarm.util.AlarmDiagnostics
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.coroutines.cancellation.CancellationException

/**
 * Single owner of the two optional keep-alive layers, reconciled together but
 * fully independent of each other:
 *
 * - **Notification keep-alive** ([AlarmPreferences.keepAliveEnabled]) — the
 *   idle foreground service plus an inexact recovery alarm that restores it
 *   after the process is killed.
 * - **Privileged watchdog** ([AlarmPreferences.privilegedEnabled]) — a shell
 *   loop under Shizuku/root UID that restarts the service if the process dies.
 *   The loop is gated by [WatchdogMarkers]: it only revives the process while
 *   the idle keep-alive should be running or a ringing session was interrupted
 *   by process death, so it never spins on a keep-alive-less configuration.
 *
 * Neither layer depends on the other, and the core alarm scheduler never
 * depends on this class. Watchdog is deliberately simple: one marker string
 * in the loop command line, one `pkill -f` to stop it — no PID files.
 */
class KeepAliveController private constructor(context: Context) {

    companion object {
        private const val TAG = "KeepAliveController"

        /** Action on [AlarmAudioService] that restarts the idle keep-alive. */
        const val ACTION_KEEP_ALIVE = "com.electrowiz.silentalarm.ACTION_KEEP_ALIVE"

        /**
         * Internal action asking the service to stop itself only while it is
         * truly idle. Distinct from [AlarmScheduler.ACTION_STOP_ALARM] so
         * housekeeping can never claim the playback session token.
         */
        const val ACTION_STOP_IDLE = "com.electrowiz.silentalarm.ACTION_STOP_IDLE"

        /**
         * Action sent by the root watchdog when it revives the process. The
         * service restores alarms that a force-stop may have wiped and then
         * resumes an interrupted ring or settles into idle keep-alive.
         */
        const val ACTION_WATCHDOG_REVIVE = "com.electrowiz.silentalarm.ACTION_WATCHDOG_REVIVE"

        private const val RECOVERY_REQUEST_CODE = 8001

        /**
         * Keep-alive heartbeat interval. 2h balances how quickly the idle
         * notification comes back after a ROM kills the process (when no
         * watchdog privilege is available) against quiet device wakeups —
         * the alive-idle heartbeat is silent and only re-arms.
         */
        private const val RECOVERY_INTERVAL_MS = 2 * 60 * 60 * 1000L

        /**
         * Delay used after boot. Android 15+ forbids starting a mediaPlayback
         * foreground service from BOOT_COMPLETED directly, so an exact alarm
         * starts it a moment later.
         */
        private const val BOOT_RECOVERY_DELAY_MS = 15_000L

        private const val WATCHDOG_INTERVAL_SEC = 20

        @Volatile
        private var instance: KeepAliveController? = null

        fun get(context: Context): KeepAliveController =
            instance ?: synchronized(this) {
                instance ?: KeepAliveController(context.applicationContext)
                    .also { instance = it }
            }
    }

    private val appContext: Context = context.applicationContext
    private val preferences = AlarmPreferences(appContext)
    private val alarmManager =
        appContext.getSystemService(Context.ALARM_SERVICE) as AlarmManager
    private val shellManager = ShellManager.get(appContext)

    /**
     * All keep-alive reconciliation is serialized through this single-thread
     * dispatcher so rapid CRUD/Tile/undo operations cannot finish out of order
     * and leave recovery alarms or the idle service in a stale state.
     */
    private val syncScope = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1))
    private val watchdogMutex = Mutex()

    @Volatile
    private var watchdogRunning = false

    @Volatile
    private var tweaksApplied = false

    // ── Public API ───────────────────────────────────────────────────────

    /** Fire-and-forget wrapper used by the UI, tile, boot and service. */
    fun syncAsync(hasEnabledAlarms: Boolean, startServiceNow: Boolean = true) {
        syncScope.launch {
            try {
                sync(hasEnabledAlarms, startServiceNow)
            } catch (e: Exception) {
                Log.w(TAG, "Keep-alive sync failed", e)
            }
        }
    }

    /**
     * Reconcile both keep-alive layers with the current alarm state. The two
     * layers are independent: notification keep-alive follows
     * [AlarmPreferences.keepAliveEnabled], the watchdog follows
     * [AlarmPreferences.privilegedEnabled].
     *
     * @param startServiceNow when false, the idle service is not started
     * directly (used from boot, where Android 15+ blocks direct mediaPlayback
     * FGS starts); the recovery alarm starts it shortly after instead.
     */
    suspend fun sync(hasEnabledAlarms: Boolean, startServiceNow: Boolean = true) {
        syncKeepAlive(hasEnabledAlarms, startServiceNow)
        syncPrivileged(hasEnabledAlarms)
    }

    /**
     * Apply the one-shot anti-kill tweaks (deviceidle whitelist, standby
     * bucket) through the privileged backend.
     *
     * Runs at most once per process unless [force] is set, so a toggle, a
     * resume and a boot cannot each shell out for the same commands. A failed
     * run is retried by the next caller.
     */
    suspend fun applyPrivilegedTweaks(force: Boolean = false): Boolean {
        if (!force && tweaksApplied) return true
        val applied = shellManager.applyAntiKillTweaks()
        if (applied) tweaksApplied = true
        return applied
    }

    /** Whether the anti-kill tweaks already succeeded in this process. */
    val privilegedTweaksApplied: Boolean get() = tweaksApplied

    private suspend fun syncKeepAlive(hasEnabledAlarms: Boolean, startServiceNow: Boolean) {
        val keepAlive = preferences.keepAliveEnabled.first()
        // Mirror the idle-FGS precondition for the root watchdog loop; without
        // it the loop would revive the process only for the service to stop
        // itself immediately (a pointless cold start every few minutes).
        WatchdogMarkers.set(
            appContext,
            WatchdogMarkers.KEEP_ALIVE,
            keepAlive && hasEnabledAlarms
        )
        if (keepAlive && hasEnabledAlarms) {
            if (startServiceNow) startIdleService()
            scheduleRecovery(if (startServiceNow) RECOVERY_INTERVAL_MS else BOOT_RECOVERY_DELAY_MS)
        } else {
            cancelRecovery()
            stopIdleServiceIfIdle()
        }
    }

    /** Whether the idle service should keep running after playback ends. */
    suspend fun shouldStayIdle(hasEnabledAlarms: Boolean): Boolean =
        hasEnabledAlarms && preferences.keepAliveEnabled.first()

    /** Called by the service when it keeps running as the idle FGS. */
    fun onIdleServiceStarted() {
        scheduleRecovery(RECOVERY_INTERVAL_MS)
    }

    /** Called by the service when it stops itself (keep-alive off / no alarms). */
    fun onIdleServiceStopped() {
        cancelRecovery()
    }

    /** Re-arm the recovery alarm (used when a recovery intent arrives mid-ring). */
    fun scheduleRecovery() {
        scheduleRecovery(RECOVERY_INTERVAL_MS)
    }

    // ── Recovery alarm ───────────────────────────────────────────────────

    private fun scheduleRecovery(delayMs: Long) {
        if (!canScheduleExactAlarms()) {
            Log.w(TAG, "Exact alarm permission missing — recovery alarm skipped")
            AlarmDiagnostics.log(
                appContext,
                "recovery_schedule_skipped",
                mapOf("reason" to "exact_alarm_permission_missing")
            )
            return
        }
        val pi = buildRecoveryPendingIntent()
        val triggerAt = System.currentTimeMillis() + delayMs.coerceAtLeast(0L)
        try {
            alarmManager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi)
            Log.d(TAG, "Recovery alarm armed in ${delayMs / 1000}s")
            AlarmDiagnostics.log(
                appContext,
                "recovery_scheduled",
                mapOf("trigger_at_ms" to triggerAt, "delay_ms" to delayMs)
            )
        } catch (e: Exception) {
            Log.w(TAG, "Failed to arm recovery alarm", e)
            AlarmDiagnostics.log(
                appContext,
                "recovery_schedule_failed",
                mapOf("reason" to e.javaClass.simpleName)
            )
        }
    }

    private fun canScheduleExactAlarms(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.S || alarmManager.canScheduleExactAlarms()

    private fun cancelRecovery() {
        val pi = buildRecoveryPendingIntent()
        alarmManager.cancel(pi)
        pi.cancel()
        Log.d(TAG, "Recovery alarm cancelled")
    }

    private fun buildRecoveryPendingIntent(): PendingIntent {
        val intent = Intent(appContext, AlarmAudioService::class.java).apply {
            action = ACTION_KEEP_ALIVE
        }
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        return PendingIntent.getForegroundService(
            appContext,
            RECOVERY_REQUEST_CODE,
            intent,
            flags
        )
    }

    // ── Idle foreground service ──────────────────────────────────────────

    private fun startIdleService() {
        val intent = Intent(appContext, AlarmAudioService::class.java).apply {
            action = ACTION_KEEP_ALIVE
        }
        try {
            appContext.startForegroundService(intent)
            Log.d(TAG, "Idle service started for keep-alive")
        } catch (e: Exception) {
            Log.w(TAG, "Failed to start idle service", e)
        }
    }

    /**
     * Ask the idle service to stop itself — but never interrupt a ringing or
     * snoozing session (or a trigger that was already dispatched), and never
     * spawn a new service just to stop it. Uses [ACTION_STOP_IDLE] rather than
     * a user stop so this housekeeping can never claim the playback session.
     */
    private fun stopIdleServiceIfIdle() {
        if (!AlarmAudioService.serviceAlive.value || AlarmAudioService.playbackActive.value) {
            return
        }
        val intent = Intent(appContext, AlarmAudioService::class.java).apply {
            action = ACTION_STOP_IDLE
        }
        runCatching { appContext.startService(intent) }
            .onFailure { Log.w(TAG, "Stop intent not delivered", it) }
    }

    // ── Watchdog (privileged layer) ──────────────────────────────────────

    private suspend fun syncPrivileged(hasEnabledAlarms: Boolean) {
        val privileged = preferences.privilegedEnabled.first()
        if (privileged) applyPrivilegedTweaks()
        syncWatchdog(privileged, hasEnabledAlarms)
    }

    private suspend fun syncWatchdog(privileged: Boolean, hasEnabledAlarms: Boolean) {
        val shell = shellManager.current()
        // The loop restarts the service with `am start-foreground-service`,
        // which AMS only allows from root/system for a non-exported component.
        // A Shizuku backend running as the adb uid can never do it, so the
        // watchdog is not started there instead of failing silently every 20 s.
        val rootShell = if (shell != null && shell.runsAsRoot()) shell else null
        watchdogMutex.withLock {
            val shouldRun = privileged && hasEnabledAlarms && rootShell != null
            if (shouldRun && !watchdogRunning && rootShell != null) {
                watchdogRunning = startWatchdogLocked(rootShell)
            } else if (!shouldRun && watchdogRunning) {
                // Only clear the flag when pkill actually succeeded (or there
                // was no way to run it); otherwise a future sync must retry.
                watchdogRunning = !stopWatchdogLocked(shell)
            } else if (privileged && hasEnabledAlarms && shell != null && rootShell == null) {
                Log.i(TAG, "Watchdog skipped — privileged backend does not run as root")
                AlarmDiagnostics.log(
                    appContext,
                    "watchdog_skipped",
                    mapOf("reason" to "backend_not_root")
                )
            }
        }
    }

    /**
     * Kill any previous watchdog instance first, then start a fresh one. Old
     * instances can outlive an app-process death and must not accumulate.
     */
    private suspend fun startWatchdogLocked(shell: PrivilegedShell): Boolean {
        val pkg = appContext.packageName
        val marker = "SILENTALARM_WD_$pkg"
        val safePattern = "[" + marker.first() + "]" + marker.substring(1)
        val filesDir = appContext.filesDir.absolutePath
        val startCmd = "am start-foreground-service -n $pkg/.service.AlarmAudioService " +
                "-a $ACTION_WATCHDOG_REVIVE"
        val script = buildString {
            append("nohup sh -c '")
            append("MARKER=$marker; ")
            append("while true; do ")
            append("if ! pidof $pkg >/dev/null 2>&1; then ")
            append("if [ -f $filesDir/${WatchdogMarkers.KEEP_ALIVE} ] || ")
            append("[ -f $filesDir/${WatchdogMarkers.RING_RESUME} ]; then ")
            append("$startCmd; ")
            append("fi; fi; ")
            append("sleep $WATCHDOG_INTERVAL_SEC; ")
            append("done' >/dev/null 2>&1 &")
        }

        // Best-effort cleanup; `; true` keeps the shell exit code 0 even when
        // no previous watchdog existed.
        try {
            shell.execute("pkill -f '$safePattern' 2>/dev/null; true")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Failed to clean old watchdog instance", e)
        }

        val result = try {
            shell.execute(script)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Watchdog start failed with exception", e)
            null
        }
        return if (result != null && result.isSuccess) {
            Log.i(TAG, "Watchdog started for $pkg")
            true
        } else {
            Log.w(TAG, "Watchdog start failed: ${result?.output ?: "no shell result"}")
            false
        }
    }

    private suspend fun stopWatchdogLocked(shell: PrivilegedShell?): Boolean {
        val pkg = appContext.packageName
        if (shell == null) {
            Log.w(TAG, "No privileged shell available to stop watchdog")
            return false
        }
        val marker = "SILENTALARM_WD_$pkg"
        val safePattern = "[" + marker.first() + "]" + marker.substring(1)
        val result = try {
            shell.execute("pkill -f '$safePattern' 2>/dev/null; true")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Watchdog stop failed with exception", e)
            null
        }
        return if (result != null && result.isSuccess) {
            Log.i(TAG, "Watchdog stopped for $pkg")
            true
        } else {
            Log.w(TAG, "Watchdog stop failed: ${result?.output ?: "no shell result"}")
            false
        }
    }
}
