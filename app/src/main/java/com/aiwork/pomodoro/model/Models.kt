package com.aiwork.pomodoro.model

import java.time.LocalDate
import java.util.Locale
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
enum class Kind(val label: String) { WORK("作業"), REST("休憩") }

@Serializable
data class Step(val kind: Kind, val durationSec: Int, @SerialName("memo") val title: String = "")

@Serializable
data class Plan(val steps: List<Step>, val repeatCount: Int?, val omitFinalRest: Boolean) {
    fun validationError(): String? = when {
        steps.size !in 1..50 -> "区間を1〜50件にしてください"
        steps.any { it.durationSec !in 1..59_999 || it.title.length > 200 } -> "区間の時間またはタイトルを確認してください"
        repeatCount != null && repeatCount !in 1..999 -> "周回数を1〜999にしてください"
        repeatCount == 1 && omitFinalRest && steps.all { it.kind == Kind.REST } -> "最後の休憩を省略すると実行する区間がありません"
        else -> null
    }

    fun totals(): PlanTotals {
        val work = steps.filter { it.kind == Kind.WORK }.sumOf { it.durationSec.toLong() }
        val rest = steps.filter { it.kind == Kind.REST }.sumOf { it.durationSec.toLong() }
        val cycles = repeatCount ?: return PlanTotals(work + rest, null, null, null)
        val omitted = if (omitFinalRest) steps.takeLastWhile { it.kind == Kind.REST }.sumOf { it.durationSec.toLong() } else 0L
        return PlanTotals(work + rest, work * cycles, rest * cycles - omitted, (work + rest) * cycles - omitted)
    }

    fun toDraft(presetId: Long? = null) = SetupDraft(
        steps = steps.map { DraftStep(it.kind, (it.durationSec / 60).toString(), (it.durationSec % 60).toString().padStart(2, '0'), it.title) },
        repeats = (repeatCount ?: 4).toString(),
        infinite = repeatCount == null,
        omitFinalRest = omitFinalRest,
        presetId = presetId,
    ).withDefaultTitles()
}

data class PlanTotals(val perCycleSec: Long, val workSec: Long?, val restSec: Long?, val totalSec: Long?)

@Serializable
data class DraftStep(
    val kind: Kind = Kind.WORK,
    val minutes: String = "25",
    val seconds: String = "00",
    @SerialName("memo") val title: String = "",
) {
    fun toStep(): Step? {
        val min = minutes.toIntOrNull()?.takeIf { it in 0..999 } ?: return null
        val sec = seconds.toIntOrNull()?.takeIf { it in 0..59 } ?: return null
        val duration = min * 60 + sec
        return if (duration > 0 && title.length <= 200) Step(kind, duration, title.trim()) else null
    }
}

@Serializable
data class SetupDraft(
    val steps: List<DraftStep> = listOf(DraftStep(title = "作業1"), DraftStep(Kind.REST, "5", title = "休憩1")),
    val repeats: String = "4",
    val infinite: Boolean = false,
    val omitFinalRest: Boolean = false,
    val presetId: Long? = null,
) {
    fun withDefaultTitles(): SetupDraft {
        val counts = mutableMapOf<Kind, Int>()
        return copy(steps = steps.map { step ->
            val number = counts.getOrDefault(step.kind, 0) + 1
            counts[step.kind] = number
            if (step.title.isBlank()) step.copy(title = "${step.kind.label}$number") else step
        })
    }

    fun toPlan(): Plan? {
        val count = if (infinite) null else repeats.toIntOrNull() ?: return null
        return Plan(withDefaultTitles().steps.map { it.toStep() ?: return null }, count, !infinite && omitFinalRest)
            .takeIf { it.validationError() == null }
    }
}

@Serializable
data class Preset(val id: Long, val name: String, val plan: Plan)

@Serializable
enum class ThemeMode { SYSTEM, LIGHT, DARK }

@Serializable
enum class TransitionMode(val label: String) {
    AFTER_ALARM("アラーム後に開始"), IMMEDIATE("すぐに開始"), MANUAL("手動で開始"),
}

@Serializable
enum class SoundKind { BEEP, BUILTIN_1, BUILTIN_2, DEVICE_FILE, SYSTEM_ALARM, SILENT }

@Serializable
data class Sound(val kind: SoundKind, val uri: String? = null, val title: String? = null)

@Serializable
data class AppSettings(
    val theme: ThemeMode = ThemeMode.SYSTEM,
    val keepScreenOn: Boolean = false,
    val transitionMode: TransitionMode = TransitionMode.AFTER_ALARM,
    val alarmDurationSec: Int = 5,
    val volumePercent: Int = 70,
    val vibration: Boolean = false,
    val workSound: Sound = Sound(SoundKind.BUILTIN_1),
    val restSound: Sound = Sound(SoundKind.BEEP),
    val finishSound: Sound = Sound(SoundKind.BUILTIN_2),
)

