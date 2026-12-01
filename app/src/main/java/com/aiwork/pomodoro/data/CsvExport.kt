package com.aiwork.pomodoro.data

import java.io.Writer
import java.math.BigDecimal
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

internal fun Writer.writeSessionsCsv(rows: List<SessionEntity>, zone: ZoneId) {
    write("\ufeffsession_id,title,started_at,ended_at,planned_work_sec,planned_rest_sec,measured_work_sec," +
        "measured_rest_sec,effective_work_sec,effective_rest_sec,paused_sec,alarm_wait_sec,manual_wait_sec," +
        "focus_score,goal_score,review,completed_cycles,end_reason\r\n")
    for (row in rows) {
        writeRow(
            row.id.toString(), row.title.csvText(), row.startedAt.isoDate(zone), row.endedAt?.isoDate(zone),
            row.plannedWorkMs?.csvSeconds(), row.plannedRestMs?.csvSeconds(), row.measuredWorkMs.csvSeconds(),
            row.measuredRestMs.csvSeconds(), (row.editedWorkMs ?: row.measuredWorkMs).csvSeconds(),
            (row.editedRestMs ?: row.measuredRestMs).csvSeconds(), row.pausedMs.csvSeconds(),
            row.alarmWaitMs.csvSeconds(), row.manualWaitMs.csvSeconds(), row.focusScore?.toString(),
            row.goalScore?.toString(), row.review.csvText(), row.completedCycles.toString(), row.endReason,
        )
    }
}

internal fun Writer.writeIntervalsCsv(rows: List<LogEntity>, zone: ZoneId) {
    write("\ufeffsession_id,ordinal,cycle_no,step_index,kind,memo,planned_sec,actual_sec,paused_sec," +
        "started_at,ended_at,result\r\n")
    for (row in rows) {
        writeRow(
            row.sessionId.toString(), row.ordinal.toString(), row.cycleNo.toString(), row.stepIndex.toString(),
            row.kind, row.memo.csvText(), row.plannedMs.csvSeconds(), row.actualMs.csvSeconds(),
            row.pausedMs.csvSeconds(), row.startedAt.isoDate(zone), row.endedAt?.isoDate(zone), row.result,
        )
    }
}

private fun Writer.writeRow(vararg values: String?) {
    write(values.joinToString(",") { field ->
        val value = field.orEmpty()
        if (value.any { it == ',' || it == '"' || it == '\r' || it == '\n' }) {
            "\"${value.replace("\"", "\"\"")}\""
        } else {
            value
        }
    })
    write("\r\n")
}

private fun String.csvText(): String {
    val first = firstOrNull() ?: return this
    return if (first in "=+-@" || first.isISOControl()) "'$this" else this
}

private fun Long.isoDate(zone: ZoneId): String =
    DateTimeFormatter.ISO_OFFSET_DATE_TIME.format(Instant.ofEpochMilli(this).atZone(zone))

private fun Long.csvSeconds(): String = BigDecimal.valueOf(this, 3).stripTrailingZeros().toPlainString()
