package com.aiwork.pomodoro.data

import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Embedded
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.Insert
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Relation
import androidx.room.RoomDatabase
import androidx.room.Transaction
import androidx.room.Update
import androidx.room.Upsert
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.Serializable

@Serializable
@Entity(tableName = "timer_preset", indices = [Index(value = ["name"], unique = true)])
internal data class PresetEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val name: String,
    @ColumnInfo(name = "repeat_count") val repeatCount: Int?,
    @ColumnInfo(name = "omit_final_rest") val omitFinalRest: Boolean,
    @ColumnInfo(name = "created_at") val createdAt: Long,
    @ColumnInfo(name = "updated_at") val updatedAt: Long,
)

@Serializable
@Entity(
    tableName = "timer_step",
    foreignKeys = [ForeignKey(
        entity = PresetEntity::class,
        parentColumns = ["id"],
        childColumns = ["preset_id"],
        onDelete = ForeignKey.CASCADE,
    )],
    indices = [Index(value = ["preset_id", "position"], unique = true)],
)
internal data class StepEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    @ColumnInfo(name = "preset_id") val presetId: Long,
    val position: Int,
    val kind: String,
    @ColumnInfo(name = "duration_sec") val durationSec: Int,
    val memo: String,
)

@Serializable
@Entity(
    tableName = "session",
    foreignKeys = [ForeignKey(
        entity = PresetEntity::class,
        parentColumns = ["id"],
        childColumns = ["preset_id"],
        onDelete = ForeignKey.SET_NULL,
    )],
    indices = [Index("preset_id"), Index(value = ["status", "started_at"])],
)
internal data class SessionEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    @ColumnInfo(name = "preset_id") val presetId: Long?,
    val title: String,
    @ColumnInfo(name = "config_json") val configJson: String,
    @ColumnInfo(name = "started_at") val startedAt: Long,
    @ColumnInfo(name = "ended_at") val endedAt: Long? = null,
    val status: String = "ACTIVE",
    @ColumnInfo(name = "end_reason") val endReason: String? = null,
    @ColumnInfo(name = "planned_work_ms") val plannedWorkMs: Long?,
    @ColumnInfo(name = "planned_rest_ms") val plannedRestMs: Long?,
    @ColumnInfo(name = "measured_work_ms") val measuredWorkMs: Long = 0,
    @ColumnInfo(name = "measured_rest_ms") val measuredRestMs: Long = 0,
    @ColumnInfo(name = "edited_work_ms") val editedWorkMs: Long? = null,
    @ColumnInfo(name = "edited_rest_ms") val editedRestMs: Long? = null,
    @ColumnInfo(name = "paused_ms") val pausedMs: Long = 0,
    @ColumnInfo(name = "alarm_wait_ms") val alarmWaitMs: Long = 0,
    @ColumnInfo(name = "manual_wait_ms") val manualWaitMs: Long = 0,
    @ColumnInfo(name = "focus_score") val focusScore: Int? = null,
    @ColumnInfo(name = "goal_score") val goalScore: Int? = null,
    val review: String = "",
    @ColumnInfo(name = "completed_cycles") val completedCycles: Long = 0,
    @ColumnInfo(name = "clock_anomaly") val clockAnomaly: Boolean = false,
    @ColumnInfo(name = "created_at") val createdAt: Long,
    @ColumnInfo(name = "updated_at") val updatedAt: Long,
    @ColumnInfo(name = "review_draft_json") val reviewDraftJson: String? = null,
)

@Serializable
@Entity(
    tableName = "session_log",
    foreignKeys = [ForeignKey(
        entity = SessionEntity::class,
        parentColumns = ["id"],
        childColumns = ["session_id"],
        onDelete = ForeignKey.CASCADE,
    )],
    indices = [Index(value = ["session_id", "ordinal"], unique = true)],
)
internal data class LogEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    @ColumnInfo(name = "session_id") val sessionId: Long,
    val ordinal: Long,
    @ColumnInfo(name = "cycle_no") val cycleNo: Long,
    @ColumnInfo(name = "step_index") val stepIndex: Int,
    val kind: String,
    val memo: String,
    @ColumnInfo(name = "planned_ms") val plannedMs: Long,
    @ColumnInfo(name = "started_at") val startedAt: Long,
    @ColumnInfo(name = "ended_at") val endedAt: Long? = null,
    @ColumnInfo(name = "actual_ms") val actualMs: Long = 0,
    @ColumnInfo(name = "paused_ms") val pausedMs: Long = 0,
    val result: String = "OPEN",
)

