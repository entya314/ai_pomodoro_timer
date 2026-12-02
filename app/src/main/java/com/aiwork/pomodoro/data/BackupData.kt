package com.aiwork.pomodoro.data

import android.content.Context
import android.net.Uri
import android.util.AtomicFile
import com.aiwork.pomodoro.model.AppSettings
import com.aiwork.pomodoro.model.EndReason
import com.aiwork.pomodoro.model.IntervalResult
import com.aiwork.pomodoro.model.Kind
import com.aiwork.pomodoro.model.Plan
import com.aiwork.pomodoro.model.ReviewInput
import com.aiwork.pomodoro.model.SessionStatus
import com.aiwork.pomodoro.model.SetupDraft
import com.aiwork.pomodoro.model.Sound
import com.aiwork.pomodoro.model.SoundKind
import java.io.File
import java.io.FilterInputStream
import java.io.FilterOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.time.Instant
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.decodeFromStream
import kotlinx.serialization.json.encodeToStream

private const val maxBackupBytes = 50L * 1024 * 1024
private const val maxEditedMs = 3_599_999_999_000L

@Serializable
internal data class BackupData(
    val schemaVersion: Int,
    val exportedAt: String,
    val presets: List<PresetEntity>,
    val steps: List<StepEntity>,
    val savedSessions: List<SessionEntity>,
    val logs: List<LogEntity>,
    val settings: AppSettings,
    val lastDraft: SetupDraft,
)

internal class RestoreJournal(context: Context) {
    private val journal = AtomicFile(File(context.noBackupFilesDir, "pending_restore.json"))

    fun exists(): Boolean = journal.baseFile.exists()

    fun load(): BackupData? = if (exists()) journal.openRead().use(::readBackup) else null

    fun save(data: BackupData) {
        val stream = journal.startWrite()
        try {
            writeBackup(data, stream)
            journal.finishWrite(stream)
        } catch (error: Throwable) {
            journal.failWrite(stream)
            throw error
        }
        check(exists()) { "復元データを保存できませんでした" }
    }

    fun delete() {
        journal.delete()
        check(!exists()) { "復元データの後処理ができませんでした" }
    }
}

@OptIn(ExperimentalSerializationApi::class)
internal fun writeBackup(data: BackupData, output: OutputStream) {
    val stream = LimitedBackupOutput(output).buffered()
    storageJson.encodeToStream(data, stream)
    stream.flush()
}

@OptIn(ExperimentalSerializationApi::class)
internal fun readBackup(input: InputStream): BackupData =
    storageJson.decodeFromStream<BackupData>(LimitedBackupInput(input).buffered()).also { it.validate() }

internal fun BackupData.withoutDeviceSounds() = copy(
    settings = settings.withoutDeviceSounds(),
    savedSessions = savedSessions.map { row ->
        val config = row.configJson.toConfig()
        row.copy(configJson = config.copy(settings = config.settings.withoutDeviceSounds()).toStorageJson())
    },
)

private fun AppSettings.withoutDeviceSounds() = copy(
    workSound = workSound.withoutDeviceSound(),
    restSound = restSound.withoutDeviceSound(),
    finishSound = finishSound.withoutDeviceSound(),
)

private fun Sound.withoutDeviceSound() = when (kind) {
    SoundKind.DEVICE_FILE, SoundKind.SYSTEM_ALARM -> Sound(SoundKind.BEEP)
    else -> this
}

internal fun validateSettings(settings: AppSettings) {
    require(settings.alarmDurationSec in 1..300) { "鳴動時間は1〜300秒にしてください" }
    require(settings.volumePercent in 0..100) { "音量は0〜100にしてください" }
    for (sound in listOf(settings.workSound, settings.restSound, settings.finishSound)) {
        require((sound.title?.length ?: 0) <= 1_000 && (sound.uri?.length ?: 0) <= 8_192) { "音源情報が長すぎます" }
        if (sound.kind == SoundKind.DEVICE_FILE || sound.kind == SoundKind.SYSTEM_ALARM) {
            require(sound.uri != null && Uri.parse(sound.uri).scheme == "content") { "端末の音源を選択してください" }
        }
    }
}

internal fun validateReview(input: ReviewInput) {
    require(input.title.trim().length in 1..100) { "タイトルは1〜100文字にしてください" }
    require(input.review.length <= 2_000) { "レビューは2,000文字以内にしてください" }
    require(input.workMs == null || input.workMs in 0..maxEditedMs) { "作業時間が範囲外です" }
    require(input.restMs == null || input.restMs in 0..maxEditedMs) { "休憩時間が範囲外です" }
    require(input.focusScore == null || input.focusScore in 0..10) { "集中力は0〜10にしてください" }
    require(input.goalScore == null || input.goalScore in 0..10) { "達成度は0〜10にしてください" }
}

