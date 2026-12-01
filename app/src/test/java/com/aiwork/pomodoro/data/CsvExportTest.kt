package com.aiwork.pomodoro.data

import java.io.StringWriter
import java.time.Instant
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Test

class CsvExportTest {
    private val tokyo = ZoneId.of("Asia/Tokyo")
    private val start = Instant.parse("2026-11-30T00:00:00Z").toEpochMilli()

    @Test
    fun sessionExportPreservesJapaneseEscapesFormulasAndUsesEditedTime() {
        val session = SessionEntity(
            id = 42,
            presetId = null,
            title = "=作業",
            configJson = "{}",
            startedAt = start,
            endedAt = start + 2_345,
            status = "SAVED",
            endReason = "USER",
            plannedWorkMs = null,
            plannedRestMs = 60_000,
            measuredWorkMs = 1_234,
            editedWorkMs = 2_000,
            pausedMs = 71,
            alarmWaitMs = 2,
            goalScore = 9,
            review = "@備考, \"引用\"\n続き",
            completedCycles = 1,
            createdAt = start,
            updatedAt = start + 2_345,
        )

        val csv = StringWriter().apply { writeSessionsCsv(listOf(session), tokyo) }.toString()

        assertEquals(
            "\ufeffsession_id,title,started_at,ended_at,planned_work_sec,planned_rest_sec,measured_work_sec," +
                "measured_rest_sec,effective_work_sec,effective_rest_sec,paused_sec,alarm_wait_sec,manual_wait_sec," +
                "focus_score,goal_score,review,completed_cycles,end_reason\r\n" +
                "42,'=作業,2026-11-30T09:00:00+09:00,2026-11-30T09:00:02.345+09:00,,60,1.234,0,2,0," +
                "0.071,0.002,0,,9,\"'@備考, \"\"引用\"\"\n続き\",1,USER\r\n",
            csv,
        )
    }

    @Test
    fun intervalExportUsesIntervalColumnsAndEscapesLeadingControlCharacters() {
        val interval = LogEntity(
            sessionId = 42,
            ordinal = 3,
            cycleNo = 2,
            stepIndex = 1,
            kind = "REST",
            memo = "\t休憩,\r\n続き",
            plannedMs = 60_000,
            startedAt = start,
            endedAt = start + 1_001,
            actualMs = 1_001,
            result = "SKIPPED",
        )

        val csv = StringWriter().apply { writeIntervalsCsv(listOf(interval), tokyo) }.toString()

        assertEquals(
            "\ufeffsession_id,ordinal,cycle_no,step_index,kind,memo,planned_sec,actual_sec,paused_sec," +
                "started_at,ended_at,result\r\n" +
                "42,3,2,1,REST,\"'\t休憩,\r\n続き\",60,1.001,0," +
                "2026-11-30T09:00:00+09:00,2026-11-30T09:00:01.001+09:00,SKIPPED\r\n",
            csv,
        )
    }
}
