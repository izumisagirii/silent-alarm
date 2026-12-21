package com.electrowiz.silentalarm.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.os.VibrationEffect
import android.os.VibrationAttributes
import android.os.Vibrator
import android.os.VibratorManager
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import com.electrowiz.silentalarm.R
import com.electrowiz.silentalarm.data.NoEarphoneAction
import com.electrowiz.silentalarm.data.TimeoutAction
import com.electrowiz.silentalarm.util.AlarmDiagnostics
import com.electrowiz.silentalarm.util.AudioRouter
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock

private const val TAG = "AlarmAudioService"

/** Fade-in ramp: 10 steps x 1s ≈ 10s from ~10% to the target volume. */
private const val VOLUME_FADE_STEPS = 10
private const val VOLUME_FADE_STEP_MS = 1_000L

internal suspend fun AlarmAudioService.executeAlarmRoutine() {
    val route = audioRouter.inspectRoute()
    val settings = preferences.snapshot()
    val action = audioRouter.resolveAction(route.outputType, settings.noEarphoneAction)
    val uri = resolveRingtoneUri(settings.globalRingtoneUri)

    Log.i(
        TAG,
        "Routing: output=${route.outputType} action=$action " +
            "earVol=${settings.earphoneVolume} spkVol=${settings.speakerVolume} " +
            "timeout=${settings.timeoutSeconds} s"
    )

    // Keep the ringing notification in sync with the actual playback mode.
    activeAction = action
    postActiveNotification(action)

    when (action) {
        AudioRouter.ResolvedAction.PLAY_VIA_EARPHONES -> {
            playAudio(
                ringtoneUri = uri,
                volumePercent = settings.earphoneVolume,
                preferredDevice = route.earphoneDevice,
                useAlarmAudio = false
            )
            registerAudioBecomingNoisy()
            armAutoStop(settings.timeoutSeconds) {
                Log.i(
                    TAG,
                    "Earphone timeout reached: ${settings.timeoutSeconds} s, " +
                        "action=${settings.timeoutAction}"
                )
                when (settings.timeoutAction) {
                    TimeoutAction.STOP -> handleStop()
                    TimeoutAction.FALLBACK -> {
                        fallbackToNoEarphone(
                            uri = uri,
                            speakerVol = settings.speakerVolume,
                            noEarphonePref = settings.noEarphoneAction,
                            timeoutSeconds = settings.timeoutSeconds
                        )
                    }
                }
            }
        }
        AudioRouter.ResolvedAction.PLAY_VIA_SPEAKER -> {
            playAudio(
                ringtoneUri = uri,
                volumePercent = settings.speakerVolume,
                preferredDevice = route.speakerDevice,
                useAlarmAudio = true
            )
            armStopTimer(settings.timeoutSeconds, "Speaker auto-stop")
        }
        AudioRouter.ResolvedAction.VIBRATE_ONLY -> {
            startRepeatingVibration()
            armStopTimer(settings.timeoutSeconds, "Vibrate auto-stop")
        }
    }
}

internal fun AlarmAudioService.registerAudioBecomingNoisy() {
    if (noisyReceiver != null) return
    val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: android.content.Context?, intent: Intent?) {
            if (intent?.action != AudioManager.ACTION_AUDIO_BECOMING_NOISY) return
            serviceScope.launch {
                playbackMutex.withLock { handleEarphoneDisconnected() }
            }
        }
    }
    noisyReceiver = receiver
    ContextCompat.registerReceiver(
        this,
        receiver,
        IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY),
        ContextCompat.RECEIVER_EXPORTED
    )
}

internal fun AlarmAudioService.unregisterAudioBecomingNoisy() {
    noisyReceiver?.let {
        try {
            unregisterReceiver(it)
        } catch (_: Exception) {
            // Receiver may already be unregistered.
        }
    }
    noisyReceiver = null
}

