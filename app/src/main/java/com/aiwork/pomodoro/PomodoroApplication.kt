package com.aiwork.pomodoro

import android.app.Application
import android.os.SystemClock
import android.provider.Settings
import com.aiwork.pomodoro.audio.AlarmPlayer
import com.aiwork.pomodoro.data.LocalRepository
import com.aiwork.pomodoro.model.SetupDraft
import com.aiwork.pomodoro.timer.Clock
import com.aiwork.pomodoro.timer.TimerCommand
import com.aiwork.pomodoro.timer.TimerEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

class PomodoroApplication : Application() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val recoveryLock = Mutex()
    private var backupRecovered = false

    val repository by lazy { LocalRepository(this) }
    val alarmPlayer by lazy { AlarmPlayer(this) }
    val engine: TimerEngine by lazy {
        TimerEngine(
            clock = object : Clock {
                override fun monoMs() = SystemClock.elapsedRealtime()
                override fun wallMs() = System.currentTimeMillis()
                override fun bootCount() = runCatching {
                    Settings.Global.getInt(contentResolver, Settings.Global.BOOT_COUNT)
                }.getOrNull()
            },
            store = repository,
            alarm = alarmPlayer,
        ).also { engine ->
            alarmPlayer.onAlarmFinished = { token -> scope.launch { engine.dispatch(TimerCommand.AlarmFinished(token)) } }
        }
    }

    suspend fun recoverBackup() = recoveryLock.withLock {
        if (!backupRecovered) {
            repository.recoverBackup()
            backupRecovered = true
        }
    }

    suspend fun restoreBackup(uri: android.net.Uri) = recoveryLock.withLock {
        backupRecovered = false
        repository.restoreBackup(uri)
        backupRecovered = true
    }

    fun persistDraft(draft: SetupDraft, onError: () -> Unit) {
        scope.launch {
            try {
                recoveryLock.withLock { repository.saveDraft(draft) }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                onError()
            }
        }
    }
}
