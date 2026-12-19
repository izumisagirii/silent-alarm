package com.electrowiz.silentalarm.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.electrowiz.silentalarm.data.AlarmPreferences
import com.electrowiz.silentalarm.data.AlarmScheduler
import com.electrowiz.silentalarm.keepalive.KeepAliveController
import com.electrowiz.silentalarm.util.AlarmDiagnostics
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * Re-schedules all enabled alarms after reboot (AlarmManager clears alarms),
 * after the system wall-clock time changes, after app updates, and after the
 * exact-alarm permission state changes. Timezone changes deliberately do not
 * trigger rescheduling: each alarm keeps the absolute trigger time that was
 * captured in its own timezone when it was saved.
 */
class BootReceiver : BroadcastReceiver() {

    companion object {
        private const val TAG = "BootReceiver"
        private const val ACTION_EXACT_ALARM_STATE_CHANGED =
            "android.app.action.SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED"
    }

    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED -> process(context, isBoot = true, action = intent.action)
            Intent.ACTION_TIME_CHANGED -> process(context, isBoot = false, action = intent.action)
            Intent.ACTION_MY_PACKAGE_REPLACED ->
                process(context, isBoot = false, action = intent.action)
            ACTION_EXACT_ALARM_STATE_CHANGED ->
                process(context, isBoot = false, action = intent.action)
            else -> return
        }
    }

    private fun process(context: Context, isBoot: Boolean, action: String?) {
        Log.i(TAG, if (isBoot) "Boot completed — re-scheduling alarms" else "Time changed — re-scheduling alarms")
        val pending = goAsync()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        scope.launch {
            try {
                val preferences = AlarmPreferences(context)
                val scheduler = AlarmScheduler(context)

                preferences.migrateOrReset()

                if (isBoot) {
                    // A reboot cancels both AlarmManager entries and any active
                    // ringing session. Never resume the old ring after reboot.
                    preferences.clearResumeAlarmId()
                }

                val alarms = preferences.getAlarms().first()
                scheduler.reconcile(alarms)
                Log.i(TAG, "Re-scheduled ${alarms.count { it.enabled }} alarms")
                AlarmDiagnostics.log(
                    context,
                    "boot_reconcile",
                    mapOf(
                        "action" to action,
                        "is_boot" to isBoot,
                        "alarm_count" to alarms.size,
                        "enabled_alarm_count" to alarms.count { it.enabled },
                        "exact_alarm_allowed" to scheduler.canScheduleExactAlarms()
                    )
                )

                if (isBoot) {
                    // Restore the optional keep-alive layer without starting the
                    // FGS directly (Android 15+ blocks mediaPlayback FGS starts
                    // from BOOT_COMPLETED; the recovery alarm starts it shortly).
                    // Fire-and-forget on the controller's own scope: probing su /
                    // Shizuku and arming the watchdog can take seconds, and a
                    // broadcast only has ~10s before it counts as stuck. The
                    // controller also owns the anti-kill tweaks from here on.
                    KeepAliveController.get(context).syncAsync(
                        hasEnabledAlarms = alarms.any { it.enabled },
                        startServiceNow = false
                    )
                }
            } catch (e: Exception) {
                Log.e(TAG, if (isBoot) "Boot processing failed" else "Time-change processing failed", e)
            } finally {
                pending.finish()
                scope.cancel()
            }
        }
    }
}