internal suspend fun AlarmAudioService.handleEarphoneDisconnected() {
    if (state !is AlarmAudioService.PlaybackState.Ringing) return
    val settings = preferences.snapshot()
    val uri = resolveRingtoneUri(settings.globalRingtoneUri)

    // Leaving earphone playback: restore the media volume immediately.
    endAudioSession(AudioManager.STREAM_MUSIC)
    val action = when (settings.noEarphoneAction) {
        NoEarphoneAction.VIBRATE_ONLY -> AudioRouter.ResolvedAction.VIBRATE_ONLY
        NoEarphoneAction.LOUDSPEAKER -> AudioRouter.ResolvedAction.PLAY_VIA_SPEAKER
    }
    activeAction = action
    when (settings.noEarphoneAction) {
        NoEarphoneAction.VIBRATE_ONLY -> {
            startRepeatingVibration()
            AlarmDiagnostics.log(this, "alarm_vibration_started")
        }
        NoEarphoneAction.LOUDSPEAKER ->
            playAudio(
                ringtoneUri = uri,
                volumePercent = settings.speakerVolume,
                preferredDevice = audioRouter.inspectRoute().speakerDevice,
                useAlarmAudio = true
            )
    }
    postActiveNotification(action)
    // Unplugging starts a fresh no-earphone session: re-arm the timeout so
    // the alarm stops a full timeout after the unplug, and no second
    // fallback stage can trigger (the earphone fallback already happened).
    armStopTimer(settings.timeoutSeconds, "No-earphone session auto-stop")
}

/** Arm the timeout that simply stops the session — the plain auto-stop case. */
internal fun AlarmAudioService.armStopTimer(timeoutSeconds: Int, reason: String) {
    armAutoStop(timeoutSeconds) {
        Log.i(TAG, "$reason after $timeoutSeconds s")
        handleStop()
    }
}

internal fun AlarmAudioService.armAutoStop(timeoutSeconds: Int, onTimeout: suspend () -> Unit) {
    autoStopJob?.cancel()
    val armedToken = sessionToken
    autoStopJob = serviceScope.launch {
        delay(timeoutSeconds * 1000L)
        // Clear the handle before running the body: the teardown it triggers
        // cancels autoStopJob, which would otherwise cancel the very coroutine
        // that is tearing the session down — leaving the alarm ringing forever.
        autoStopJob = null
        playbackMutex.withLock {
            // A newer trigger or a stop owns the session by now; this session's
            // timer must not tear down somebody else's playback.
            if (armedToken != sessionToken) return@withLock
            onTimeout()
        }
    }
}

internal fun AlarmAudioService.fallbackToNoEarphone(
    uri: Uri,
    speakerVol: Int,
    noEarphonePref: NoEarphoneAction,
    timeoutSeconds: Int
) {
    Log.i(TAG, "Fallback → no-earphone mode: $noEarphonePref")
    // Leaving earphone playback: drop the player, give the focus back and put
    // the media volume where it was. The speaker branch re-requests focus.
    endAudioSession(AudioManager.STREAM_MUSIC)
    val action = when (noEarphonePref) {
        NoEarphoneAction.VIBRATE_ONLY -> AudioRouter.ResolvedAction.VIBRATE_ONLY
        NoEarphoneAction.LOUDSPEAKER -> AudioRouter.ResolvedAction.PLAY_VIA_SPEAKER
    }
    activeAction = action
    when (noEarphonePref) {
        NoEarphoneAction.VIBRATE_ONLY -> {
            startRepeatingVibration()
            AlarmDiagnostics.log(this, "alarm_vibration_started", mapOf("fallback" to true))
        }
        NoEarphoneAction.LOUDSPEAKER -> {
            val speakerDevice = audioRouter.inspectRoute().speakerDevice
            Log.i(
                TAG,
                "Fallback speaker route: deviceFound=${speakerDevice != null} " +
                    "alarmVol=${audioManager.getStreamVolume(AudioManager.STREAM_ALARM)}"
            )
            playAudio(
                ringtoneUri = uri,
                volumePercent = speakerVol,
                preferredDevice = speakerDevice,
                useAlarmAudio = true
            )
        }
    }
    postActiveNotification(action)
    armStopTimer(timeoutSeconds, "No-earphone fallback auto-stop")
}