@Entity(
    tableName = "active_timer",
    foreignKeys = [ForeignKey(
        entity = SessionEntity::class,
        parentColumns = ["id"],
        childColumns = ["session_id"],
        onDelete = ForeignKey.CASCADE,
    )],
    indices = [Index(value = ["session_id"], unique = true)],
)
internal data class ActiveTimerEntity(
    @PrimaryKey val id: Int = 1,
    @ColumnInfo(name = "session_id") val sessionId: Long,
    val state: String,
    @ColumnInfo(name = "cycle_no") val cycleNo: Long,
    @ColumnInfo(name = "step_index") val stepIndex: Int,
    val ordinal: Long,
    val generation: Long,
    @ColumnInfo(name = "boot_count") val bootCount: Int?,
    @ColumnInfo(name = "accumulated_ms") val accumulatedMs: Long,
    @ColumnInfo(name = "run_start_mono") val runStartMono: Long?,
    @ColumnInfo(name = "state_start_mono") val stateStartMono: Long?,
    @ColumnInfo(name = "alarm_deadline_mono") val alarmDeadlineMono: Long?,
    @ColumnInfo(name = "checkpoint_mono") val checkpointMono: Long,
    @ColumnInfo(name = "checkpoint_wall") val checkpointWall: Long,
    @ColumnInfo(name = "checkpoint_actual_ms") val checkpointActualMs: Long,
    @ColumnInfo(name = "checkpoint_paused_ms") val checkpointPausedMs: Long,
    @ColumnInfo(name = "checkpoint_alarm_wait_ms") val checkpointAlarmWaitMs: Long,
    @ColumnInfo(name = "checkpoint_manual_wait_ms") val checkpointManualWaitMs: Long,
    @ColumnInfo(name = "accumulated_paused_ms") val accumulatedPausedMs: Long,
    @ColumnInfo(name = "all_completed_in_cycle") val allCompletedInCycle: Boolean,
)

private const val historyFilter = """
    session.status = 'SAVED'
    AND (:start IS NULL OR session.started_at >= :start)
    AND (:end IS NULL OR session.started_at < :end)
    AND (instr(lower(session.title), lower(:search)) > 0 OR instr(lower(session.review), lower(:search)) > 0)
"""

internal data class PresetWithSteps(
    @Embedded val preset: PresetEntity,
    @Relation(parentColumn = "id", entityColumn = "preset_id") val steps: List<StepEntity>,
)

internal data class HistorySample(
    @ColumnInfo(name = "started_at") val startedAt: Long,
    @ColumnInfo(name = "work_ms") val workMs: Long,
    @ColumnInfo(name = "rest_ms") val restMs: Long,
    @ColumnInfo(name = "focus_score") val focusScore: Int?,
    @ColumnInfo(name = "goal_score") val goalScore: Int?,
)

@Dao
internal interface PomodoroDao {
    @Transaction
    @Query("SELECT * FROM timer_preset ORDER BY name, id")
    fun observePresets(): Flow<List<PresetWithSteps>>

    @Query("SELECT * FROM timer_preset ORDER BY id")
    suspend fun allPresets(): List<PresetEntity>

    @Query("SELECT * FROM timer_step ORDER BY preset_id, position")
    suspend fun allSteps(): List<StepEntity>

    @Query("SELECT * FROM timer_preset WHERE id = :id")
    suspend fun preset(id: Long): PresetEntity?

    @Query("SELECT id FROM timer_preset WHERE name = :name")
    suspend fun presetIdByName(name: String): Long?

