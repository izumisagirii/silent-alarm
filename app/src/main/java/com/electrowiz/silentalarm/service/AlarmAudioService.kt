package com.electrowiz.silentalarm.service

import android.app.Service
import android.content.BroadcastReceiver
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import android.os.IBinder
import android.os.PowerManager
import android.os.Vibrator
import android.util.Log
import com.electrowiz.silentalarm.data.AlarmPreferences
import com.electrowiz.silentalarm.data.AlarmScheduler
import com.electrowiz.silentalarm.keepalive.KeepAliveController
import com.electrowiz.silentalarm.util.AudioRouter
import com.electrowiz.silentalarm.util.AlarmDiagnostics
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Foreground service for alarm audio playback.
 *
 * ## Entry Points (via intent actions)
 * - [AlarmScheduler.ACTION_ALARM_TRIGGER] — scheduled alarm from AlarmManager
 * - [AlarmScheduler.ACTION_TEST_ALARM] — instant test fire from UI button
 * - [KeepAliveController.ACTION_KEEP_ALIVE] — background recovery alarm
 * - [KeepAliveController.ACTION_WATCHDOG_REVIVE] — root watchdog revival
 * - [AlarmScheduler.ACTION_STOP_ALARM] — stop from notification action or UI button
 * - [AlarmScheduler.ACTION_SNOOZE_ALARM] — snooze from notification swipe or button
 * - [AlarmScheduler.ACTION_SNOOZE_EXPIRED] — snooze delay elapsed, resume ringing
 *
 * ## State Machine
 * Playback state is a sealed type ([PlaybackState]) mutated only on the main
 * thread inside [serviceScope], so intent handlers are fully serialized and
 * cannot interleave. A STOP cancels any in-flight trigger routine, keeping
 * the "stop wins over trigger" semantics without boolean flag races.
 *
 * ## Notification
 * The ringing notification has Snooze/Stop actions, and its delete intent
 * snoozes the alarm for 5 minutes — swiping it away (Android 13+ allows
 * dismissing FGS notifications) is never a dead end: the snooze notification
 * returns immediately and the stop button stays reachable.
 *
 * ## Audio Routing
 * 1. Detect earphone-type output devices via [AudioManager.getDevices].
 * 2. Earphones present → play ringtone on earphones (with 500ms silent wake-up).
 * 3. No earphones → vibrate or speaker fallback per user preference.
 *
 * ## Lifecycle
 * Runs as `FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK` with a persistent notification.
 * Releases all resources (MediaPlayer, WakeLock, Vibrator) in [onDestroy].
 */
class AlarmAudioService : Service() {

    companion object {
        private const val TAG = "AlarmAudioService"

        /** Volume snapshots written before a session overrides a stream. */
        private const val VOLUME_GUARD_PREFS = "alarm_volume_guard"
        private const val VOLUME_SNAPSHOT_PREFIX = "stream_"

        /**
         * Process-local playback activity signal for the UI (stop button
         * state). Service and UI share one process. After process death the
         * signal resets to false; interrupted scheduled alarms are restored
         * from the persisted resume marker when the service restarts.
         */
        val playbackActive = MutableStateFlow(false)

        val activeAlarmId = MutableStateFlow<String?>(null)

        /** Whether the service process is currently running (any state). */
        val serviceAlive = MutableStateFlow(false)
    }

    /**
     * Playback state machine. Only mutated inside [serviceScope] coroutines
     * on the main thread; read freely elsewhere for guards.
     */
    internal sealed interface PlaybackState {
        data object Idle : PlaybackState
        data class Ringing(val alarmId: String?) : PlaybackState
        data class Snoozing(val alarmId: String?) : PlaybackState
    }

    /** Single mutation point — keeps [playbackActive] in sync with the state. */
    internal fun updatePlaybackState(newState: PlaybackState) {
        state = newState
        playbackActive.value = newState is PlaybackState.Ringing || newState is PlaybackState.Snoozing
        activeAlarmId.value = when (newState) {
            is PlaybackState.Ringing -> newState.alarmId
            is PlaybackState.Snoozing -> newState.alarmId
            PlaybackState.Idle -> null
        }
    }

