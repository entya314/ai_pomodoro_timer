package com.aiwork.pomodoro.timer

import com.aiwork.pomodoro.model.ActiveTimer
import com.aiwork.pomodoro.model.Config
import com.aiwork.pomodoro.model.EndReason
import com.aiwork.pomodoro.model.IntervalLog
import com.aiwork.pomodoro.model.IntervalResult
import com.aiwork.pomodoro.model.Kind
import com.aiwork.pomodoro.model.Plan
import com.aiwork.pomodoro.model.Session
import com.aiwork.pomodoro.model.SessionStatus
import com.aiwork.pomodoro.model.Sound
import com.aiwork.pomodoro.model.SoundKind
import com.aiwork.pomodoro.model.Step
import com.aiwork.pomodoro.model.TimerRecord
import com.aiwork.pomodoro.model.TimerState
import com.aiwork.pomodoro.model.TimerStore
import com.aiwork.pomodoro.model.TransitionMode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

interface Clock {
    fun monoMs(): Long
    fun wallMs(): Long
    fun bootCount(): Int?
}

interface AlarmOutput {
    fun play(token: AlarmToken, sound: Sound, durationMs: Long, volumePercent: Int, vibration: Boolean)
    fun stop(token: AlarmToken)
}

data class AlarmToken(val sessionId: Long, val generation: Long)

sealed interface TimerCommand {
    data class Start(val config: Config, val presetId: Long? = null) : TimerCommand
    data class Pause(val sessionId: Long, val generation: Long) : TimerCommand
    data class Resume(val sessionId: Long, val generation: Long) : TimerCommand
    data class Skip(val sessionId: Long, val generation: Long) : TimerCommand
    data class End(val sessionId: Long) : TimerCommand
    data class Next(val sessionId: Long, val generation: Long) : TimerCommand
    data class StopAlarm(val token: AlarmToken) : TimerCommand
    data class AlarmFinished(val token: AlarmToken) : TimerCommand
    data object Tick : TimerCommand
    data object Recover : TimerCommand
    data object Retry : TimerCommand
    data object ReviewResolved : TimerCommand
}

data class TimerUiState(
    val state: TimerState = TimerState.IDLE,
    val sessionId: Long? = null,
    val generation: Long = 0,
    val cycleNo: Long = 0,
    val stepIndex: Int = 0,
    val repeatCount: Int? = null,
    val currentStep: Step? = null,
    val durationMs: Long = 0,
    val elapsedMs: Long = 0,
    val remainingMs: Long = 0,
    val nextStep: Step? = null,
    val totalWorkMs: Long = 0,
    val estimatedEndAt: Long? = null,
    val alarmToken: AlarmToken? = null,
    val error: String? = null,
) {
    val alarmPlaying: Boolean get() = alarmToken != null
}