internal fun AlarmAudioService.playAudio(
    ringtoneUri: Uri,
    volumePercent: Int,
    preferredDevice: AudioDeviceInfo?,
    useAlarmAudio: Boolean
) {
    if (state !is AlarmAudioService.PlaybackState.Ringing) {
        Log.i(TAG, "Not ringing — skipping playback")
        return
    }
    Log.i(
        TAG,
        "playAudio stream=${if (useAlarmAudio) "ALARM" else "MUSIC"} " +
            "volume=$volumePercent% device=${preferredDevice?.productName ?: "default"}"
    )
    setAlarmVolumeWithFade(volumePercent, useAlarmAudio)
    requestAudioFocus(useAlarmAudio)

    val silentUri = "android.resource://${packageName}/${R.raw.silent_500ms}".toUri()
    val player = mediaPlayer ?: createMediaPlayer(preferredDevice, useAlarmAudio)
    mediaPlayer = player

    player.setOnCompletionListener { completed ->
        // MediaPlayer fires completion on its own thread. Every other player
        // operation runs on the main dispatcher, so hop back and serialize on
        // the playback mutex.
        serviceScope.launch {
            playbackMutex.withLock {
                if (state !is AlarmAudioService.PlaybackState.Ringing ||
                    mediaPlayer !== completed
                ) {
                    if (mediaPlayer === completed) releaseMediaPlayer()
                    return@withLock
                }
                playLoopingOnPlayer(
                    player = completed,
                    uri = ringtoneUri,
                    preferredDevice = preferredDevice,
                    allowDefaultFallback = true,
                    useAlarmAudio = useAlarmAudio
                )
            }
        }
    }

    player.setOnPreparedListener { prepared ->
        if (state is AlarmAudioService.PlaybackState.Ringing && mediaPlayer === prepared) {
            AlarmDiagnostics.log(
                this,
                "alarm_audio_started",
                mapOf(
                    "use_alarm_audio" to useAlarmAudio,
                    "device" to (preferredDevice?.productName?.toString() ?: "default")
                )
            )
            prepared.start()
        }
    }
    player.setOnErrorListener { _, what, extra ->
        Log.e(TAG, "Silent warm-up failed (what=$what extra=$extra), using default alarm directly")
        serviceScope.launch {
            playbackMutex.withLock {
                if (state is AlarmAudioService.PlaybackState.Ringing && mediaPlayer === player) {
                    playLoopingOnPlayer(
                        player = player,
                        uri = defaultAlarmUri,
                        preferredDevice = preferredDevice,
                        allowDefaultFallback = false,
                        useAlarmAudio = useAlarmAudio
                    )
                }
            }
        }
        true
    }

    try {
        player.reset()
        pausedByFocusLoss = false
        configurePlayer(player, preferredDevice, useAlarmAudio)
        player.setDataSource(this, silentUri)
        player.prepareAsync()
    } catch (e: Exception) {
        Log.e(TAG, "Silent warm-up failed, using default alarm directly", e)
        playLoopingOnPlayer(
            player = player,
            uri = defaultAlarmUri,
            preferredDevice = preferredDevice,
            allowDefaultFallback = false,
            useAlarmAudio = useAlarmAudio
        )
    }
}

internal fun AlarmAudioService.createMediaPlayer(
    preferredDevice: AudioDeviceInfo?,
    useAlarmAudio: Boolean
): MediaPlayer =
    MediaPlayer().apply { configurePlayer(this, preferredDevice, useAlarmAudio) }

internal fun AlarmAudioService.configurePlayer(
    player: MediaPlayer,
    preferredDevice: AudioDeviceInfo?,
    useAlarmAudio: Boolean
) {
    val usage = if (useAlarmAudio) AudioAttributes.USAGE_ALARM else AudioAttributes.USAGE_MEDIA
    val contentType = if (useAlarmAudio) {
        AudioAttributes.CONTENT_TYPE_SONIFICATION
    } else {
        AudioAttributes.CONTENT_TYPE_MUSIC
    }
    player.setAudioAttributes(AudioAttributes.Builder()
        .setUsage(usage)
        .setContentType(contentType)
        .build())
    if (preferredDevice != null) {
        player.setPreferredDevice(preferredDevice)
    }
}