    /** Claim the playback session for the event being dispatched. */
    internal fun claimSession(): Long = ++sessionToken

    // ── Volume snapshots (survive a process kill mid-ring) ──────────────

    internal fun persistVolumeSnapshot(stream: Int, volume: Int) {
        getSharedPreferences(VOLUME_GUARD_PREFS, MODE_PRIVATE)
            .edit()
            .putInt(VOLUME_SNAPSHOT_PREFIX + stream, volume)
            .apply()
    }

    internal fun clearPersistedVolumeSnapshot(stream: Int) {
        getSharedPreferences(VOLUME_GUARD_PREFS, MODE_PRIVATE)
            .edit()
            .remove(VOLUME_SNAPSHOT_PREFIX + stream)
            .apply()
    }

    internal fun clearPersistedVolumeSnapshots() {
        getSharedPreferences(VOLUME_GUARD_PREFS, MODE_PRIVATE).edit().clear().apply()
    }

    /**
     * Put back the volumes a killed session left behind.
     *
     * Snapshots are written before a session overrides a stream and cleared on
     * every normal teardown, so anything still stored at startup means the
     * process died mid-ring. Without this the stream stays at the alarm level
     * and the next session would snapshot that wrong value as the "original".
     */
    private fun restorePersistedVolumeSnapshots() {
        val prefs = getSharedPreferences(VOLUME_GUARD_PREFS, MODE_PRIVATE)
        val keys = prefs.all.keys.filter { it.startsWith(VOLUME_SNAPSHOT_PREFIX) }
        if (keys.isEmpty()) return
        keys.forEach { key ->
            val stream = key.removePrefix(VOLUME_SNAPSHOT_PREFIX).toIntOrNull() ?: return@forEach
            val volume = prefs.getInt(key, -1)
            if (volume >= 0) audioManager.setStreamVolume(stream, volume, 0)
        }
        prefs.edit().clear().apply()
        AlarmDiagnostics.log(
            this,
            "volume_restored_after_kill",
            mapOf("streams" to keys.size)
        )
    }

    /**
     * Post the active ringing notification reflecting the actual playback
     * mode. A null action falls back to the current audio route and is only
     * used for the brief pre-routing window — the routed path re-posts with
     * the resolved mode immediately after.
     */
    internal fun postActiveNotification(action: AudioRouter.ResolvedAction?) {
        startForegroundCompat(notifications.buildActiveNotification(action))
    }

    /** Explicit FGS type (required clarity on targetSdk 34+). */
    private fun startForegroundCompat(notification: android.app.Notification) {
        startForeground(
            AlarmNotificationController.NOTIFICATION_ID,
            notification,
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
        )
    }

    // ── Dependencies ─────────────────────────────────────────────────────
    internal lateinit var audioManager: AudioManager
    internal lateinit var audioRouter: AudioRouter
    internal lateinit var preferences: AlarmPreferences
    internal lateinit var scheduler: AlarmScheduler
    internal lateinit var notifications: AlarmNotificationController
    internal lateinit var keepAliveController: KeepAliveController

    // ── Playback Resources ───────────────────────────────────────────────
    internal var mediaPlayer: MediaPlayer? = null
    /** True while the current player sits paused because of an audio-focus loss. */
    internal var pausedByFocusLoss = false
    internal var wakeLock: PowerManager.WakeLock? = null
    internal var vibrator: Vibrator? = null
    internal var audioFocusRequest: AudioFocusRequest? = null
    internal var autoStopJob: Job? = null
    internal var volumeFadeJob: Job? = null
    internal var idleRefreshJob: Job? = null
    private var snoozeJob: Job? = null
    private var triggerJob: Job? = null
    private var postAlarmJob: Job? = null