class TimerEngine(
    private val clock: Clock,
    private val store: TimerStore,
    private val alarm: AlarmOutput,
) {
    private data class Moment(val mono: Long, val wall: Long)
    private data class Cursor(val cycle: Long, val index: Int)
    private data class Playing(val token: AlarmToken, val deadline: Long)
    private data class Failed(val command: TimerCommand, val at: Moment)

    private val mutex = Mutex()
    private val mutableState = MutableStateFlow(TimerUiState())
    val state = mutableState.asStateFlow()
    private var record: TimerRecord? = null
    private var playing: Playing? = null
    private var failed: Failed? = null
    private var initialized = false

    suspend fun dispatch(command: TimerCommand) = mutex.withLock {
        // Once dequeued, a database commit and its in-memory state update must both run.
        withContext(NonCancellable) { execute(command) }
    }

    private suspend fun execute(command: TimerCommand) {
        val failure = failed
        if (failure != null && command != TimerCommand.Retry) return
        val operation = failure?.command ?: command
        val now = Moment(clock.monoMs(), clock.wallMs())
        val alarmObservedUntil = failure?.at?.mono ?: now.mono
        val beforeRetry = record
        val rebased = failure?.let { preserveElapsedOnRetry(now.mono - it.at.mono) }
        val stoppedAlarm = if (failure != null) playing?.token else null
        try {
            if (!initialized) {
                restore(now)
                initialized = true
            }
            if (operation != TimerCommand.Recover) {
                if (operation !is TimerCommand.End) advance(now, alarmObservedUntil)
                handle(operation, now, alarmObservedUntil)
            }
            if (stoppedAlarm != null) silence(stoppedAlarm, now, alarmObservedUntil)
            failed = null
            publish(now)
        } catch (exception: CancellationException) {
            throw exception
        } catch (_: Exception) {
            if (rebased != null && record === rebased) record = beforeRetry
            val failureMoment = failure?.at ?: now
            failed = Failed(operation, failureMoment)
            // Stop the physical output even if the database cannot record a transition.
            playing?.let { runCatching { alarm.stop(it.token) } }
            publish(failureMoment, "タイマーの状態を保存できませんでした。再試行してください。")
        }
    }

    private fun preserveElapsedOnRetry(frozenMs: Long): TimerRecord? {
        val current = record ?: return null
        val active = current.active ?: return null
        val start = active.runStartMono ?: return null
        return current.copy(active = active.copy(runStartMono = start + frozenMs.coerceAtLeast(0)))
            .also { record = it }
    }

    private suspend fun handle(command: TimerCommand, now: Moment, alarmObservedUntil: Long) {
        when (command) {
            is TimerCommand.Start -> start(command, now)
            is TimerCommand.Pause -> current(command.sessionId, command.generation)?.let {
                if (it.active?.state == TimerState.RUNNING) pause(it, now)
            }
            is TimerCommand.Resume -> current(command.sessionId, command.generation)?.let {
                if (it.active?.state == TimerState.PAUSED) resume(it, now)
            }
            is TimerCommand.Skip -> current(command.sessionId, command.generation)?.let {
                if (it.active?.state == TimerState.RUNNING || it.active?.state == TimerState.PAUSED) {
                    completeInterval(it, now, IntervalResult.SKIPPED)
                }
            }
            is TimerCommand.End -> record?.takeIf { it.session.id == command.sessionId && it.active != null }
                ?.let { finish(it, now, EndReason.USER) }
            is TimerCommand.Next -> current(command.sessionId, command.generation)?.let {
                if (it.active?.state == TimerState.WAITING) {
                    commit(openInterval(settleWait(it, now.mono), now), now)
                    stopPlaying()
                }
            }
            is TimerCommand.StopAlarm -> silence(command.token, now, alarmObservedUntil)
            is TimerCommand.AlarmFinished -> silence(command.token, now, alarmObservedUntil)
            TimerCommand.Tick -> record?.let {
                val active = it.active
                if (active != null && now.mono - active.checkpointMono >= CHECKPOINT_INTERVAL_MS) {
                    commit(it, now)
                }
            }
            TimerCommand.ReviewResolved -> if (record?.session?.status == SessionStatus.REVIEW) {
                val saved = store.loadTimer()
                if (saved?.session?.id != record?.session?.id || saved?.session?.status != SessionStatus.REVIEW) {
                    record = saved
                    stopPlaying()
                }
            }
            TimerCommand.Recover, TimerCommand.Retry -> Unit
        }
    }

    private fun current(sessionId: Long, generation: Long): TimerRecord? =
        record?.takeIf { it.session.id == sessionId && it.active?.generation == generation }

    private suspend fun advance(now: Moment, alarmObservedUntil: Long) {
        val current = record
        val active = current?.active
        if (active?.state == TimerState.RUNNING && elapsed(current, now.mono) >= checkNotNull(current.openLog).plannedMs) {
            completeInterval(current, now, IntervalResult.COMPLETED)
        }
        val pending = playing
        if (pending != null && pending.deadline <= now.mono) silence(pending.token, now, alarmObservedUntil)
    }

    private suspend fun start(command: TimerCommand.Start, now: Moment) {
        if (record != null || command.config.plan.validationError() != null) return
        val input = command.config
        val config = input.copy(plan = input.plan.copy(steps = input.plan.steps.map { step ->
            step.copy(title = step.title.takeUnless(String::isBlank).orEmpty())
        }))
        val plan = config.plan
        val totals = plan.totals()
        val session = Session(
            presetId = command.presetId,
            title = config.presetName?.takeIf(String::isNotBlank)?.take(100)
                ?: plan.steps.firstOrNull { it.kind == Kind.WORK }?.title?.takeIf(String::isNotBlank)?.take(100)
                ?: "作業記録",
            config = config,
            startedAt = now.wall,
            plannedWorkMs = totals.workSec?.times(1000L),
            plannedRestMs = totals.restSec?.times(1000L),
        )
        val active = ActiveTimer(bootCount = clock.bootCount())
        record = store.begin(checkpoint(openInterval(TimerRecord(session, active, null), now), now))
    }

    private suspend fun pause(current: TimerRecord, now: Moment) {
        val active = checkNotNull(current.active)
        commit(
            current.copy(active = active.copy(
                state = TimerState.PAUSED,
                generation = active.generation + 1,
                accumulatedMs = elapsed(current, now.mono),
                runStartMono = null,
                stateStartMono = now.mono,
            )),
            now,
        )
    }

    private suspend fun resume(current: TimerRecord, now: Moment) {
        val active = checkNotNull(current.active)
        commit(
            current.copy(active = active.copy(
                state = TimerState.RUNNING,
                generation = active.generation + 1,
                accumulatedPausedMs = paused(current, now.mono),
                runStartMono = now.mono,
                stateStartMono = null,
            )),
            now,
        )
    }

    private suspend fun completeInterval(
        current: TimerRecord,
        now: Moment,
        result: IntervalResult,
        recovering: Boolean = false,
    ) {
        val active = checkNotNull(current.active)
        val (session, log) = closeInterval(current, now, result)
        val plan = session.config.plan
        val next = plan.next(active.cursor)
        val cycleCompleted = (next == null || next.cycle != active.cycleNo) &&
            active.allCompletedInCycle && result == IntervalResult.COMPLETED
        val updatedSession = session.copy(completedCycles = session.completedCycles + (if (cycleCompleted) 1 else 0))
        val generation = active.generation + 1
        if (next == null) {
            val review = asReview(updatedSession, now, EndReason.AUTO)
            commit(review, now, log)
            stopPlaying()
            if (!recovering) play(review.session, generation, review.session.config.settings.finishSound, now)
            return
        }

        val settings = session.config.settings
        val sound = if (log.kind == Kind.WORK) settings.workSound else settings.restSound
        val audible = result == IntervalResult.COMPLETED && !recovering && canAlert(session.config, sound)
        val deadline = if (audible) now.mono + settings.alarmDurationSec * 1000L else null
        val phase = when {
            recovering -> TimerState.WAITING
            result == IntervalResult.SKIPPED -> TimerState.RUNNING
            settings.transitionMode == TransitionMode.MANUAL -> TimerState.WAITING
            settings.transitionMode == TransitionMode.AFTER_ALARM && deadline != null -> TimerState.ALARM
            else -> TimerState.RUNNING
        }
        val upcoming = ActiveTimer(
            sessionId = session.id,
            state = phase,
            cycleNo = next.cycle,
            stepIndex = next.index,
            ordinal = active.ordinal + 1,
            generation = generation,
            bootCount = active.bootCount,
            stateStartMono = now.mono,
            alarmDeadlineMono = deadline.takeIf { phase != TimerState.RUNNING },
            allCompletedInCycle = next.cycle != active.cycleNo ||
                (active.allCompletedInCycle && result == IntervalResult.COMPLETED),
        )
        val transition = TimerRecord(updatedSession, upcoming, null)
        commit(if (phase == TimerState.RUNNING) openInterval(transition, now) else transition, now, log)
        stopPlaying()
        if (audible) play(updatedSession, generation, sound, now)
    }

    private fun openInterval(current: TimerRecord, now: Moment): TimerRecord {
        val active = checkNotNull(current.active)
        val step = current.session.config.plan.steps[active.stepIndex]
        val nextActive = active.copy(
            state = TimerState.RUNNING,
            runStartMono = now.mono,
            stateStartMono = null,
            alarmDeadlineMono = null,
        )
        return current.copy(
            active = nextActive,
            openLog = IntervalLog(
                sessionId = current.session.id,
                ordinal = active.ordinal,
                cycleNo = active.cycleNo,
                stepIndex = active.stepIndex,
                kind = step.kind,
                title = step.title,
                plannedMs = step.durationMs,
                startedAt = now.wall,
            ),
        )
    }

    private fun closeInterval(
        current: TimerRecord,
        now: Moment,
        result: IntervalResult,
    ): Pair<Session, IntervalLog> {
        val baseLog = checkNotNull(current.openLog)
        val active = checkNotNull(current.active)
        val actual = when (result) {
            IntervalResult.COMPLETED -> baseLog.plannedMs
            IntervalResult.INTERRUPTED -> active.checkpointActualMs
            else -> elapsed(current, now.mono)
        }
        val pausedMs = if (result == IntervalResult.INTERRUPTED) active.checkpointPausedMs else paused(current, now.mono)
        val log = baseLog.copy(endedAt = now.wall, actualMs = actual, pausedMs = pausedMs, result = result)
        val session = current.session
        return session.copy(
            measuredWorkMs = session.measuredWorkMs + (if (log.kind == Kind.WORK) actual else 0),
            measuredRestMs = session.measuredRestMs + (if (log.kind == Kind.REST) actual else 0),
            pausedMs = session.pausedMs + pausedMs,
            clockAnomaly = session.clockAnomaly || log.startedAt > now.wall || active.checkpointWall > now.wall,
        ) to log
    }

    private suspend fun finish(current: TimerRecord, now: Moment, reason: EndReason) {
        val interrupted = reason == EndReason.INTERRUPTED
        if (current.openLog != null) {
            val result = if (interrupted) IntervalResult.INTERRUPTED else IntervalResult.ENDED
            val (session, log) = closeInterval(current, now, result)
            commit(asReview(session, now, reason), now, log)
        } else {
            val active = checkNotNull(current.active)
            val session = settleWait(current, now.mono).session
            val checked = session.copy(clockAnomaly = session.clockAnomaly || now.wall < active.checkpointWall)
            commit(asReview(checked, now, reason), now)
        }
        stopPlaying()
    }

    private fun asReview(session: Session, now: Moment, reason: EndReason): TimerRecord =
        TimerRecord(
            session.copy(
                status = SessionStatus.REVIEW,
                endReason = reason,
                endedAt = now.wall,
                clockAnomaly = session.clockAnomaly || now.wall < session.startedAt,
            ),
            null,
            null,
        )

    private suspend fun silence(token: AlarmToken, now: Moment, observedUntil: Long = now.mono) {
        if (playing?.token != token) return
        val current = record
        val active = current?.active
        if (active?.alarmDeadlineMono != null) {
            val waiting = settleWait(current, observedUntil)
            val nextActive = checkNotNull(waiting.active).copy(stateStartMono = now.mono, alarmDeadlineMono = null)
            val updated = waiting.copy(active = nextActive)
            commit(if (active.state == TimerState.ALARM) openInterval(updated, now) else updated, now)
        }
        stopPlaying()
    }

    private suspend fun play(session: Session, generation: Long, sound: Sound, now: Moment) {
        if (!canAlert(session.config, sound)) return
        val settings = session.config.settings
        val token = AlarmToken(session.id, generation)
        val durationMs = settings.alarmDurationSec * 1000L
        playing = Playing(token, now.mono + durationMs)
        if (runCatching { alarm.play(token, sound, durationMs, settings.volumePercent, settings.vibration) }.isFailure) {
            silence(token, now)
        }
    }

    private fun stopPlaying() {
        val pending = playing ?: return
        playing = null
        runCatching { alarm.stop(pending.token) }
    }

    private suspend fun restore(now: Moment) {
        val saved = store.loadTimer() ?: return
        val active = saved.active
        if (active == null) {
            record = saved
            return
        }
        val boot = clock.bootCount()
        if (boot == null || active.bootCount != boot || now.mono < active.checkpointMono) {
            finish(saved, Moment(active.checkpointMono, now.wall), EndReason.INTERRUPTED)
            return
        }
        when {
            active.state == TimerState.RUNNING && elapsed(saved, now.mono) >= checkNotNull(saved.openLog).plannedMs ->
                completeInterval(saved, now, IntervalResult.COMPLETED, recovering = true)
            active.state == TimerState.ALARM || active.alarmDeadlineMono != null -> {
                val settled = settleWait(saved, now.mono)
                commit(settled.copy(active = active.copy(
                    state = TimerState.WAITING,
                    generation = active.generation + 1,
                    stateStartMono = now.mono,
                    alarmDeadlineMono = null,
                )), now)
            }
            else -> record = saved
        }
    }

    private suspend fun commit(next: TimerRecord, now: Moment, closedLog: IntervalLog? = null) {
        val checked = checkpoint(next, now)
        store.commit(checked, closedLog)
        record = checked
    }

    private fun checkpoint(current: TimerRecord, now: Moment): TimerRecord {
        val active = current.active
        val waits = settleWait(current, now.mono).session
        val checkpoint = active?.copy(
            checkpointMono = now.mono,
            checkpointWall = now.wall,
            checkpointActualMs = elapsed(current, now.mono),
            checkpointPausedMs = paused(current, now.mono),
            checkpointAlarmWaitMs = waits.alarmWaitMs,
            checkpointManualWaitMs = waits.manualWaitMs,
        )
        val session = current.session.copy(
            updatedAt = now.wall,
            clockAnomaly = current.session.clockAnomaly || (active != null && now.wall < active.checkpointWall),
        )
        return current.copy(session = session, active = checkpoint)
    }

    private fun settleWait(current: TimerRecord, mono: Long): TimerRecord {
        val active = current.active ?: return current
        val start = active.stateStartMono ?: return current
        if (active.state != TimerState.WAITING && active.state != TimerState.ALARM) return current
        val soundUntil = active.alarmDeadlineMono?.coerceAtMost(mono) ?: start
        val soundMs = (soundUntil - start).coerceAtLeast(0)
        val manualMs = if (active.state == TimerState.WAITING) (mono - soundUntil).coerceAtLeast(0) else 0
        return current.copy(session = current.session.copy(
            alarmWaitMs = current.session.alarmWaitMs + soundMs,
            manualWaitMs = current.session.manualWaitMs + manualMs,
        ))
    }

    private fun elapsed(current: TimerRecord, mono: Long): Long {
        val active = current.active ?: return 0
        val log = current.openLog ?: return 0
        val running = active.runStartMono?.let { (mono - it).coerceAtLeast(0) } ?: 0L
        return (active.accumulatedMs + running).coerceIn(0, log.plannedMs)
    }

    private fun paused(current: TimerRecord, mono: Long): Long {
        val active = current.active ?: return 0
        if (active.state != TimerState.PAUSED) return active.accumulatedPausedMs
        return active.accumulatedPausedMs + (mono - checkNotNull(active.stateStartMono)).coerceAtLeast(0)
    }

    private fun publish(now: Moment, error: String? = null) {
        val current = record
        val active = current?.active
        if (active == null) {
            mutableState.value = TimerUiState(
                state = if (current == null) TimerState.IDLE else TimerState.REVIEW,
                sessionId = current?.session?.id,
                totalWorkMs = current?.session?.measuredWorkMs ?: 0,
                alarmToken = playing?.token.takeIf { error == null },
                error = error,
            )
            return
        }
        val plan = current.session.config.plan
        val step = plan.steps[active.stepIndex]
        val elapsedMs = elapsed(current, now.mono)
        val duration = current.openLog?.plannedMs ?: 0L
        val next = if (current.openLog == null) active.cursor else plan.next(active.cursor)
        mutableState.value = TimerUiState(
            state = active.state,
            sessionId = current.session.id,
            generation = active.generation,
            cycleNo = active.cycleNo,
            stepIndex = active.stepIndex,
            repeatCount = plan.repeatCount,
            currentStep = step,
            durationMs = duration,
            elapsedMs = elapsedMs,
            remainingMs = duration - elapsedMs,
            nextStep = next?.let { plan.steps[it.index] },
            totalWorkMs = current.session.measuredWorkMs + (if (step.kind == Kind.WORK) elapsedMs else 0),
            estimatedEndAt = if (error == null) estimateEnd(current, now, elapsedMs) else null,
            alarmToken = playing?.token.takeIf { error == null },
            error = error,
        )
    }

    private fun estimateEnd(current: TimerRecord, now: Moment, elapsedMs: Long): Long? {
        val active = checkNotNull(current.active)
        val config = current.session.config
        val plan = config.plan
        val repeats = plan.repeatCount ?: return null
        val settings = config.settings
        if (settings.transitionMode == TransitionMode.MANUAL ||
            (active.state != TimerState.RUNNING && active.state != TimerState.ALARM)
        ) return null

        fun plannedStepMillis(step: Step): Long {
            val sound = if (step.kind == Kind.WORK) settings.workSound else settings.restSound
            val wait = settings.transitionMode == TransitionMode.AFTER_ALARM && canAlert(config, sound)
            return step.durationMs + (if (wait) settings.alarmDurationSec * 1000L else 0L)
        }

        val finalSize = plan.stepCount(repeats.toLong())
        val currentSize = plan.stepCount(active.cycleNo)
        val remainingCurrent = plan.steps.subList(active.stepIndex, currentSize).sumOf(::plannedStepMillis)
        val fullCycles = (repeats - active.cycleNo - 1).coerceAtLeast(0)
        val laterFinal = if (active.cycleNo < repeats) plan.steps.take(finalSize).sumOf(::plannedStepMillis) else 0L
        val finalStep = plan.steps[(if (finalSize == 0) plan.steps.size else finalSize) - 1]
        val excludedFinalWait = plannedStepMillis(finalStep) - finalStep.durationMs
        val pending = active.alarmDeadlineMono?.let { (it - now.mono).coerceAtLeast(0) } ?: 0L
        return now.wall + remainingCurrent + fullCycles * plan.steps.sumOf(::plannedStepMillis) +
            laterFinal - excludedFinalWait - elapsedMs + pending
    }

    private val ActiveTimer.cursor get() = Cursor(cycleNo, stepIndex)

    private fun Plan.stepCount(cycle: Long): Int =
        if (omitFinalRest && repeatCount?.toLong() == cycle) steps.indexOfLast { it.kind == Kind.WORK } + 1
        else steps.size

    private fun Plan.next(cursor: Cursor): Cursor? {
        if (cursor.index + 1 < stepCount(cursor.cycle)) return cursor.copy(index = cursor.index + 1)
        val nextCycle = cursor.cycle + 1
        if (repeatCount != null && nextCycle > repeatCount) return null
        return if (stepCount(nextCycle) > 0) Cursor(nextCycle, 0) else null
    }

    private val Step.durationMs get() = durationSec * 1000L

    private fun canAlert(config: Config, sound: Sound): Boolean = config.settings.vibration ||
        (config.settings.volumePercent > 0 && sound.kind != SoundKind.SILENT)

    private companion object {
        const val CHECKPOINT_INTERVAL_MS = 30_000L
    }
}
