package com.aiwork.pomodoro.data

import com.aiwork.pomodoro.model.ActiveTimer
import com.aiwork.pomodoro.model.AppSettings
import com.aiwork.pomodoro.model.Config
import com.aiwork.pomodoro.model.EndReason
import com.aiwork.pomodoro.model.IntervalLog
import com.aiwork.pomodoro.model.IntervalResult
import com.aiwork.pomodoro.model.Kind
import com.aiwork.pomodoro.model.Plan
import com.aiwork.pomodoro.model.Preset
import com.aiwork.pomodoro.model.ReviewInput
import com.aiwork.pomodoro.model.Session
import com.aiwork.pomodoro.model.SessionStatus
import com.aiwork.pomodoro.model.Step
import com.aiwork.pomodoro.model.TimerState
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

internal val storageJson = Json { encodeDefaults = true }

@Serializable
private data class ConfigSnapshot(
    val schemaVersion: Int,
    val steps: List<Step>,
    val repeatCount: Int?,
    val omitFinalRest: Boolean,
    val settings: AppSettings,
    val presetName: String?,
)

internal fun Config.toStorageJson(): String = storageJson.encodeToString(
    ConfigSnapshot(1, plan.steps, plan.repeatCount, plan.omitFinalRest, settings, presetName),
)

internal fun String.toConfig(): Config {
    val snapshot = storageJson.decodeFromString<ConfigSnapshot>(this)
    require(snapshot.schemaVersion == 1) { "設定のバージョンに対応していません" }
    return Config(Plan(snapshot.steps, snapshot.repeatCount, snapshot.omitFinalRest), snapshot.settings, snapshot.presetName)
}

internal fun PresetWithSteps.toModel() = Preset(
    id = preset.id,
    name = preset.name,
    plan = Plan(steps.sortedBy { it.position }.map(StepEntity::toModel), preset.repeatCount, preset.omitFinalRest),
)

internal fun StepEntity.toModel() = Step(Kind.valueOf(kind), durationSec, memo)

internal fun Step.toEntity(presetId: Long, position: Int) = StepEntity(
    presetId = presetId,
    position = position,
    kind = kind.name,
    durationSec = durationSec,
    memo = title,
)

internal fun SessionEntity.toModel() = Session(
    id = id,
    presetId = presetId,
    title = title,
    config = configJson.toConfig(),
    startedAt = startedAt,
    endedAt = endedAt,
    status = SessionStatus.valueOf(status),
    endReason = endReason?.let(EndReason::valueOf),
    plannedWorkMs = plannedWorkMs,
    plannedRestMs = plannedRestMs,
    measuredWorkMs = measuredWorkMs,
    measuredRestMs = measuredRestMs,
    editedWorkMs = editedWorkMs,
    editedRestMs = editedRestMs,
    pausedMs = pausedMs,
    alarmWaitMs = alarmWaitMs,
    manualWaitMs = manualWaitMs,
    focusScore = focusScore,
    goalScore = goalScore,
    review = review,
    completedCycles = completedCycles,
    clockAnomaly = clockAnomaly,
    createdAt = createdAt,
    updatedAt = updatedAt,
    reviewDraft = reviewDraftJson?.let { storageJson.decodeFromString<ReviewInput>(it) },
)

internal fun Session.toEntity() = SessionEntity(
    id = id,
    presetId = presetId,
    title = title,
    configJson = config.toStorageJson(),
    startedAt = startedAt,
    endedAt = endedAt,
    status = status.name,
    endReason = endReason?.name,
    plannedWorkMs = plannedWorkMs,
    plannedRestMs = plannedRestMs,
    measuredWorkMs = measuredWorkMs,
    measuredRestMs = measuredRestMs,
    editedWorkMs = editedWorkMs,
    editedRestMs = editedRestMs,
    pausedMs = pausedMs,
    alarmWaitMs = alarmWaitMs,
    manualWaitMs = manualWaitMs,
    focusScore = focusScore,
    goalScore = goalScore,
    review = review,
    completedCycles = completedCycles,
    clockAnomaly = clockAnomaly,
    createdAt = createdAt,
    updatedAt = updatedAt,
    reviewDraftJson = reviewDraft?.let { storageJson.encodeToString(it) },
)

internal fun LogEntity.toModel() = IntervalLog(
    sessionId = sessionId,
    ordinal = ordinal,
    cycleNo = cycleNo,
    stepIndex = stepIndex,
    kind = Kind.valueOf(kind),
    title = memo,
    plannedMs = plannedMs,
    startedAt = startedAt,
    endedAt = endedAt,
    actualMs = actualMs,
    pausedMs = pausedMs,
    result = IntervalResult.valueOf(result),
)

internal fun IntervalLog.toEntity(id: Long = 0) = LogEntity(
    id = id,
    sessionId = sessionId,
    ordinal = ordinal,
    cycleNo = cycleNo,
    stepIndex = stepIndex,
    kind = kind.name,
    memo = title,
    plannedMs = plannedMs,
    startedAt = startedAt,
    endedAt = endedAt,
    actualMs = actualMs,
    pausedMs = pausedMs,
    result = result.name,
)

internal fun ActiveTimerEntity.toModel() = ActiveTimer(
    sessionId = sessionId,
    state = TimerState.valueOf(state),
    cycleNo = cycleNo,
    stepIndex = stepIndex,
    ordinal = ordinal,
    generation = generation,
    bootCount = bootCount,
    accumulatedMs = accumulatedMs,
    runStartMono = runStartMono,
    stateStartMono = stateStartMono,
    alarmDeadlineMono = alarmDeadlineMono,
    checkpointMono = checkpointMono,
    checkpointWall = checkpointWall,
    checkpointActualMs = checkpointActualMs,
    checkpointPausedMs = checkpointPausedMs,
    checkpointAlarmWaitMs = checkpointAlarmWaitMs,
    checkpointManualWaitMs = checkpointManualWaitMs,
    accumulatedPausedMs = accumulatedPausedMs,
    allCompletedInCycle = allCompletedInCycle,
)

internal fun ActiveTimer.toEntity() = ActiveTimerEntity(
    sessionId = sessionId,
    state = state.name,
    cycleNo = cycleNo,
    stepIndex = stepIndex,
    ordinal = ordinal,
    generation = generation,
    bootCount = bootCount,
    accumulatedMs = accumulatedMs,
    runStartMono = runStartMono,
    stateStartMono = stateStartMono,
    alarmDeadlineMono = alarmDeadlineMono,
    checkpointMono = checkpointMono,
    checkpointWall = checkpointWall,
    checkpointActualMs = checkpointActualMs,
    checkpointPausedMs = checkpointPausedMs,
    checkpointAlarmWaitMs = checkpointAlarmWaitMs,
    checkpointManualWaitMs = checkpointManualWaitMs,
    accumulatedPausedMs = accumulatedPausedMs,
    allCompletedInCycle = allCompletedInCycle,
)