    /**
     * Session token. Every dispatch that claims or releases the playback
     * session (trigger, snooze re-ring, stop) bumps it, and each handler
     * carries the value it saw at dispatch time.
     *
     * A handler whose token is stale has been superseded: it still finishes its
     * bookkeeping — disabling a one-shot, re-arming a recurring alarm — but
     * must never touch playback resources or tear down the newer session.
     * Cancelling the queued job instead would silently drop that bookkeeping
     * and leave the alarm dead until the app is opened again.
     */
    internal var sessionToken = 0L

    /**
     * Dispatched handlers (trigger, snooze, snooze-expiry, recovery, stop)
     * that have claimed the service but not finished their lock section.
     * Between `onStartCommand` and [handleTrigger] setting [PlaybackState.Ringing]
     * a trigger has claimed the session token while [playbackActive] is still
     * false; the internal idle-stop path must treat that window as busy.
     * Main-thread only.
     */
    private var pendingDispatches = 0

    internal val previousVolumes = mutableMapOf<Int, Int>()
    internal var state: PlaybackState = PlaybackState.Idle
    /** Resolved playback mode of the current ring session (drives the notification text). */
    internal var activeAction: AudioRouter.ResolvedAction? = null
    private var lastRingTimeMs = 0L
    internal var noisyReceiver: BroadcastReceiver? = null
    internal val defaultAlarmUri = android.provider.Settings.System.DEFAULT_ALARM_ALERT_URI

    internal val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    internal val playbackMutex = Mutex()

    // ── Service Lifecycle ────────────────────────────────────────────────