@Serializable
data class Config(val plan: Plan, val settings: AppSettings, val presetName: String? = null)

@Serializable
enum class TimerState { IDLE, RUNNING, PAUSED, ALARM, WAITING, REVIEW }

@Serializable
enum class SessionStatus { ACTIVE, REVIEW, SAVED }

@Serializable
enum class EndReason(val label: String) { AUTO("自動終了"), USER("手動終了"), INTERRUPTED("中断") }

@Serializable
enum class IntervalResult(val label: String) {
    OPEN("進行中"), COMPLETED("完了"), SKIPPED("スキップ"), ENDED("手動終了"), INTERRUPTED("中断"),
}

@Serializable
data class Session(
    val id: Long = 0,
    val presetId: Long? = null,
    val title: String,
    val config: Config,
    val startedAt: Long,
    val endedAt: Long? = null,
    val status: SessionStatus = SessionStatus.ACTIVE,
    val endReason: EndReason? = null,
    val plannedWorkMs: Long? = null,
    val plannedRestMs: Long? = null,
    val measuredWorkMs: Long = 0,
    val measuredRestMs: Long = 0,
    val editedWorkMs: Long? = null,
    val editedRestMs: Long? = null,
    val pausedMs: Long = 0,
    val alarmWaitMs: Long = 0,
    val manualWaitMs: Long = 0,
    val focusScore: Int? = null,
    val goalScore: Int? = null,
    val review: String = "",
    val completedCycles: Long = 0,
    val clockAnomaly: Boolean = false,
    val createdAt: Long = startedAt,
    val updatedAt: Long = startedAt,
    val reviewDraft: ReviewInput? = null,
) {
    val effectiveWorkMs: Long get() = editedWorkMs ?: measuredWorkMs
    val effectiveRestMs: Long get() = editedRestMs ?: measuredRestMs
}

@Serializable
data class IntervalLog(
    val sessionId: Long = 0,
    val ordinal: Long,
    val cycleNo: Long,
    val stepIndex: Int,
    val kind: Kind,
    @SerialName("memo") val title: String,
    val plannedMs: Long,
    val startedAt: Long,
    val endedAt: Long? = null,
    val actualMs: Long = 0,
    val pausedMs: Long = 0,
    val result: IntervalResult = IntervalResult.OPEN,
)

data class ActiveTimer(
    val sessionId: Long = 0,
    val state: TimerState = TimerState.RUNNING,
    val cycleNo: Long = 1,
    val stepIndex: Int = 0,
    val ordinal: Long = 0,
    val generation: Long = 0,
    val bootCount: Int? = null,
    val accumulatedMs: Long = 0,
    val accumulatedPausedMs: Long = 0,
    val runStartMono: Long? = null,
    val stateStartMono: Long? = null,
    val alarmDeadlineMono: Long? = null,
    val checkpointMono: Long = 0,
    val checkpointWall: Long = 0,
    val checkpointActualMs: Long = 0,
    val checkpointPausedMs: Long = 0,
    val checkpointAlarmWaitMs: Long = 0,
    val checkpointManualWaitMs: Long = 0,
    val allCompletedInCycle: Boolean = true,
)

data class TimerRecord(val session: Session, val active: ActiveTimer?, val openLog: IntervalLog?)

interface TimerStore {
    suspend fun loadTimer(): TimerRecord?
    suspend fun begin(record: TimerRecord): TimerRecord
    suspend fun commit(record: TimerRecord, closedLog: IntervalLog? = null)
}

@Serializable
data class ReviewInput(
    val title: String,
    val workMs: Long? = null,
    val restMs: Long? = null,
    val focusScore: Int? = null,
    val goalScore: Int? = null,
    val review: String = "",
    val workText: List<String>? = null,
    val restText: List<String>? = null,
)

data class HistoryFilter(
    val start: LocalDate? = LocalDate.now(),
    val endInclusive: LocalDate? = start,
    val query: String = "",
)

data class HistoryResult(
    val sessions: List<Session> = emptyList(),
    val stats: HistoryStats = HistoryStats(),
    val totalCount: Int = 0,
)

data class HistoryStats(
    val workMs: Long = 0,
    val restMs: Long = 0,
    val avgFocus: Double? = null,
    val avgGoal: Double? = null,
    val dailyWorkMs: Map<LocalDate, Long> = emptyMap(),
)

fun formatDuration(seconds: Long, hours: Boolean = false): String = if (hours) {
    String.format(Locale.ROOT, "%d:%02d:%02d", seconds / 3_600, seconds / 60 % 60, seconds % 60)
} else {
    String.format(Locale.ROOT, "%02d:%02d", seconds / 60, seconds % 60)
}
