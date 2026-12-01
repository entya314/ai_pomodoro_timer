package com.aiwork.pomodoro.audio

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.ToneGenerator
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import com.aiwork.pomodoro.R
import com.aiwork.pomodoro.model.Sound
import com.aiwork.pomodoro.model.SoundKind
import com.aiwork.pomodoro.timer.AlarmOutput
import com.aiwork.pomodoro.timer.AlarmToken
import kotlin.coroutines.resume
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

class AlarmPlayer(context: Context) : AlarmOutput {
    private val app = context.applicationContext
    private val audio = app.getSystemService(AudioManager::class.java)
    private val attributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_ALARM)
        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
        .build()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val actions = Channel<suspend () -> Unit>(Channel.UNLIMITED)
    private var active: Playback? = null

    var onAlarmFinished: (AlarmToken) -> Unit = {}

    init {
        scope.launch {
            for (action in actions) action()
        }
    }

    override fun play(token: AlarmToken, sound: Sound, durationMs: Long, volumePercent: Int, vibration: Boolean) {
        actions.trySend {
            stopCurrent()
            startPlayback(token, sound, durationMs, volumePercent, vibration) { onAlarmFinished(token) }
        }
    }

    override fun stop(token: AlarmToken) {
        actions.trySend {
            if (active?.token == token) stopCurrent()
        }
    }

    fun preview(sound: Sound, durationSec: Int, volumePercent: Int, onFinished: () -> Unit = {}) {
        actions.trySend {
            if (active?.token != null) {
                onFinished()
            } else {
                stopCurrent()
                startPlayback(null, sound, durationSec.coerceIn(1, 300) * 1_000L, volumePercent, false, onFinished)
            }
        }
    }

    fun stopPreview() {
        actions.trySend {
            if (active?.token == null) stopCurrent()
        }
    }

    private suspend fun stopCurrent() {
        val current = active ?: return
        active = null
        current.job.cancelAndJoin()
    }

    private fun startPlayback(
        token: AlarmToken?,
        sound: Sound,
        durationMs: Long,
        volume: Int,
        vibration: Boolean,
        onFinished: () -> Unit,
    ) {
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                playFor(sound, durationMs, volume.coerceIn(0, 100), vibration)
            } finally {
                if (active?.job === coroutineContext.job) {
                    active = null
                    onFinished()
                }
            }
        }
        active = Playback(token, job)
        job.start()
    }

    private suspend fun playFor(sound: Sound, durationMs: Long, volume: Int, vibration: Boolean) {
        if (durationMs <= 0) return
        val deadline = SystemClock.elapsedRealtime() + durationMs
        val vibrator = if (vibration) beginVibration() else null
        try {
            if (volume > 0 && sound.kind != SoundKind.SILENT) playWithFocus(sound, volume, deadline)
            if (vibrator != null) delay(remaining(deadline))
        } finally {
            vibrator?.let { runCatching { it.cancel() } }
        }
    }

    private suspend fun playWithFocus(sound: Sound, volume: Int, deadline: Long) {
        val manager = audio ?: return
        val focusLost = CompletableDeferred<Unit>()
        val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
            .setAudioAttributes(attributes)
            .setOnAudioFocusChangeListener(
                { change -> if (change < 0) focusLost.complete(Unit) },
                Handler(Looper.getMainLooper()),
            )
            .build()
        val granted = runCatching { manager.requestAudioFocus(request) }.getOrNull()
        if (granted != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) return
        try {
            coroutineScope {
                val playing = async { playSource(sound, volume, deadline) }
                try {
                    select<Unit> {
                        playing.onAwait {}
                        focusLost.onAwait {}
                    }
                } finally {
                    playing.cancelAndJoin()
                }
            }
        } finally {
            runCatching { manager.abandonAudioFocusRequest(request) }
        }
    }

    private suspend fun playSource(sound: Sound, volume: Int, deadline: Long) {
        val uri = when (sound.kind) {
            SoundKind.BUILTIN_1 -> resourceUri(R.raw.alarm_melody_one)
            SoundKind.BUILTIN_2 -> resourceUri(R.raw.alarm_melody_two)
            SoundKind.DEVICE_FILE, SoundKind.SYSTEM_ALARM ->
                sound.uri?.let(Uri::parse)?.takeIf { it.scheme == "content" }
            SoundKind.BEEP, SoundKind.SILENT -> null
        }
        if (uri != null && playMedia(uri, volume, deadline)) return
        playBeep(volume, deadline)
    }

    private fun resourceUri(id: Int) = Uri.parse("android.resource://${app.packageName}/$id")

    private suspend fun playMedia(uri: Uri, volume: Int, deadline: Long): Boolean {
        val player = runCatching { MediaPlayer() }.getOrNull() ?: return false
        val error = CompletableDeferred<Unit>()
        try {
            player.setAudioAttributes(attributes)
            player.setOnErrorListener { _, _, _ ->
                error.complete(Unit)
                true
            }
            withContext(Dispatchers.IO) { player.setDataSource(app, uri) }
            val preparationBudget = (remaining(deadline) - 150).coerceIn(0, 1_500)
            val prepared = withTimeoutOrNull(preparationBudget) {
                coroutineScope {
                    val ready = async {
                        suspendCancellableCoroutine { continuation ->
                            player.setOnPreparedListener {
                                if (continuation.isActive) continuation.resume(true)
                            }
                            player.prepareAsync()
                        }
                    }
                    try {
                        select {
                            ready.onAwait { it }
                            error.onAwait { false }
                        }
                    } finally {
                        ready.cancel()
                    }
                }
            } ?: false
            if (!prepared || remaining(deadline) == 0L) return false
            player.isLooping = true
            val level = volume / 100f
            player.setVolume(level, level)
            player.start()
            return withTimeoutOrNull(remaining(deadline)) {
                error.await()
                false
            } ?: true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            return false
        } finally {
            runCatching { player.release() }
        }
    }

    private suspend fun playBeep(volume: Int, deadline: Long) {
        if (remaining(deadline) == 0L) return
        val tone = runCatching { ToneGenerator(AudioManager.STREAM_ALARM, volume) }.getOrNull() ?: return
        try {
            while (remaining(deadline) > 0) {
                val length = remaining(deadline).coerceAtMost(180).toInt()
                val started = runCatching { tone.startTone(ToneGenerator.TONE_PROP_BEEP, length) }.getOrDefault(false)
                if (!started) return
                delay(remaining(deadline).coerceAtMost(750))
            }
        } finally {
            runCatching { tone.release() }
        }
    }

    @Suppress("DEPRECATION")
    private fun beginVibration(): Vibrator? = runCatching {
        val vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            app.getSystemService(VibratorManager::class.java)?.defaultVibrator
        } else {
            app.getSystemService(Vibrator::class.java)
        }
        if (vibrator?.hasVibrator() != true) return null
        vibrator.vibrate(VibrationEffect.createWaveform(longArrayOf(0, 250, 350), 0), attributes)
        vibrator
    }.getOrNull()

    private fun remaining(deadline: Long) = (deadline - SystemClock.elapsedRealtime()).coerceAtLeast(0)

    private data class Playback(val token: AlarmToken?, val job: Job)
}