internal fun AlarmAudioService.playLoopingOnPlayer(
    player: MediaPlayer,
    uri: Uri,
    preferredDevice: AudioDeviceInfo?,
    allowDefaultFallback: Boolean,
    useAlarmAudio: Boolean
) {
    if (state !is AlarmAudioService.PlaybackState.Ringing || mediaPlayer !== player) {
        if (mediaPlayer === player) releaseMediaPlayer()
        return
    }

    player.setOnPreparedListener { prepared ->
        if (state is AlarmAudioService.PlaybackState.Ringing && mediaPlayer === prepared) {
            prepared.start()
        }
    }
    player.setOnErrorListener { _, what, extra ->
        Log.e(
            TAG,
            "Failed to play ${if (uri == defaultAlarmUri) "default alarm" else "custom ringtone"} " +
                "(what=$what extra=$extra)"
        )
        serviceScope.launch {
            playbackMutex.withLock {
                if (state !is AlarmAudioService.PlaybackState.Ringing || mediaPlayer !== player) {
                    if (mediaPlayer === player) releaseMediaPlayer()
                    return@withLock
                }
                if (allowDefaultFallback && uri != defaultAlarmUri) {
                    Log.w(TAG, "Custom ringtone unavailable, using default alarm")
                    playLoopingOnPlayer(
                        player = player,
                        uri = defaultAlarmUri,
                        preferredDevice = preferredDevice,
                        allowDefaultFallback = false,
                        useAlarmAudio = useAlarmAudio
                    )
                } else {
                    // Both the requested URI and the default alarm are broken.
                    // Stop the session instead of leaving a "ringing" alarm
                    // with no sound until the timeout expires.
                    Log.e(TAG, "All alarm audio sources failed — stopping playback")
                    transitionToIdle(showStoppedNotification = false)
                }
            }
        }
        true
    }

    try {
        player.reset()
        pausedByFocusLoss = false
        configurePlayer(player, preferredDevice, useAlarmAudio)
        player.setDataSource(this, uri)
        player.isLooping = true
        player.prepareAsync()
    } catch (e: Exception) {
        Log.e(TAG, "Failed to play ${if (uri == defaultAlarmUri) "default alarm" else "custom ringtone"}", e)
        if (allowDefaultFallback && uri != defaultAlarmUri) {
            Log.w(TAG, "Custom ringtone unavailable, using default alarm")
            playLoopingOnPlayer(
                player = player,
                uri = defaultAlarmUri,
                preferredDevice = preferredDevice,
                allowDefaultFallback = false,
                useAlarmAudio = useAlarmAudio
            )
        } else {
            Log.e(TAG, "All alarm audio sources failed synchronously — scheduling stop")
            serviceScope.launch {
                playbackMutex.withLock {
                    if (state is AlarmAudioService.PlaybackState.Ringing && mediaPlayer === player) {
                        transitionToIdle(showStoppedNotification = false)
                    }
                }
            }
        }
    }
}

internal fun AlarmAudioService.resolveRingtoneUri(stored: String): Uri =
    stored.takeIf { it.isNotBlank() }?.toUri()
        ?: defaultAlarmUri

internal fun AlarmAudioService.requestAudioFocus(useAlarmAudio: Boolean) {
    audioFocusRequest?.let { audioManager.abandonAudioFocusRequest(it) }
    val usage = if (useAlarmAudio) AudioAttributes.USAGE_ALARM else AudioAttributes.USAGE_MEDIA
    val contentType = if (useAlarmAudio) {
        AudioAttributes.CONTENT_TYPE_SONIFICATION
    } else {
        AudioAttributes.CONTENT_TYPE_MUSIC
    }
    val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
        .setAudioAttributes(AudioAttributes.Builder()
            .setUsage(usage)
            .setContentType(contentType).build())
        // An alarm has to sound now. A delayed grant would oblige us to hold
        // playback back until GAIN arrives, i.e. to stay silent for the whole
        // timeout window — so never accept one.
        .setAcceptsDelayedFocusGain(false)
        .setWillPauseWhenDucked(true)
        .setOnAudioFocusChangeListener { change ->
            serviceScope.launch {
                playbackMutex.withLock { handleAudioFocusChange(change) }
            }
        }.build()
    audioFocusRequest = req
    val focusResult = audioManager.requestAudioFocus(req)
    if (focusResult == AudioManager.AUDIOFOCUS_REQUEST_FAILED) {
        Log.w(TAG, "Audio focus request failed — playing anyway")
    }
}

