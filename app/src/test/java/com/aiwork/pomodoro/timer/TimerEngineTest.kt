package com.aiwork.pomodoro.timer

import com.aiwork.pomodoro.model.AppSettings
import com.aiwork.pomodoro.model.Config
import com.aiwork.pomodoro.model.EndReason
import com.aiwork.pomodoro.model.IntervalLog
import com.aiwork.pomodoro.model.IntervalResult
import com.aiwork.pomodoro.model.Kind
import com.aiwork.pomodoro.model.Plan
import com.aiwork.pomodoro.model.Sound
import com.aiwork.pomodoro.model.SoundKind
import com.aiwork.pomodoro.model.Step
import com.aiwork.pomodoro.model.TimerRecord
import com.aiwork.pomodoro.model.TimerState
import com.aiwork.pomodoro.model.TimerStore
import com.aiwork.pomodoro.model.TransitionMode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TimerEngineTest {
    @Test
    fun planValidationAndTotalsCoverTheDocumentedBounds() {
        val work = Step(Kind.WORK, 3_000)
        val rest = Step(Kind.REST, 600)
        assertEquals(18_000L, Plan(listOf(work, rest), 5, false).totals().totalSec)
        assertEquals(17_400L, Plan(listOf(work, rest), 5, true).totals().totalSec)
        assertNull(Plan(listOf(work, rest), null, false).totals().totalSec)
        assertNull(Plan(List(50) { Step(Kind.WORK, 59_999) }, 999, false).validationError())
        assertNull(Plan(listOf(Step(Kind.WORK, 1)), 1, false).validationError())
        assertNotNull(Plan(listOf(Step(Kind.WORK, 0)), 1, false).validationError())
        assertNotNull(Plan(listOf(Step(Kind.WORK, 60_000)), 1, false).validationError())
        assertNotNull(Plan(List(51) { work }, 1, false).validationError())
        assertNotNull(Plan(emptyList(), 1, false).validationError())
        assertNotNull(Plan(listOf(work), 0, false).validationError())
        assertNotNull(Plan(listOf(work), 1000, false).validationError())
        assertNotNull(Plan(listOf(rest), 1, true).validationError())
    }

    @Test
    fun pauseCheckpointAndResumeExcludePausedTime() = runBlocking {
        val fixture = Fixture()
        fixture.start(listOf(Step(Kind.WORK, 25)))
        fixture.clock.advance(10_000)
        fixture.engine.dispatch(TimerCommand.Pause(fixture.id, fixture.ui.generation))
        assertEquals(TimerState.PAUSED, fixture.ui.state)
        assertEquals(15_000L, fixture.ui.remainingMs)
        fixture.advance(30_000)
        assertEquals(30_000L, fixture.store.record?.active?.checkpointPausedMs)
        assertEquals(15_000L, fixture.ui.remainingMs)
        fixture.engine.dispatch(TimerCommand.Resume(fixture.id, fixture.ui.generation))
        fixture.advance(15_000)
        assertEquals(TimerState.REVIEW, fixture.ui.state)
        assertEquals(25_000L, fixture.store.record?.session?.measuredWorkMs)
        assertEquals(30_000L, fixture.store.record?.session?.pausedMs)
        assertEquals(30_000L, fixture.store.logs.single().pausedMs)
        assertEquals(listOf(SoundKind.BUILTIN_2), fixture.alarm.sounds)
    }

    @Test
    fun naturalDeadlineWinsOverOldPauseAndSkip() = runBlocking {
        val fixture = Fixture()
        fixture.start(listOf(Step(Kind.WORK, 1), Step(Kind.REST, 5)), mode = TransitionMode.IMMEDIATE)
        val oldGeneration = fixture.ui.generation
        fixture.clock.advance(3_000)
        fixture.engine.dispatch(TimerCommand.Pause(fixture.id, oldGeneration))
        fixture.engine.dispatch(TimerCommand.Skip(fixture.id, oldGeneration))
        assertEquals(TimerState.RUNNING, fixture.ui.state)
        assertEquals(Kind.REST, fixture.ui.currentStep?.kind)
        assertEquals(5_000L, fixture.ui.remainingMs)
        assertEquals(1_000L, fixture.store.logs.single().actualMs)
        assertEquals(IntervalResult.COMPLETED, fixture.store.logs.single().result)
    }

    @Test
    fun skipsRecordElapsedAndOnlyFinalSkipAlerts() = runBlocking {
        val fixture = Fixture()
        fixture.start(listOf(Step(Kind.WORK, 75), Step(Kind.REST, 20)), mode = TransitionMode.MANUAL)
        fixture.advance(10_000)
        fixture.engine.dispatch(TimerCommand.Skip(fixture.id, fixture.ui.generation))
        assertEquals(TimerState.RUNNING, fixture.ui.state)
        assertEquals(Kind.REST, fixture.ui.currentStep?.kind)
        assertTrue(fixture.alarm.sounds.isEmpty())
        fixture.advance(1_000)
        fixture.engine.dispatch(TimerCommand.Skip(fixture.id, fixture.ui.generation))
        assertEquals(TimerState.REVIEW, fixture.ui.state)
        assertEquals(listOf(10_000L, 1_000L), fixture.store.logs.map { it.actualMs })
        assertTrue(fixture.store.logs.all { it.result == IntervalResult.SKIPPED })
        assertEquals(0L, fixture.store.record?.session?.completedCycles)
        assertEquals(listOf(SoundKind.BUILTIN_2), fixture.alarm.sounds)
    }

    @Test
    fun manualModeSeparatesAlarmAndButtonWaits() = runBlocking {
        val fixture = Fixture()
        fixture.start(listOf(Step(Kind.WORK, 1), Step(Kind.REST, 2)), mode = TransitionMode.MANUAL)
        fixture.advance(1_000)
        assertEquals(TimerState.WAITING, fixture.ui.state)
        assertNull(fixture.ui.estimatedEndAt)
        fixture.advance(2_000)
        fixture.engine.dispatch(TimerCommand.StopAlarm(checkNotNull(fixture.ui.alarmToken)))
        fixture.advance(4_000)
        fixture.engine.dispatch(TimerCommand.Next(fixture.id, fixture.ui.generation))
        fixture.advance(2_000)
        assertEquals(2_000L, fixture.store.record?.session?.alarmWaitMs)
        assertEquals(4_000L, fixture.store.record?.session?.manualWaitMs)
        assertEquals(1_000L, fixture.store.record?.session?.measuredWorkMs)
        assertEquals(2_000L, fixture.store.record?.session?.measuredRestMs)
    }

    @Test
    fun afterAlarmEstimatesWaitAndStartsAtTheActualTransition() = runBlocking {
        val fixture = Fixture()
        fixture.start(listOf(Step(Kind.WORK, 1), Step(Kind.REST, 2)))
        assertEquals(fixture.clock.wall + 8_000, fixture.ui.estimatedEndAt)
        fixture.advance(1_000)
        val alarmToken = checkNotNull(fixture.ui.alarmToken)
        assertEquals(TimerState.ALARM, fixture.ui.state)
        assertEquals(fixture.clock.wall + 7_000, fixture.ui.estimatedEndAt)
        fixture.advance(6_000)
        assertEquals(TimerState.RUNNING, fixture.ui.state)
        assertEquals(2_000L, fixture.ui.remainingMs)
        assertEquals(5_000L, fixture.store.record?.session?.alarmWaitMs)
        fixture.engine.dispatch(TimerCommand.AlarmFinished(alarmToken))
        assertEquals(TimerState.RUNNING, fixture.ui.state)
        fixture.advance(2_000)
        assertEquals(listOf(SoundKind.BUILTIN_1, SoundKind.BUILTIN_2), fixture.alarm.sounds)
    }

    @Test
    fun allTrailingRestStepsAreOmittedOnlyOnFinalCycle() = runBlocking {
        val fixture = Fixture()
        val steps = listOf(Step(Kind.REST, 1), Step(Kind.WORK, 1), Step(Kind.REST, 1), Step(Kind.REST, 1))
        fixture.start(steps, repeats = 2, omitFinalRest = true, quiet = true)
        repeat(6) { fixture.advance(1_000) }
        assertEquals(TimerState.REVIEW, fixture.ui.state)
        assertEquals(listOf(0, 1, 2, 3, 0, 1), fixture.store.logs.map { it.stepIndex })
        assertEquals(2L, fixture.store.record?.session?.completedCycles)
        assertEquals(4_000L, fixture.store.record?.session?.plannedRestMs)
    }

    @Test
    fun infinitePlanUsesASnapshotAndNoPrecomputedCycles() = runBlocking {
        val fixture = Fixture()
        val steps = mutableListOf(Step(Kind.WORK, 1, "前の内容"))
        fixture.start(steps, repeats = null, quiet = true)
        steps[0] = Step(Kind.REST, 10)
        repeat(3) { fixture.advance(1_000) }
        assertEquals(4L, fixture.ui.cycleNo)
        assertEquals("前の内容", fixture.ui.currentStep?.title)
        assertNull(fixture.ui.estimatedEndAt)
        assertNull(fixture.store.record?.session?.plannedWorkMs)
        assertEquals(3L, fixture.store.record?.session?.completedCycles)
    }

    @Test
    fun newerAlarmReplacesOlderAlarmAndOldCallbacksAreIgnored() = runBlocking {
        val fixture = Fixture()
        fixture.start(
            listOf(Step(Kind.WORK, 1), Step(Kind.REST, 1), Step(Kind.WORK, 10)),
            mode = TransitionMode.IMMEDIATE,
        )
        fixture.advance(1_000)
        val oldToken = checkNotNull(fixture.ui.alarmToken)
        fixture.advance(1_000)
        val newToken = checkNotNull(fixture.ui.alarmToken)
        fixture.engine.dispatch(TimerCommand.AlarmFinished(oldToken))
        assertEquals(newToken, fixture.ui.alarmToken)
        assertEquals(listOf(oldToken), fixture.alarm.stopped)
    }

    @Test
    fun sameBootRecoveryAfterDeadlineStartsWaitingWithoutPlayingOldAudio() = runBlocking {
        val fixture = Fixture()
        fixture.start(listOf(Step(Kind.WORK, 5), Step(Kind.REST, 1)), mode = TransitionMode.IMMEDIATE)
        fixture.clock.advance(2_000)
        fixture.recover()
        assertEquals(3_000L, fixture.ui.remainingMs)
        fixture.clock.advance(9_000)
        fixture.recover()
        assertEquals(TimerState.WAITING, fixture.ui.state)
        assertEquals(1, fixture.store.logs.size)
        assertTrue(fixture.alarm.sounds.isEmpty())
        fixture.engine.dispatch(TimerCommand.Recover)
        assertEquals(1, fixture.store.logs.size)
        fixture.engine.dispatch(TimerCommand.Next(fixture.id, fixture.ui.generation))
        assertEquals(1_000L, fixture.ui.remainingMs)
    }

    @Test
    fun rebootReviewKeepsOnlyObservedIntervalTime() = runBlocking {
        val fixture = Fixture()
        fixture.start(listOf(Step(Kind.WORK, 70)))
        fixture.advance(32_000)
        fixture.clock.boot += 1
        fixture.clock.mono = 5_000
        fixture.recover()
        assertEquals(TimerState.REVIEW, fixture.ui.state)
        assertEquals(32_000L, fixture.store.record?.session?.measuredWorkMs)
        assertEquals(EndReason.INTERRUPTED, fixture.store.record?.session?.endReason)
        assertEquals(IntervalResult.INTERRUPTED, fixture.store.logs.single().result)
        assertFalse(fixture.ui.alarmPlaying)
    }

    @Test
    fun databaseFailureFreezesElapsedAndKeepsTransitionsAtomic() = runBlocking {
        val fixture = Fixture()
        fixture.start(listOf(Step(Kind.WORK, 60)))
        fixture.clock.advance(10_000)
        fixture.store.rejectWrites = true
        fixture.engine.dispatch(TimerCommand.Pause(fixture.id, fixture.ui.generation))
        assertNotNull(fixture.ui.error)
        assertEquals(10_000L, fixture.ui.elapsedMs)
        fixture.advance(40_000)
        assertEquals(10_000L, fixture.ui.elapsedMs)
        fixture.store.rejectWrites = false
        fixture.engine.dispatch(TimerCommand.Retry)
        assertEquals(TimerState.PAUSED, fixture.ui.state)
        assertEquals(10_000L, fixture.ui.elapsedMs)
        assertTrue(fixture.store.logs.isEmpty())
        assertNull(fixture.ui.error)
    }

    @Test
    fun cancellationAfterCommitStillPublishesThePersistedState() = runBlocking {
        val fixture = Fixture()
        fixture.start(listOf(Step(Kind.WORK, 60)))
        val committed = CompletableDeferred<Unit>()
        val finishCommit = CompletableDeferred<Unit>()
        fixture.store.afterCommit = {
            committed.complete(Unit)
            finishCommit.await()
        }

        val command = launch { fixture.engine.dispatch(TimerCommand.Pause(fixture.id, fixture.ui.generation)) }
        committed.await()
        command.cancel()
        finishCommit.complete(Unit)
        command.join()

        assertEquals(TimerState.PAUSED, fixture.store.record?.active?.state)
        assertEquals(TimerState.PAUSED, fixture.ui.state)
    }

    @Test
    fun backwardWallClockDoesNotAffectMonotonicTime() = runBlocking {
        val fixture = Fixture()
        fixture.start(listOf(Step(Kind.WORK, 60)))
        fixture.clock.wall -= 7_200_000
        fixture.advance(3_000)
        assertEquals(57_000L, fixture.ui.remainingMs)
        fixture.engine.dispatch(TimerCommand.End(fixture.id))
        assertEquals(3_000L, fixture.store.record?.session?.measuredWorkMs)
        assertEquals(true, fixture.store.record?.session?.clockAnomaly)
        assertEquals(EndReason.USER, fixture.store.record?.session?.endReason)
        assertFalse(fixture.ui.alarmPlaying)
    }

    private class Fixture {
        val clock = FakeClock()
        val store = FakeStore()
        val alarm = FakeAlarm()
        var engine = TimerEngine(clock, store, alarm)
            private set
        val ui get() = engine.state.value
        val id get() = checkNotNull(ui.sessionId)

        suspend fun start(
            steps: List<Step>,
            repeats: Int? = 1,
            omitFinalRest: Boolean = false,
            mode: TransitionMode = TransitionMode.AFTER_ALARM,
            quiet: Boolean = false,
        ) {
            val settings = AppSettings(transitionMode = mode, volumePercent = if (quiet) 0 else 70)
            engine.dispatch(TimerCommand.Start(Config(Plan(steps, repeats, omitFinalRest), settings)))
            assertEquals(TimerState.RUNNING, ui.state)
        }

        suspend fun advance(ms: Long) {
            clock.advance(ms)
            engine.dispatch(TimerCommand.Tick)
        }

        suspend fun recover() {
            engine = TimerEngine(clock, store, alarm)
            engine.dispatch(TimerCommand.Recover)
        }
    }

    private class FakeClock : Clock {
        var mono = 1_000L
        var wall = 1_796_000_000_000L
        var boot = 1
        override fun monoMs() = mono
        override fun wallMs() = wall
        override fun bootCount() = boot
        fun advance(ms: Long) {
            mono += ms
            wall += ms
        }
    }

    private class FakeStore : TimerStore {
        var record: TimerRecord? = null
        val logs = mutableListOf<IntervalLog>()
        var rejectWrites = false
        var afterCommit: (suspend () -> Unit)? = null

        override suspend fun loadTimer() = record

        override suspend fun begin(record: TimerRecord): TimerRecord {
            check(!rejectWrites)
            val id = 1L
            return record.copy(
                session = record.session.copy(id = id),
                active = record.active?.copy(sessionId = id),
                openLog = record.openLog?.copy(sessionId = id),
            ).also { this.record = it }
        }

        override suspend fun commit(record: TimerRecord, closedLog: IntervalLog?) {
            check(!rejectWrites)
            this.record = record
            if (closedLog != null) logs.add(closedLog)
            afterCommit?.invoke()
        }
    }

    private class FakeAlarm : AlarmOutput {
        val sounds = mutableListOf<SoundKind>()
        val stopped = mutableListOf<AlarmToken>()
        override fun play(token: AlarmToken, sound: Sound, durationMs: Long, volumePercent: Int, vibration: Boolean) {
            sounds.add(sound.kind)
        }
        override fun stop(token: AlarmToken) {
            stopped.add(token)
        }
    }
}