    @Insert suspend fun insertPreset(entity: PresetEntity): Long
    @Insert suspend fun insertPresets(entities: List<PresetEntity>)
    @Update suspend fun updatePreset(entity: PresetEntity)
    @Insert suspend fun insertSteps(entities: List<StepEntity>)

    @Query("DELETE FROM timer_preset WHERE id = :id")
    suspend fun deletePreset(id: Long)

    @Query("DELETE FROM timer_step WHERE preset_id = :id")
    suspend fun deleteSteps(id: Long)

    @Query("DELETE FROM timer_preset")
    suspend fun clearPresets()

    @Insert suspend fun insertSession(entity: SessionEntity): Long
    @Insert suspend fun insertSessions(entities: List<SessionEntity>)
    @Update suspend fun updateSession(entity: SessionEntity): Int

    @Query("SELECT * FROM session WHERE id = :id")
    suspend fun session(id: Long): SessionEntity?

    @Query("SELECT * FROM session WHERE id = :id")
    fun observeSession(id: Long): Flow<SessionEntity?>

    @Query("SELECT * FROM session WHERE status = 'REVIEW' ORDER BY id DESC LIMIT 1")
    suspend fun review(): SessionEntity?

    @Query("SELECT * FROM session WHERE status = 'REVIEW' ORDER BY id DESC LIMIT 1")
    fun observeReview(): Flow<SessionEntity?>

    @Query("SELECT COUNT(*) FROM session WHERE status != 'SAVED'")
    suspend fun unfinishedSessions(): Int

    @Query("SELECT * FROM session WHERE " + historyFilter + " ORDER BY started_at DESC, id DESC LIMIT :limit")
    suspend fun historyPage(start: Long?, end: Long?, search: String, limit: Int): List<SessionEntity>

    @Query("SELECT * FROM session WHERE " + historyFilter + " ORDER BY started_at DESC, id DESC")
    suspend fun history(start: Long?, end: Long?, search: String): List<SessionEntity>

    @Query("SELECT started_at, COALESCE(edited_work_ms, measured_work_ms) AS work_ms, " +
        "COALESCE(edited_rest_ms, measured_rest_ms) AS rest_ms, focus_score, goal_score FROM session WHERE " + historyFilter)
    suspend fun historySamples(start: Long?, end: Long?, search: String): List<HistorySample>

    @Query("DELETE FROM session WHERE id = :id AND status = :status")
    suspend fun deleteSession(id: Long, status: String): Int

    @Query("DELETE FROM session")
    suspend fun clearSessions()

    @Insert suspend fun insertLog(entity: LogEntity): Long
    @Insert suspend fun insertLogs(entities: List<LogEntity>)
    @Update suspend fun updateLog(entity: LogEntity): Int

    @Query("SELECT * FROM session_log WHERE session_id = :sessionId AND ordinal = :ordinal")
    suspend fun log(sessionId: Long, ordinal: Long): LogEntity?

    @Query("SELECT * FROM session_log WHERE session_id = :sessionId ORDER BY ordinal")
    suspend fun logs(sessionId: Long): List<LogEntity>

    @Query("SELECT * FROM session_log WHERE session_id = :sessionId ORDER BY ordinal")
    fun observeLogs(sessionId: Long): Flow<List<LogEntity>>

    @Query("SELECT session_log.* FROM session_log JOIN session ON session.id = session_log.session_id " +
        "WHERE " + historyFilter + " ORDER BY session.started_at DESC, session.id DESC, session_log.ordinal")
    suspend fun filteredLogs(start: Long?, end: Long?, search: String): List<LogEntity>

    @Query("SELECT * FROM active_timer WHERE id = 1")
    suspend fun active(): ActiveTimerEntity?

    @Upsert suspend fun saveActive(entity: ActiveTimerEntity)

    @Query("DELETE FROM active_timer WHERE id = 1")
    suspend fun clearActive()
}

@Database(
    entities = [PresetEntity::class, StepEntity::class, SessionEntity::class, LogEntity::class, ActiveTimerEntity::class],
    version = 1,
    exportSchema = true,
)
internal abstract class AppDatabase : RoomDatabase() {
    abstract fun dao(): PomodoroDao
}