/**
 * Apply an audio-focus change to the current player.
 *
 * Only acts on a player that really is in the state the transition needs.
 * Pausing or starting a player that is still preparing — the 500 ms silent
 * warm-up, or the reset→prepareAsync of the ringtone — throws
 * IllegalStateException, and an uncaught throw here takes the whole process
 * down in the middle of an alarm.
 */
internal fun AlarmAudioService.handleAudioFocusChange(change: Int) {
    if (state !is AlarmAudioService.PlaybackState.Ringing) return
    val player = mediaPlayer ?: return
    when (change) {
        // Permanent loss pauses instead of stopping: navigation or assistant
        // ducking must not kill the whole alarm. The auto-stop timeout still
        // bounds the session, and GAIN below resumes playback.
        AudioManager.AUDIOFOCUS_LOSS,
        AudioManager.AUDIOFOCUS_LOSS_TRANSIENT,
        AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
            if (player.isPlaying) {
                player.pause()
                pausedByFocusLoss = true
            }
        }
        AudioManager.AUDIOFOCUS_GAIN -> {
            // Resume only what a focus loss paused. A GAIN that lands while the
            // player is preparing — or after a fresh player replaced it — must
            // not call start().
            if (pausedByFocusLoss) {
                pausedByFocusLoss = false
                player.start()
            }
        }
    }
}

internal fun AlarmAudioService.startRepeatingVibration() {
    if (state !is AlarmAudioService.PlaybackState.Ringing) {
        Log.i(TAG, "Not ringing — skipping vibration")
        return
    }
    vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        (getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager).defaultVibrator
    } else {
        @Suppress("DEPRECATION") getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
    }
    val effect = VibrationEffect.createWaveform(
        longArrayOf(0, 500, 300),
        intArrayOf(0, VibrationEffect.DEFAULT_AMPLITUDE, 0),
        0
    )
    // USAGE_ALARM keeps the repeating vibration alive while the app is in the
    // background; Android 12+ cancels default touch-usage vibrations there.
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        vibrator?.vibrate(
            effect,
            VibrationAttributes.Builder()
                .setUsage(VibrationAttributes.USAGE_ALARM)
                .build()
        )
    } else {
        @Suppress("DEPRECATION")
        vibrator?.vibrate(
            effect,
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ALARM)
                .build()
        )
    }
}

/**
 * Leave the audio half of a session: drop the player, hand the audio focus
 * back and put the stream volume where it was.
 *
 * Every path that stops playing audio goes through here, so a focus release can
 * no longer be forgotten on one of them (the vibration fallback used to keep
 * holding USAGE_MEDIA focus for the rest of the session).
 *
 * @param stream restore a single stream only, or null to restore every stream
 * the session overrode.
 */
internal fun AlarmAudioService.endAudioSession(stream: Int? = null) {
    releaseMediaPlayer()
    releaseAudioFocus()
    restoreVolume(stream)
}

/** Release every resource a playback session owns. */
internal fun AlarmAudioService.releasePlaybackResources() {
    activeAction = null
    releaseMediaPlayer()
    releaseVibrator()
    releaseWakeLock()
    releaseAudioFocus()
    restoreVolume()
}

/**
 * Release every resource owned by the current playback session before a new
 * trigger replaces it. Keeps overlapping triggers (two alarms at the same
 * minute, or Test while ringing) from mixing audio, vibration and volumes.
 */
internal fun AlarmAudioService.teardownPlaybackSession() {
    autoStopJob?.cancel(); autoStopJob = null
    volumeFadeJob?.cancel(); volumeFadeJob = null
    releasePlaybackResources()
}

