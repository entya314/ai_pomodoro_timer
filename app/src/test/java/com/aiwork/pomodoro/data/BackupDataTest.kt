package com.aiwork.pomodoro.data

import com.aiwork.pomodoro.model.AppSettings
import com.aiwork.pomodoro.model.Config
import com.aiwork.pomodoro.model.EndReason
import com.aiwork.pomodoro.model.IntervalLog
import com.aiwork.pomodoro.model.IntervalResult
import com.aiwork.pomodoro.model.Kind
import com.aiwork.pomodoro.model.Plan
import com.aiwork.pomodoro.model.Session
import com.aiwork.pomodoro.model.SessionStatus
import com.aiwork.pomodoro.model.SetupDraft
import com.aiwork.pomodoro.model.Sound
import com.aiwork.pomodoro.model.SoundKind
import com.aiwork.pomodoro.model.Step
import java.io.ByteArrayOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class BackupDataTest {
    private val plan = Plan(listOf(Step(Kind.WORK, 25, "資料を読む")), repeatCount = 1, omitFinalRest = false)
    private val session = Session(
        id = 1,
        title = "作業記録",
        config = Config(plan, AppSettings()),
        startedAt = 10_000,
        endedAt = 35_000,
        status = SessionStatus.SAVED,
        endReason = EndReason.AUTO,
        plannedWorkMs = 25_000,
        plannedRestMs = 0,
        measuredWorkMs = 25_000,
        completedCycles = 1,
    )
    private val log = IntervalLog(
        sessionId = session.id,
        ordinal = 0,
        cycleNo = 1,
        stepIndex = 0,
        kind = Kind.WORK,
        title = "資料を読む",
        plannedMs = 25_000,
        startedAt = 10_000,
        endedAt = 35_000,
        actualMs = 25_000,
        result = IntervalResult.COMPLETED,
    )
    private val backup = BackupData(
        schemaVersion = 1,
        exportedAt = "2026-12-01T00:00:00Z",
        presets = emptyList(),
        steps = emptyList(),
        savedSessions = listOf(session.toEntity()),
        logs = listOf(log.toEntity(id = 1)),
        settings = AppSettings(),
        lastDraft = SetupDraft(),
    )

    @Test
    fun savedRecordsRoundTripWithSnapshotAndLogs() {
        assertEquals(backup, decode(backup))
    }

    @Test
    fun legacyDraftMemosBecomeTitlesAndBlankEntriesGetDefaults() {
        val legacyDraft = """
            {"steps":[{"memo":""},{"kind":"REST","minutes":"5","memo":""},{"memo":"資料を読む"}]}
        """.trimIndent()
        val draft = storageJson.decodeFromString<SetupDraft>(legacyDraft).withDefaultTitles()

        assertEquals(listOf("作業1", "休憩1"), SetupDraft().steps.map { it.title })
        assertEquals(listOf("作業1", "休憩1", "資料を読む"), draft.toPlan()?.steps?.map { it.title })
    }

    @Test
    fun backupAcceptsZeroAsAScoreDistinctFromUnrated() {
        val scored = backup.copy(savedSessions = listOf(session.copy(focusScore = 0).toEntity()))
        val restored = decode(scored).savedSessions.single()

        assertEquals(0, restored.focusScore)
        assertEquals(null, restored.goalScore)
        assertThrows(IllegalArgumentException::class.java) {
            decode(backup.copy(savedSessions = listOf(session.copy(focusScore = -1).toEntity())))
        }
        assertThrows(IllegalArgumentException::class.java) {
            decode(backup.copy(savedSessions = listOf(session.copy(goalScore = 11).toEntity())))
        }
    }

    @Test
    fun backupRejectsUnsupportedSchemaAndDanglingOrDuplicateLogs() {
        assertThrows(IllegalArgumentException::class.java) { decode(backup.copy(schemaVersion = 2)) }
        assertThrows(IllegalArgumentException::class.java) {
            decode(backup.copy(logs = listOf(log.copy(sessionId = 99).toEntity(id = 1))))
        }
        assertThrows(IllegalArgumentException::class.java) {
            decode(backup.copy(logs = listOf(log.toEntity(id = 1), log.toEntity(id = 2))))
        }
    }

    @Test
    fun restoreSubstitutesSoundsInPreferencesAndSnapshots() {
        val system = Sound(SoundKind.SYSTEM_ALARM, "content://media/internal/audio/media/99", "アラーム")
        val imported = backup.copy(
            settings = AppSettings(workSound = system),
            savedSessions = listOf(session.copy(config = Config(plan, AppSettings(finishSound = system))).toEntity()),
        ).withoutDeviceSounds()

        assertEquals(Sound(SoundKind.BEEP), imported.settings.workSound)
        assertEquals(Sound(SoundKind.BEEP), imported.savedSessions.single().toModel().config.settings.finishSound)
    }

    private fun decode(data: BackupData): BackupData {
        val encoded = ByteArrayOutputStream()
        writeBackup(data, encoded)
        return readBackup(encoded.toByteArray().inputStream())
    }
}