    override fun onCreate() {
        super.onCreate()
        serviceAlive.value = true
        audioManager = getSystemService(AUDIO_SERVICE) as AudioManager
        restorePersistedVolumeSnapshots()
        audioRouter = AudioRouter(audioManager)
        preferences = AlarmPreferences(this)
        scheduler = AlarmScheduler(this)
        keepAliveController = KeepAliveController.get(this)
        notifications = AlarmNotificationController(this, scheduler, audioRouter)
        notifications.createChannels()
        AlarmDiagnostics.log(this, "service_created")
        Log.i(TAG, "Service created")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        val alarmId = intent?.getStringExtra(AlarmScheduler.EXTRA_ALARM_ID)
        Log.i(TAG, "onStartCommand action=$action alarmId=$alarmId")
        AlarmDiagnostics.log(
            this,
            "service_start_command",
            mapOf(
                "action" to action,
                "alarm_id" to AlarmDiagnostics.shortAlarmId(alarmId),
                "start_id" to startId
            )
        )

        when (action) {
            AlarmScheduler.ACTION_STOP_ALARM -> {
                // No foreground post needed here: either the service is
                // already foreground (its notification stays until the
                // handler replaces it) or it was plain-started just to stop,
                // in which case the handler decides whether to promote to
                // the idle keep-alive.
                // Claim the token synchronously so a trigger that is still
                // queued behind this intent is superseded: it finishes its
                // bookkeeping but never starts playing after a stop.
                claimSession()
                // Manual stop — no "alarm stopped" notification. That one is
                // reserved for alarms the user missed (auto-timeout).
                launchDispatch { handleStop(notifyStopped = false) }
            }

            AlarmScheduler.ACTION_ALARM_TRIGGER,
            AlarmScheduler.ACTION_TEST_ALARM -> {
                startRinging(alarmId, reRing = false, runPostAlarm = true)
            }

            AlarmScheduler.ACTION_SNOOZE_ALARM -> {
                launchDispatch { handleSnooze() }
            }

            AlarmScheduler.ACTION_SNOOZE_EXPIRED -> {
                if (state == PlaybackState.Idle) {
                    startRinging(alarmId, reRing = true, runPostAlarm = false)
                } else {
                    val token = claimSession()
                    launchDispatch { handleSnoozeExpired(token) }
                }
            }

            KeepAliveController.ACTION_WATCHDOG_REVIVE -> {
                // Revived by the root watchdog. The loop only fires while
                // notification keep-alive is on or a ring was interrupted, so
                // an idle placeholder here either stays (keep-alive) or is
                // replaced by the active notification within milliseconds
                // (ring resume). Post it synchronously to meet the 5s FGS
                // deadline before dispatching.
                startForegroundCompat(notifications.buildIdleNotification(emptyList()))
                val token = sessionToken
                launchDispatch { handleWatchdogRevive(token) }
            }

            KeepAliveController.ACTION_STOP_IDLE -> {
                // Internal housekeeping: stop only a genuinely idle service.
                // Never claim the session token, cancel snooze/resume state, or
                // touch a ringing/snoozing/queued-trigger session — the
                // session's own transitionToIdle settles keep-alive afterwards.
                if (state == PlaybackState.Idle && pendingDispatches == 0) {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                }
            }

            else -> {
                // KEEP_ALIVE (recovery heartbeat) or a sticky restart with no intent.
                if (state != PlaybackState.Idle || pendingDispatches > 0) {
                    // Ringing/snoozing, or a trigger has already been dispatched
                    // and is about to take over — leave the notification
                    // untouched and only re-arm the recovery alarm.
                    keepAliveController.scheduleRecovery()
                } else if (idleRefreshJob?.isActive == true) {
                    // Routine heartbeat while the idle FGS is already up:
                    // silently re-arm. No startForeground, no notification
                    // re-post — the visible notification stays in place.
                    keepAliveController.scheduleRecovery()
                } else {
                    // Fresh start after process death (real recovery): post
                    // the idle placeholder synchronously to satisfy the 5s
                    // FGS deadline, then either resume an interrupted ringing
                    // session or settle into idle keep-alive.
                    startForegroundCompat(notifications.buildIdleNotification(emptyList()))
                    // Capture the token without claiming it: this path only
                    // acts when nothing newer was dispatched in the meantime.
                    val token = sessionToken
                    // cancelPendingSnooze = false: if the process died while
                    // snoozing, the AlarmManager-backed snooze-expiry alarm is
                    // still armed and must be left alone so it can resume
                    // ringing. An explicit stop/snooze cancels it instead.
                    launchDispatch {
                        // Re-check inside the lock: a trigger may have started
                        // while this coroutine was queued, and it must not tear
                        // down the ringing session.
                        if (state == PlaybackState.Idle && token == sessionToken) {
                            recoverInterruptedRingOrIdle(token)
                        }
                    }
                }
            }
        }

        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        AlarmDiagnostics.log(
            this,
            "service_destroyed",
            mapOf("playback_active" to playbackActive.value)
        )
        triggerJob?.cancel(); triggerJob = null
        autoStopJob?.cancel(); autoStopJob = null
        volumeFadeJob?.cancel(); volumeFadeJob = null
        idleRefreshJob?.cancel(); idleRefreshJob = null
        snoozeJob?.cancel(); snoozeJob = null
        postAlarmJob?.cancel(); postAlarmJob = null
        // Cancel the scope before tearing down so no queued listener callback
        // (completion / error / audio-focus) can run during release. All
        // playback mutations run on the main dispatcher, so this release
        // sequence is atomic with respect to the playback mutex holders.
        serviceScope.cancel()
        serviceAlive.value = false
        updatePlaybackState(PlaybackState.Idle)
        releasePlaybackResources()
        Log.i(TAG, "Service destroyed — all resources released")
        super.onDestroy()
    }

    // ── Intent Handlers (serialized on the main thread) ──────────────────

    /**
     * Promote the service to foreground with the active notification first,
     * then run the trigger path on the playback mutex. Posting synchronously
     * satisfies the 5s foreground-service deadline and avoids the idle→active
     * same-ID replacement race seen on OEM ROMs.
     *
     * The session token is claimed here rather than cancelling an earlier
     * trigger: two alarms scheduled for the same minute are dispatched
     * back-to-back, and the earlier one must still run its post-alarm
     * bookkeeping (see [handleTrigger]).
     */
    private fun startRinging(alarmId: String?, reRing: Boolean, runPostAlarm: Boolean) {
        idleRefreshJob?.cancel(); idleRefreshJob = null
        postActiveNotification(null)
        val token = claimSession()
        triggerJob = launchDispatch {
            handleTrigger(alarmId, reRing, runPostAlarm, token)
        }
    }