internal fun AlarmAudioService.acquireWakeLock() {
    val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
    releaseWakeLock()
    wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "SilentAlarm::WakeLock").apply {
        acquire(60 * 60 * 1000L)
    }
}

internal fun AlarmAudioService.releaseMediaPlayer() {
    unregisterAudioBecomingNoisy()
    val player = mediaPlayer
    mediaPlayer = null
    pausedByFocusLoss = false
    if (player != null) {
        try { player.stop() } catch (_: Exception) { /* already stopped */ }
        try { player.reset() } catch (_: Exception) { /* already reset */ }
        try { player.release() } catch (_: Exception) { /* already released */ }
    }
}

internal fun AlarmAudioService.releaseVibrator() {
    vibrator?.cancel()
    vibrator = null
}

internal fun AlarmAudioService.releaseWakeLock() {
    wakeLock?.let { if (it.isHeld) it.release() }
    wakeLock = null
}

internal fun AlarmAudioService.releaseAudioFocus() {
    audioFocusRequest?.let { audioManager.abandonAudioFocusRequest(it) }
    audioFocusRequest = null
}

internal fun AlarmAudioService.setAlarmVolume(volumePercent: Int, useAlarmAudio: Boolean) {
    val stream = if (useAlarmAudio) AudioManager.STREAM_ALARM else AudioManager.STREAM_MUSIC
    val max = audioManager.getStreamMaxVolume(stream)
    if (stream !in previousVolumes) {
        val current = audioManager.getStreamVolume(stream)
        previousVolumes[stream] = current
        // Survive a process kill: without this the stream stays at the alarm
        // level and the next session snapshots that wrong value as the
        // "original" one.
        persistVolumeSnapshot(stream, current)
    }
    val target = (max * volumePercent / 100).coerceIn(0, max)
    audioManager.setStreamVolume(stream, target, 0)
    Log.i(TAG, "Stream $stream set to $target/$max ($volumePercent%)")
}

/**
 * Set the alarm volume with a ~10s fade-in ramp (10 steps x 1s) so a
 * deep-night earphone alarm doesn't startle at full level. The previous
 * volume snapshot + restore path is shared with [setAlarmVolume].
 */
internal fun AlarmAudioService.setAlarmVolumeWithFade(volumePercent: Int, useAlarmAudio: Boolean) {
    volumeFadeJob?.cancel(); volumeFadeJob = null
    if (volumePercent <= 0) {
        setAlarmVolume(0, useAlarmAudio)
        return
    }
    val stream = if (useAlarmAudio) AudioManager.STREAM_ALARM else AudioManager.STREAM_MUSIC
    val max = audioManager.getStreamMaxVolume(stream)
    val target = (max * volumePercent / 100).coerceIn(0, max)
    if (target <= 1) {
        setAlarmVolume(volumePercent, useAlarmAudio)
        return
    }
    // Snapshot the previous volume, then start quiet immediately.
    setAlarmVolume((volumePercent / VOLUME_FADE_STEPS).coerceAtLeast(1), useAlarmAudio)
    volumeFadeJob = serviceScope.launch {
        for (step in 2..VOLUME_FADE_STEPS) {
            delay(VOLUME_FADE_STEP_MS)
            if (state !is AlarmAudioService.PlaybackState.Ringing) break
            audioManager.setStreamVolume(
                stream,
                (target * step / VOLUME_FADE_STEPS).coerceIn(1, max),
                0
            )
        }
        volumeFadeJob = null
    }
}

internal fun AlarmAudioService.restoreVolume(stream: Int? = null) {
    // A fade ramp must never outlive the session that started it: stop it
    // before touching the stream so a stale step can't clobber the restore.
    volumeFadeJob?.cancel(); volumeFadeJob = null
    if (stream == null) {
        previousVolumes.forEach { (s, volume) ->
            audioManager.setStreamVolume(s, volume, 0)
        }
        previousVolumes.clear()
        clearPersistedVolumeSnapshots()
    } else {
        val volume = previousVolumes.remove(stream) ?: return
        audioManager.setStreamVolume(stream, volume, 0)
        clearPersistedVolumeSnapshot(stream)
    }
}
