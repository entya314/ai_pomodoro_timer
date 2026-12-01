package com.aiwork.pomodoro.service

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.aiwork.pomodoro.MainActivity
import com.aiwork.pomodoro.PomodoroApplication
import com.aiwork.pomodoro.R
import com.aiwork.pomodoro.model.TimerState
import com.aiwork.pomodoro.model.formatDuration
import com.aiwork.pomodoro.timer.AlarmToken
import com.aiwork.pomodoro.timer.TimerCommand
import com.aiwork.pomodoro.timer.TimerUiState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

class TimerService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val app get() = application as PomodoroApplication
    private val engine get() = app.engine
    private val notifications by lazy { getSystemService(NotificationManager::class.java) }
    private val wakeLock by lazy {
        getSystemService(PowerManager::class.java)
            ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "$packageName:timer")
            ?.apply { setReferenceCounted(false) }
    }
    private var wakeRenewalAt = 0L
    private var supervisor: Job? = null
    private var foreground = false
    private var latestStartId = 0
    private var idleGraceUntil = 0L
    private var hadActiveSession: Long? = null
    private var completionPosted: Long? = null
    private var restartedBySystem = false
    private var displayed: NotificationState? = null

    override fun onCreate() {
        super.onCreate()
        notifications?.createNotificationChannels(
            listOf(
                NotificationChannel(ACTIVE_CHANNEL, "実行中のタイマー", NotificationManager.IMPORTANCE_LOW),
                NotificationChannel(COMPLETION_CHANNEL, "作業完了", NotificationManager.IMPORTANCE_DEFAULT),
            ).onEach {
                it.setSound(null, null)
                it.enableVibration(false)
            },
        )
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        latestStartId = startId
        if (intent == null) restartedBySystem = true
        idleGraceUntil = SystemClock.elapsedRealtime() + START_GRACE_MS
        if (!foreground) {
            val state = NotificationState.from(engine.state.value)
            try {
                if (Build.VERSION.SDK_INT >= 34) {
                    startForeground(RUNNING_ID, runningNotification(state), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
                } else {
                    startForeground(RUNNING_ID, runningNotification(state))
                }
            } catch (failure: RuntimeException) {
                Log.w(TAG, "Could not start timer foreground service", failure)
                stopSelfResult(startId)
                return START_NOT_STICKY
            }
            foreground = true
            displayed = state
        }
        if (supervisor?.isActive != true) {
            supervisor = scope.launch {
                if (recoverBackup()) {
                    engine.dispatch(TimerCommand.Recover)
                    superviseTimer()
                } else {
                    stopSelfResult(latestStartId)
                }
            }
        }
        intent?.toCommand()?.let { command ->
            scope.launch { if (recoverBackup()) engine.dispatch(command) }
        }
        return START_STICKY
    }

    private suspend fun recoverBackup(): Boolean = try {
        app.recoverBackup()
        true
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        Log.w(TAG, "Could not recover the interrupted backup restore", failure)
        false
    }

    private suspend fun superviseTimer() {
        while (scope.isActive) {
            val before = engine.state.value
            if (before.state.isActiveTimer()) hadActiveSession = before.sessionId
            if (before.state.isActiveTimer() || before.alarmPlaying) {
                engine.dispatch(TimerCommand.Tick)
            }
            val state = engine.state.value
            if (state.state.isActiveTimer()) hadActiveSession = state.sessionId
            reconcileWakeLock(state)
            postCompletionIfNeeded(state)
            val now = SystemClock.elapsedRealtime()
            if (
                state.error == null && !state.state.isActiveTimer() && !state.alarmPlaying &&
                (state.state == TimerState.REVIEW || now >= idleGraceUntil)
            ) {
                stopSelfResult(latestStartId)
                return
            }
            val next = NotificationState.from(state)
            if (next != displayed) {
                notifyIfAllowed(RUNNING_ID, runningNotification(next))
                displayed = next
            }
            val refreshIn = when {
                state.error != null -> CHECKPOINT_REFRESH_MS
                state.state == TimerState.RUNNING || state.alarmPlaying -> RUNNING_REFRESH_MS
                state.state.isActiveTimer() -> CHECKPOINT_REFRESH_MS
                else -> (idleGraceUntil - now).coerceAtLeast(1L)
            }
            withTimeoutOrNull(refreshIn) { engine.state.first { it != state } }
        }
    }

    private fun postCompletionIfNeeded(state: TimerUiState) {
        val sessionId = state.sessionId ?: return
        if (state.state != TimerState.REVIEW || completionPosted == sessionId) return
        if (hadActiveSession != sessionId && !restartedBySystem) return
        completionPosted = sessionId
        if (activityVisible) return
        val notification = NotificationCompat.Builder(this, COMPLETION_CHANNEL)
            .setSmallIcon(R.drawable.ic_timer_notification)
            .setContentTitle("タイマーが終了しました")
            .setContentText("タップして記録を確認")
            .setContentIntent(activityIntent(ACTION_OPEN_TIMER))
            .setAutoCancel(true)
            .build()
        notifyIfAllowed(COMPLETION_ID, notification)
    }

    private fun notifyIfAllowed(id: Int, notification: Notification) {
        if (
            Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) return
        notifications?.notify(id, notification)
    }

    private fun reconcileWakeLock(state: TimerUiState) {
        val needed = state.error == null && (
            state.state == TimerState.RUNNING || state.state == TimerState.ALARM || state.alarmPlaying
        )
        val lock = wakeLock ?: return
        val now = SystemClock.elapsedRealtime()
        if (needed) {
            if (!lock.isHeld || now >= wakeRenewalAt) {
                runCatching { lock.acquire(WAKE_TIMEOUT_MS) }
                wakeRenewalAt = now + WAKE_RENEW_MS
            }
        } else if (lock.isHeld) {
            runCatching { lock.release() }
            wakeRenewalAt = 0L
        }
    }

    private fun runningNotification(state: NotificationState): Notification {
        val content = when {
            state.error -> "タイマーを開いて状態を確認"
            state.phase == TimerState.RUNNING -> "残り ${formatDuration(state.remainingSec)}"
            state.phase == TimerState.PAUSED -> "一時停止中・残り ${formatDuration(state.remainingSec)}"
            state.phase == TimerState.ALARM -> "アラーム再生中"
            state.phase == TimerState.WAITING -> "次の区間を開始できます"
            state.phase == TimerState.REVIEW -> "タイマーが終了しました"
            else -> "タイマーを準備中"
        }
        return NotificationCompat.Builder(this, ACTIVE_CHANNEL)
            .setSmallIcon(R.drawable.ic_timer_notification)
            .setContentTitle(state.kind?.let { "$it タイマー" } ?: getString(R.string.app_name))
            .setContentText(content)
            .setContentIntent(activityIntent(ACTION_OPEN_TIMER))
            .setCategory(NotificationCompat.CATEGORY_STOPWATCH)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setOngoing(true)
            .apply {
                val sessionId = state.sessionId
                if (sessionId != null && !state.error) {
                    when (state.phase) {
                        TimerState.RUNNING ->
                            addAction(0, "一時停止", serviceIntent(ACTION_PAUSE, sessionId, state.generation))
                        TimerState.PAUSED ->
                            addAction(0, "再開", serviceIntent(ACTION_RESUME, sessionId, state.generation))
                        TimerState.WAITING ->
                            addAction(0, "次を開始", serviceIntent(ACTION_NEXT, sessionId, state.generation))
                        else -> Unit
                    }
                    state.alarmToken?.let {
                        addAction(0, "音を停止", serviceIntent(ACTION_STOP_SOUND, it.sessionId, it.generation))
                    }
                    if (state.phase.isActiveTimer()) {
                        addAction(0, "終了", activityIntent(ACTION_CONFIRM_END, sessionId))
                    }
                }
            }
            .build()
    }

    private fun activityIntent(action: String, sessionId: Long? = null): PendingIntent {
        val destination = Intent(this, MainActivity::class.java)
            .setAction(action)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        if (sessionId != null) {
            destination.setData(Uri.parse("pomodoro://timer/$sessionId/end"))
            destination.putExtra(EXTRA_SESSION_ID, sessionId)
        }
        return PendingIntent.getActivity(this, 0, destination, PendingIntent.FLAG_IMMUTABLE)
    }

    private fun serviceIntent(action: String, sessionId: Long, generation: Long): PendingIntent {
        val command = Intent(this, TimerService::class.java)
            .setAction(action)
            .setData(Uri.parse("pomodoro://timer/$sessionId/$generation/${action.substringAfterLast('.')}"))
            .putExtra(EXTRA_SESSION_ID, sessionId)
            .putExtra(EXTRA_GENERATION, generation)
        return PendingIntent.getService(this, 0, command, PendingIntent.FLAG_IMMUTABLE)
    }

    private fun Intent.toCommand(): TimerCommand? {
        val sessionId = getLongExtra(EXTRA_SESSION_ID, 0).takeIf { it > 0 } ?: return null
        val generation = getLongExtra(EXTRA_GENERATION, -1).takeIf { it >= 0 } ?: return null
        return when (action) {
            ACTION_PAUSE -> TimerCommand.Pause(sessionId, generation)
            ACTION_RESUME -> TimerCommand.Resume(sessionId, generation)
            ACTION_NEXT -> TimerCommand.Next(sessionId, generation)
            ACTION_STOP_SOUND -> TimerCommand.StopAlarm(AlarmToken(sessionId, generation))
            else -> null
        }
    }

    override fun onDestroy() {
        scope.cancel()
        wakeLock?.let { lock -> if (lock.isHeld) runCatching { lock.release() } }
        if (foreground) stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    private data class NotificationState(
        val phase: TimerState,
        val sessionId: Long?,
        val generation: Long,
        val kind: String?,
        val remainingSec: Long,
        val alarmToken: AlarmToken?,
        val error: Boolean,
    ) {
        companion object {
            fun from(state: TimerUiState) = NotificationState(
                phase = state.state,
                sessionId = state.sessionId,
                generation = state.generation,
                kind = state.currentStep?.kind?.label,
                remainingSec = (state.remainingMs + 999L) / 1_000L,
                alarmToken = state.alarmToken,
                error = state.error != null,
            )
        }
    }

    companion object {
        const val ACTION_OPEN_TIMER = "com.aiwork.pomodoro.action.OPEN_TIMER"
        const val ACTION_CONFIRM_END = "com.aiwork.pomodoro.action.CONFIRM_END"
        const val EXTRA_SESSION_ID = "com.aiwork.pomodoro.extra.SESSION_ID"
        private const val EXTRA_GENERATION = "com.aiwork.pomodoro.extra.GENERATION"
        private const val ACTION_PAUSE = "com.aiwork.pomodoro.action.PAUSE_TIMER"
        private const val ACTION_RESUME = "com.aiwork.pomodoro.action.RESUME_TIMER"
        private const val ACTION_NEXT = "com.aiwork.pomodoro.action.NEXT_INTERVAL"
        private const val ACTION_STOP_SOUND = "com.aiwork.pomodoro.action.STOP_ALARM_SOUND"
        private const val ACTIVE_CHANNEL = "running_timer"
        private const val COMPLETION_CHANNEL = "finished_timer"
        private const val RUNNING_ID = 1
        private const val COMPLETION_ID = 2
        private const val RUNNING_REFRESH_MS = 250L
        private const val CHECKPOINT_REFRESH_MS = 30_000L
        private const val START_GRACE_MS = 4_000L
        private const val WAKE_TIMEOUT_MS = 90_000L
        private const val WAKE_RENEW_MS = 60_000L
        private const val TAG = "TimerService"

        @Volatile
        var activityVisible: Boolean = false

        fun start(context: Context) {
            ContextCompat.startForegroundService(context, Intent(context, TimerService::class.java))
        }

        fun clearCompletion(context: Context) {
            context.getSystemService(NotificationManager::class.java)?.cancel(COMPLETION_ID)
        }
    }
}

private fun TimerState.isActiveTimer(): Boolean =
    this == TimerState.RUNNING || this == TimerState.PAUSED || this == TimerState.ALARM || this == TimerState.WAITING