private fun BackupData.validate() {
    require(schemaVersion == 1) { "このバックアップ形式には対応していません" }
    Instant.parse(exportedAt)
    validateSettings(settings)
    val presetIds = presets.validatedIds(PresetEntity::id)
    val sessionIds = savedSessions.validatedIds(SessionEntity::id)
    steps.validatedIds(StepEntity::id)
    logs.validatedIds(LogEntity::id)
    require(presets.map(PresetEntity::name).toSet().size == presets.size) { "プリセット名が重複しています" }
    require(lastDraft.presetId == null || lastDraft.presetId in presetIds) { "下書きのプリセットが見つかりません" }
    require(lastDraft.steps.size in 1..50 && lastDraft.repeats.length <= 32 && lastDraft.steps.all {
        it.minutes.length <= 32 && it.seconds.length <= 32 && it.title.length <= 200
    }) { "下書きのデータが不正です" }

    require(steps.all { it.presetId in presetIds }) { "区間のプリセットが見つかりません" }
    val groupedSteps = steps.groupBy(StepEntity::presetId)
    for (preset in presets) {
        require(preset.name.length in 1..50 && preset.name == preset.name.trim()) { "プリセット名が不正です" }
        val ordered = groupedSteps[preset.id].orEmpty().sortedBy(StepEntity::position)
        require(ordered.withIndex().all { (position, step) -> position == step.position }) { "区間の順番が不正です" }
        val plan = Plan(ordered.map(StepEntity::toModel), preset.repeatCount, preset.omitFinalRest)
        require(plan.validationError() == null) { plan.validationError().orEmpty() }
    }

    val plans = savedSessions.associate { row ->
        require(row.status == SessionStatus.SAVED.name && row.endReason != null && row.endedAt != null && row.reviewDraftJson == null) {
            "完了していない記録が含まれています"
        }
        EndReason.valueOf(row.endReason)
        require(row.presetId == null || row.presetId in presetIds) { "記録のプリセットが見つかりません" }
        require(row.measuredWorkMs >= 0 && row.measuredRestMs >= 0 && row.pausedMs >= 0 &&
            row.alarmWaitMs >= 0 && row.manualWaitMs >= 0 && row.completedCycles >= 0) { "記録の時間または周回数が不正です" }
        validateReview(ReviewInput(row.title, row.editedWorkMs, row.editedRestMs, row.focusScore, row.goalScore, row.review))
        val config = row.configJson.toConfig()
        validateSettings(config.settings)
        val plan = config.plan
        require(plan.validationError() == null) { plan.validationError().orEmpty() }
        require((config.presetName?.length ?: 0) <= 50) { "記録のプリセット名が不正です" }
        val totals = plan.totals()
        require(row.plannedWorkMs == totals.workSec?.times(1_000) && row.plannedRestMs == totals.restSec?.times(1_000)) {
            "記録の予定時間が不正です"
        }
        require(plan.repeatCount == null || row.completedCycles <= plan.repeatCount) { "記録の周回数が不正です" }
        row.id to plan
    }

    require(logs.all { it.sessionId in sessionIds }) { "区間に対応する記録が見つかりません" }
    val ordinals = mutableSetOf<Pair<Long, Long>>()
    for (log in logs) {
        val plan = plans.getValue(log.sessionId)
        val step = plan.steps.getOrNull(log.stepIndex)
        require(ordinals.add(log.sessionId to log.ordinal) && log.ordinal >= 0 && log.cycleNo >= 1 &&
            (plan.repeatCount == null || log.cycleNo <= plan.repeatCount)) { "記録の区間番号または周回数が不正です" }
        require(step != null && Kind.valueOf(log.kind) == step.kind && step.title == log.memo &&
            step.durationSec * 1_000L == log.plannedMs && log.actualMs in 0..log.plannedMs && log.pausedMs >= 0) {
            "記録の区間データが不正です"
        }
        require(log.endedAt != null && IntervalResult.valueOf(log.result) != IntervalResult.OPEN) { "終了していない区間が含まれています" }
    }
}

private fun <T> List<T>.validatedIds(extract: (T) -> Long): Set<Long> {
    val ids = HashSet<Long>()
    for (item in this) {
        val id = extract(item)
        require(id in 1 until Long.MAX_VALUE && ids.add(id)) { "データのIDが不正または重複しています" }
    }
    return ids
}

private class LimitedBackupInput(input: InputStream) : FilterInputStream(input) {
    private var bytesRead = 0L

    override fun read(): Int {
        val value = super.read()
        if (value >= 0) count(1)
        return value
    }

    override fun read(buffer: ByteArray, off: Int, len: Int): Int {
        val size = super.read(buffer, off, len)
        if (size > 0) count(size)
        return size
    }

    private fun count(size: Int) {
        bytesRead += size
        require(bytesRead <= maxBackupBytes) { "バックアップは50MBまでです" }
    }
}

private class LimitedBackupOutput(output: OutputStream) : FilterOutputStream(output) {
    private var bytesWritten = 0L

    override fun write(value: Int) {
        count(1)
        out.write(value)
    }

    override fun write(buffer: ByteArray, off: Int, len: Int) {
        count(len)
        out.write(buffer, off, len)
    }

    private fun count(size: Int) {
        bytesWritten += size
        require(bytesWritten <= maxBackupBytes) { "バックアップは50MBまでです" }
    }
}