    /**
     * Run an alarm-event handler on the playback mutex. [pendingDispatches] is
     * incremented synchronously on the main thread, before the coroutine is
     * queued, so an idle-stop request cannot mistake the gap before the
     * handler runs for an idle service.
     */
    private fun launchDispatch(block: suspend () -> Unit): Job {
        pendingDispatches++
        return serviceScope.launch {
            try {
                playbackMutex.withLock { block() }
            } finally {
                pendingDispatches--
            }
        }
    }

    /**
     * Validate and start an alarm session.
     *
     * @param reRing true when this is a snooze re-ring: the alarm only needs
     * to still exist, because one-shot alarms auto-disable themselves at the
     * first trigger and are already disabled while snoozed.
     * @param token session token captured at dispatch time; a stale token means
     * a newer event owns the playback session.
     */
    private suspend fun handleTrigger(
        alarmId: String?,
        reRing: Boolean,
        runPostAlarm: Boolean,
        token: Long
    ) {
        // The alarm may have been deleted or disabled since it was armed
        // (e.g. process died between the delete write and the cancel).
        // Verify before ringing; cancel the stale schedule and stay silent
        // instead of playing a ghost alarm.
        val alarms = try {
            preferences.getAlarms().first()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Failed to validate alarm trigger for '$alarmId'", e)
            if (token == sessionToken && state == PlaybackState.Idle) {
                transitionToIdle(showStoppedNotification = false)
            }
            return
        }
        val stale = when {
            alarmId == null -> false // test alarm (or snoozed test) — always allowed
            reRing -> alarms.none { it.id == alarmId }
            else -> alarms.none { it.id == alarmId && it.enabled }
        }
        if (stale) {
            Log.w(TAG, "Stale trigger for '$alarmId' — alarm no longer exists or is disabled")
            if (alarmId != null) scheduler.cancelAlarm(alarmId)
            // If another alarm is already ringing or snoozed, leave it alone.
            if (token == sessionToken && state == PlaybackState.Idle) {
                transitionToIdle(showStoppedNotification = false)
            }
            return
        }

        // Superseded while queued — a newer trigger, a recovery or a stop owns
        // the session. The bookkeeping still has to run exactly once, otherwise
        // a recurring alarm is never re-armed and a one-shot stays enabled.
        if (token != sessionToken) {
            Log.i(TAG, "Trigger for '$alarmId' superseded — running bookkeeping only")
            if (runPostAlarm && alarmId != null) runPostAlarm(alarmId)
            return
        }

        // A fresh trigger supersedes any pending snooze from a previous session.
        snoozeJob?.cancel(); snoozeJob = null
        scheduler.cancelSnoozeExpiry()

        // Persist the new session before state changes so a process death after
        // this point resumes the same alarm. Test alarms (null id) are not
        // restored after a process restart.
        persistResumeSession(alarmId)

        // A stop or newer trigger may have claimed the session while the
        // DataStore write was suspended; it owns the session now (its handler
        // settles the state). Only the bookkeeping is still ours.
        if (token != sessionToken) {
            Log.i(TAG, "Trigger for '$alarmId' superseded before ringing — running bookkeeping only")
            if (runPostAlarm && alarmId != null) runPostAlarm(alarmId)
            return
        }

        // A concurrent trigger (two alarms at the same minute, or Test during a
        // real alarm) must not leave the previous audio/vibration session running.
        teardownPlaybackSession()

        lastRingTimeMs = System.currentTimeMillis()
        updatePlaybackState(PlaybackState.Ringing(alarmId))
        AlarmDiagnostics.log(
            this,
            "alarm_trigger_accepted",
            mapOf(
                "alarm_id" to AlarmDiagnostics.shortAlarmId(alarmId),
                "re_ring" to reRing
            )
        )
        acquireWakeLock()
        try {
            executeAlarmRoutine()
            AlarmDiagnostics.log(
                this,
                "alarm_routine_started",
                mapOf("alarm_id" to AlarmDiagnostics.shortAlarmId(alarmId))
            )
            if (runPostAlarm && alarmId != null) runPostAlarm(alarmId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Never leave the service "ringing" with no sound (e.g. a
            // DataStore read fails): tear down into the idle keep-alive —
            // unless a newer event already took the session over, in which
            // case its own teardown owns the resources.
            Log.e(TAG, "Alarm routine failed — stopping", e)
            AlarmDiagnostics.log(
                this,
                "alarm_routine_failed",
                mapOf(
                    "alarm_id" to AlarmDiagnostics.shortAlarmId(alarmId),
                    "reason" to e.javaClass.simpleName
                )
            )
            if (token == sessionToken) {
                transitionToIdle(showStoppedNotification = false)
            }
        }
    }

    private suspend fun persistResumeSession(alarmId: String?) {
        try {
            preferences.setResumeAlarmId(alarmId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Failed to persist interrupted-ring session", e)
        }
    }

    /**
     * Called from the watchdog revival path while the mutex is held.
     *
     * A force-stop (or an aggressive ROM cleanup) makes AlarmManager drop every
     * alarm of this package, while the definitions stay in DataStore. While
     * idle, reconcile restores them; the alarm about to resume ringing is left
     * to its own post-alarm bookkeeping. Then the normal recovery path resumes
     * an interrupted ring or settles into idle keep-alive.
     *
     * @param token session token captured when the revival was dispatched.
     */
    private suspend fun handleWatchdogRevive(token: Long) {
        if (token != sessionToken) return
        if (state == PlaybackState.Idle) {
            reconcileAlarmsForRevive()
        }
        recoverInterruptedRingOrIdle(token)
    }

    /**
     * Re-arm every enabled alarm from DataStore. Idempotent — the same
     * [AlarmScheduler.reconcile] the boot receiver uses. Only called while
     * idle: reconciling during a ring/snooze could re-arm a one-shot alarm for
     * tomorrow or race the session's post-alarm scheduling.
     */
    private suspend fun reconcileAlarmsForRevive() {
        val pendingId = try {
            preferences.pendingResumeAlarmId()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Failed to read pending resume alarm before reconcile", e)
            null
        }?.takeIf { it.isNotBlank() }

        try {
            val alarms = preferences.getAlarms().first()
            // The alarm that is about to resume ringing is excluded: its
            // post-alarm bookkeeping schedules or cancels it.
            val toReconcile = if (pendingId != null) {
                alarms.filter { it.id != pendingId }
            } else {
                alarms
            }
            // stopServiceWhenDisabled = false: this runs in a live service, and
            // transitionToIdle settles the no-enabled-alarm case afterwards.
            scheduler.reconcile(toReconcile, stopServiceWhenDisabled = false)
            AlarmDiagnostics.log(
                this,
                "watchdog_revive",
                mapOf(
                    "pending_resume" to (pendingId != null),
                    "alarm_count" to alarms.size,
                    "enabled_alarm_count" to alarms.count { it.enabled }
                )
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Alarm reconcile on watchdog revive failed", e)
        }
    }

    /**
     * Called from the sticky/KEEP_ALIVE restart path while the mutex is held.
     * If a ringing session was persisted before process death, resume it;
     * otherwise fall through to the normal idle keep-alive transition.
     *
     * @param token session token captured when the recovery was dispatched.
     */
    private suspend fun recoverInterruptedRingOrIdle(token: Long) {
        val pendingId = try {
            preferences.pendingResumeAlarmId()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Failed to read pending resume alarm", e)
            null
        }?.takeIf { it.isNotBlank() }

        val canResume = pendingId != null && (try {
            preferences.getAlarms().first().any { it.id == pendingId }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Failed to validate pending resume alarm '$pendingId'", e)
            false
        })

        // A trigger dispatched while these reads were suspended owns the
        // session now; resuming here would clobber it.
        if (token != sessionToken) {
            Log.i(TAG, "Interrupted-ring recovery superseded by a newer event")
            return
        }

        if (canResume) {
            val id = pendingId
            Log.i(TAG, "Resuming interrupted ringing session for '$id'")
            postActiveNotification(null)
            handleTrigger(id, reRing = true, runPostAlarm = true, token = claimSession())
        } else {
            if (pendingId != null) {
                Log.w(TAG, "Pending resume alarm '$pendingId' no longer exists — clearing")
            }
            transitionToIdle(
                showStoppedNotification = false,
                cancelPendingSnooze = false
            )
        }
    }

    /**
     * Post-trigger bookkeeping (disable one-shot / reschedule recurring) runs
     * in its own non-cancellable job. A later trigger or a stop — both of
     * which legitimately cancel the playback session — must never swallow
     * these writes: otherwise a one-shot alarm stays enabled and a recurring
     * alarm is not re-armed until the app is opened again.
     */
    private fun runPostAlarm(alarmId: String) {
        postAlarmJob = serviceScope.launch {
            withContext(NonCancellable) { handlePostAlarm(alarmId) }
        }
    }

    /**
     * Snooze the ringing alarm for [AlarmScheduler.SNOOZE_DURATION_MS].
     * Also re-arms the timer and re-posts the notification when the user
     * swiped it away while already snoozing.
     */
    private suspend fun handleSnooze() {
        val current = state
        when (current) {
            is PlaybackState.Ringing -> {
                Log.i(TAG, "Snoozing alarm for ${AlarmScheduler.SNOOZE_DURATION_MS / 1000}s")
                autoStopJob?.cancel(); autoStopJob = null
                idleRefreshJob?.cancel(); idleRefreshJob = null
                updatePlaybackState(PlaybackState.Snoozing(current.alarmId))
                releasePlaybackResources()
            }
            is PlaybackState.Snoozing -> Log.i(TAG, "Snooze refreshed")
            PlaybackState.Idle -> {
                Log.w(TAG, "Snooze request while idle — ignored")
                return
            }
        }

        val snoozing = state as PlaybackState.Snoozing
        armSnoozeExpiry(snoozing.alarmId)
        // AlarmManager now owns the snooze resume path; the process-death
        // ringing marker must not race it after a restart.
        try {
            preferences.clearResumeAlarmId()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Failed to clear resume marker on snooze", e)
        }
        // Re-post after the swipe removed it — the stop button stays available.
        startForegroundCompat(notifications.buildSnoozeNotification())
    }

    /** Snooze delay elapsed — resume ringing with a fresh auto-stop timer. */
    private suspend fun handleSnoozeExpired(token: Long) {
        val snoozing = state as? PlaybackState.Snoozing ?: run {
            Log.w(TAG, "Snooze expiry without an active snooze — ignored")
            return
        }
        Log.i(TAG, "Snooze expired — resuming ringing")
        persistResumeSession(snoozing.alarmId)
        lastRingTimeMs = System.currentTimeMillis()
        updatePlaybackState(PlaybackState.Ringing(snoozing.alarmId))
        postActiveNotification(null)
        acquireWakeLock()
        try {
            executeAlarmRoutine()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Snooze re-ring failed — stopping", e)
            if (token == sessionToken) {
                transitionToIdle(showStoppedNotification = false)
            }
        }
        // handlePostAlarm already ran at the original trigger — don't repeat it.
    }

    /**
     * Stop active playback (or snooze) and transition to idle keep-alive.
     *
     * The stop releases the session token instead of cancelling the trigger
     * job: a trigger that is still queued behind this teardown is superseded
     * (it completes its bookkeeping but never starts playing), so a stop that
     * races a trigger still wins without dropping the re-arm.
     *
     * @param notifyStopped when true and the alarm was ringing, post the
     * one-shot "alarm stopped" notification. Manual stops pass false; auto
     * timeout (missed alarm) keeps the default true.
     */
    internal suspend fun handleStop(notifyStopped: Boolean = true) {
        Log.i(TAG, "Alarm stopped — transitioning to idle keep-alive")
        claimSession()
        transitionToIdle(
            showStoppedNotification = notifyStopped && state is PlaybackState.Ringing
        )
    }

    /**
     * Common teardown: release every playback resource, optionally post the
     * one-shot "alarm stopped" notification, then let the optional keep-alive
     * layer decide whether the service stays alive as the idle FGS.
     */
    internal suspend fun transitionToIdle(
        showStoppedNotification: Boolean,
        cancelPendingSnooze: Boolean = true
    ) {
        AlarmDiagnostics.log(
            this,
            "alarm_session_idle",
            mapOf(
                "show_stopped_notification" to showStoppedNotification,
                "cancel_pending_snooze" to cancelPendingSnooze
            )
        )
        autoStopJob?.cancel(); autoStopJob = null
        volumeFadeJob?.cancel(); volumeFadeJob = null
        snoozeJob?.cancel(); snoozeJob = null
        idleRefreshJob?.cancel(); idleRefreshJob = null
        if (cancelPendingSnooze) scheduler.cancelSnoozeExpiry()

        // Clear the process-death resume marker before releasing resources:
        // once this explicit stop wins, a restart must not start ringing again.
        try {
            preferences.clearResumeAlarmId()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Failed to clear resume marker on idle", e)
        }

        val ringing = state as? PlaybackState.Ringing
        updatePlaybackState(PlaybackState.Idle)
        releasePlaybackResources()

        // Best-effort bookkeeping. A DataStore/notification failure must never
        // leave the ringing FGS notification stranded on screen, so the
        // teardown below is additionally guarded by an outer catch.
        val alarms = runCatching { preferences.getAlarms().first() }.getOrDefault(emptyList())
        if (showStoppedNotification) {
            val ringingId = ringing?.alarmId
            val alarm = ringingId?.let { id -> alarms.find { it.id == id } }
            // Auto-timeout always counts as missed — including test alarms
            // (alarmId == null) which have no entity to look up.
            if (alarm != null || ringingId == null) {
                runCatching { notifications.postStoppedNotification(lastRingTimeMs) }
                    .onFailure { Log.w(TAG, "Failed to post missed-alarm notification", it) }
            }
        }

        // The optional keep-alive layer decides whether the idle service
        // should stay alive. When it's off (or no alarms are enabled) the
        // service stops; alarms still fire later through AlarmManager.
        try {
            val stayIdle = runCatching {
                keepAliveController.shouldStayIdle(alarms.any { it.enabled })
            }.getOrDefault(false)
            if (stayIdle) {
                startForegroundCompat(notifications.buildIdleNotification(alarms))
                keepAliveController.onIdleServiceStarted()
                startIdleRefreshTicker()
            } else {
                keepAliveController.onIdleServiceStopped()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        } catch (e: Exception) {
            // Last-resort teardown: never leave the ringing notification up.
            Log.e(TAG, "Idle transition failed — force-stopping", e)
            try {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } catch (_: Exception) {
                // Last-resort teardown; nothing more we can do here.
            }
            stopSelf()
        }
    }

    /**
     * Arm the snooze-expiry timer. Prefers an exact alarm (survives process
     * death, reliable in Doze); falls back to an inexact allowance alarm when
     * the exact-alarm permission is unavailable (still survives process death,
     * Doze-batchable); last resort is an in-process delay.
     */
    private fun armSnoozeExpiry(alarmId: String?) {
        snoozeJob?.cancel(); snoozeJob = null
        if (scheduler.scheduleSnoozeExpiry(alarmId)) return
        if (scheduler.scheduleInexactSnoozeExpiry(alarmId)) return
        val armedToken = sessionToken
        snoozeJob = serviceScope.launch {
            delay(AlarmScheduler.SNOOZE_DURATION_MS)
            // Clear the handle before running the body: the teardown it can
            // trigger cancels snoozeJob, which would otherwise cancel the very
            // coroutine that is tearing the session down.
            snoozeJob = null
            playbackMutex.withLock {
                // A newer trigger or a stop owns the session by now.
                if (armedToken != sessionToken) return@withLock
                handleSnoozeExpired(claimSession())
            }
        }
    }

    // ── Alarm Routine ────────────────────────────────────────────────────
    // Playback execution lives in AlarmAudioPlayback.kt; the idle
    // notification ticker and post-alarm bookkeeping live in
    // AlarmAudioServiceLifecycle.kt.
}
