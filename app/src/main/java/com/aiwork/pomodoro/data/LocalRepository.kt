package com.aiwork.pomodoro.data

import android.content.Context
import android.net.Uri
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import androidx.room.Room
import androidx.room.withTransaction
import com.aiwork.pomodoro.model.AppSettings
import com.aiwork.pomodoro.model.HistoryFilter
import com.aiwork.pomodoro.model.HistoryResult
import com.aiwork.pomodoro.model.HistoryStats
import com.aiwork.pomodoro.model.IntervalLog
import com.aiwork.pomodoro.model.IntervalResult
import com.aiwork.pomodoro.model.Plan
import com.aiwork.pomodoro.model.Preset
import com.aiwork.pomodoro.model.ReviewInput
import com.aiwork.pomodoro.model.Session
import com.aiwork.pomodoro.model.SessionStatus
import com.aiwork.pomodoro.model.SetupDraft
import com.aiwork.pomodoro.model.TimerRecord
import com.aiwork.pomodoro.model.TimerStore
import java.io.IOException
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

private val Context.pomodoroDataStore by preferencesDataStore(name = "pomodoro_settings")
private val settingsKey = stringPreferencesKey("settings_json")
private val draftKey = stringPreferencesKey("last_draft_json")

class LocalRepository(context: Context) : TimerStore {
    private val app = context.applicationContext
    private val database = Room.databaseBuilder(app, AppDatabase::class.java, "pomodoro.db").build()
    private val dao = database.dao()
    private val preferences = app.pomodoroDataStore
    private val journal = RestoreJournal(app)
    private val mutations = Mutex()

    val settings: Flow<AppSettings> = preferences.data.map(Preferences::readSettings)
    val draft: Flow<SetupDraft> = preferences.data.map(Preferences::readDraft)
    val presets: Flow<List<Preset>> = dao.observePresets().map { rows -> rows.map(PresetWithSteps::toModel) }
    val pendingReview: Flow<Session?> = dao.observeReview().map { it?.toModel() }

    suspend fun updateSettings(transform: (AppSettings) -> AppSettings) = mutate {
        preferences.edit {
            val updated = transform(it.readSettings())
            validateSettings(updated)
            it[settingsKey] = storageJson.encodeToString(updated)
        }
        Unit
    }

    suspend fun saveDraft(draft: SetupDraft) = mutate {
        preferences.edit { it[draftKey] = storageJson.encodeToString(draft) }
        Unit
    }

    suspend fun savePreset(name: String, plan: Plan, id: Long? = null): Long = mutate {
        val cleanedName = name.trim()
        require(cleanedName.length in 1..50) { "プリセット名は1〜50文字にしてください" }
        require(plan.validationError() == null) { plan.validationError().orEmpty() }
        database.withTransaction {
            val duplicate = dao.presetIdByName(cleanedName)
            require(duplicate == null || duplicate == id) { "同じ名前のプリセットがあります" }
            val previous = id?.let { requireNotNull(dao.preset(it)) { "プリセットが見つかりません" } }
            val now = System.currentTimeMillis()
            val entity = PresetEntity(id ?: 0, cleanedName, plan.repeatCount, plan.omitFinalRest, previous?.createdAt ?: now, now)
            val presetId = if (previous != null) {
                dao.updatePreset(entity)
                dao.deleteSteps(previous.id)
                previous.id
            } else {
                dao.insertPreset(entity)
            }
            dao.insertSteps(plan.steps.mapIndexed { position, step -> step.toEntity(presetId, position) })
            presetId
        }
    }

    suspend fun deletePreset(id: Long) = mutate {
        dao.deletePreset(id)
        preferences.edit {
            val current = it.readDraft()
            if (current.presetId == id) it[draftKey] = storageJson.encodeToString(current.copy(presetId = null))
        }
        Unit
    }

    override suspend fun loadTimer(): TimerRecord? = mutate {
        database.withTransaction {
            val active = dao.active()?.toModel()
            if (active == null) {
                dao.review()?.let { TimerRecord(it.toModel(), null, null) }
            } else {
                val session = checkNotNull(dao.session(active.sessionId)).toModel()
                val openLog = dao.log(session.id, active.ordinal)?.toModel()?.takeIf { it.result == IntervalResult.OPEN }
                TimerRecord(session, active, openLog)
            }
        }
    }

    override suspend fun begin(record: TimerRecord): TimerRecord = mutate {
        database.withTransaction {
            check(dao.unfinishedSessions() == 0) { "実行中のタイマー、または保存前の記録があります" }
            val presetId = record.session.presetId?.takeIf { dao.preset(it) != null }
            val session = record.session.copy(presetId = presetId)
            val active = checkNotNull(record.active)
            val openLog = checkNotNull(record.openLog)
            val sessionId = dao.insertSession(session.toEntity())
            val initial = TimerRecord(
                session.copy(id = sessionId),
                active.copy(sessionId = sessionId),
                openLog.copy(sessionId = sessionId),
            )
            dao.saveActive(checkNotNull(initial.active).toEntity())
            dao.insertLog(checkNotNull(initial.openLog).toEntity())
            initial
        }
    }

    override suspend fun commit(record: TimerRecord, closedLog: IntervalLog?) = mutate {
        database.withTransaction {
            val sessionId = record.session.id
            val stored = checkNotNull(dao.session(sessionId)) { "記録が見つかりません" }
            check(stored.status == SessionStatus.ACTIVE.name) { "このタイマーはすでに終了しました" }
            check(dao.active()?.sessionId == sessionId)
            dao.updateSession(record.session.toEntity().copy(presetId = stored.presetId, reviewDraftJson = stored.reviewDraftJson))
            if (closedLog != null) {
                check(closedLog.sessionId == sessionId)
                val previous = checkNotNull(dao.log(sessionId, closedLog.ordinal))
                check(previous.result == IntervalResult.OPEN.name)
                check(dao.updateLog(closedLog.toEntity(previous.id)) == 1)
            }
            val active = record.active
            if (active != null) {
                check(active.sessionId == sessionId)
                dao.saveActive(active.toEntity())
                val openLog = record.openLog
                if (openLog != null && dao.log(sessionId, openLog.ordinal) == null) {
                    check(openLog.sessionId == sessionId)
                    dao.insertLog(openLog.toEntity())
                }
            } else {
                dao.clearActive()
            }
        }
    }

    fun observeRecord(id: Long): Flow<Session?> = dao.observeSession(id).map { it?.toModel() }

    fun observeLogs(id: Long): Flow<List<IntervalLog>> = dao.observeLogs(id).map { logs -> logs.map(LogEntity::toModel) }

    fun history(filter: HistoryFilter, limit: Int): Flow<HistoryResult> =
        database.invalidationTracker.createFlow("session").map {
            val zone = ZoneId.systemDefault()
            val bounds = filter.bounds(zone)
            database.withTransaction {
                val sessions = dao.historyPage(bounds.start, bounds.end, filter.query, limit.coerceAtLeast(1))
                val samples = dao.historySamples(bounds.start, bounds.end, filter.query)
                HistoryResult(sessions.map(SessionEntity::toModel), samples.stats(zone), samples.size)
            }
        }

    suspend fun updateReview(id: Long, review: ReviewInput, save: Boolean) = mutate {
        database.withTransaction {
            val stored = checkNotNull(dao.session(id)) { "記録が見つかりません" }
            check(stored.status == SessionStatus.REVIEW.name || (save && stored.status == SessionStatus.SAVED.name))
            val updated = if (save) {
                validateReview(review)
                stored.copy(
                    status = SessionStatus.SAVED.name,
                    title = review.title.trim(),
                    editedWorkMs = review.workMs?.takeUnless { it == stored.measuredWorkMs },
                    editedRestMs = review.restMs?.takeUnless { it == stored.measuredRestMs },
                    focusScore = review.focusScore,
                    goalScore = review.goalScore,
                    review = review.review,
                    reviewDraftJson = null,
                )
            } else {
                stored.copy(reviewDraftJson = storageJson.encodeToString(review))
            }
            check(dao.updateSession(updated.copy(updatedAt = System.currentTimeMillis())) == 1)
        }
    }

    suspend fun deleteSession(id: Long) = mutate {
        database.withTransaction {
            val stored = dao.session(id) ?: return@withTransaction
            check(stored.status != SessionStatus.ACTIVE.name)
            dao.deleteSession(id, stored.status)
        }
        Unit
    }

    suspend fun exportCsv(uri: Uri, filter: HistoryFilter, intervals: Boolean) {
        val zone = ZoneId.systemDefault()
        val bounds = filter.bounds(zone)
        if (intervals) {
            val rows = mutate { dao.filteredLogs(bounds.start, bounds.end, filter.query) }
            writeDestination(uri) { output ->
                val writer = output.bufferedWriter(Charsets.UTF_8)
                writer.writeIntervalsCsv(rows, zone)
                writer.flush()
            }
        } else {
            val rows = mutate { dao.history(bounds.start, bounds.end, filter.query) }
            writeDestination(uri) { output ->
                val writer = output.bufferedWriter(Charsets.UTF_8)
                writer.writeSessionsCsv(rows, zone)
                writer.flush()
            }
        }
    }

    suspend fun exportBackup(uri: Uri) = mutate {
        val data = database.withTransaction {
            requireIdleForBackup()
            val stored = preferences.data.first()
            val presets = dao.allPresets()
            val draft = stored.readDraft()
            BackupData(
                schemaVersion = 1,
                exportedAt = Instant.now().toString(),
                presets = presets,
                steps = dao.allSteps(),
                savedSessions = dao.history(null, null, ""),
                logs = dao.filteredLogs(null, null, ""),
                settings = stored.readSettings(),
                lastDraft = draft.copy(presetId = draft.presetId?.takeIf { id -> presets.any { it.id == id } }),
            )
        }
        writeDestination(uri) { writeBackup(data, it) }
    }

    suspend fun restoreBackup(uri: Uri) = mutate {
        requireIdleForBackup()
        val data = withContext(Dispatchers.IO) {
            val source = app.contentResolver.openInputStream(uri) ?: throw IOException("ファイルを開けませんでした")
            source.use { readBackup(it) }.also { journal.save(it) }
        }
        applyBackup(data)
    }

    suspend fun recoverBackup() = mutations.withLock {
        val data = withContext(Dispatchers.IO) { journal.load() } ?: return@withLock
        applyBackup(data)
    }

    private suspend fun applyBackup(data: BackupData) {
        val cleaned = withContext(Dispatchers.IO) { data.withoutDeviceSounds() }
        database.withTransaction {
            requireIdleForBackup()
            dao.clearSessions()
            dao.clearPresets()
            dao.insertPresets(cleaned.presets)
            dao.insertSteps(cleaned.steps)
            dao.insertSessions(cleaned.savedSessions)
            dao.insertLogs(cleaned.logs)
        }
        preferences.edit {
            it[settingsKey] = storageJson.encodeToString(cleaned.settings)
            it[draftKey] = storageJson.encodeToString(cleaned.lastDraft)
        }
        withContext(Dispatchers.IO) { journal.delete() }
    }

    private suspend fun requireIdleForBackup() {
        check(dao.unfinishedSessions() == 0) { "タイマーを終了し、レビューを保存または破棄してください" }
    }

    private suspend fun <T> mutate(block: suspend () -> T): T = mutations.withLock {
        check(withContext(Dispatchers.IO) { !journal.exists() }) { "先にバックアップの復元を完了してください" }
        block()
    }

    private suspend fun writeDestination(uri: Uri, write: (java.io.OutputStream) -> Unit) = withContext(Dispatchers.IO) {
        val stream = app.contentResolver.openOutputStream(uri, "wt") ?: throw IOException("保存先を開けませんでした")
        stream.use(write)
    }
}

private fun Preferences.readSettings(): AppSettings = this[settingsKey]?.let { storageJson.decodeFromString<AppSettings>(it) }
    ?: AppSettings()

private fun Preferences.readDraft(): SetupDraft = this[draftKey]?.let { storageJson.decodeFromString<SetupDraft>(it).withDefaultTitles() }
    ?: SetupDraft()

private data class HistoryBounds(val start: Long?, val end: Long?)

private fun HistoryFilter.bounds(zone: ZoneId) = HistoryBounds(
    start?.atStartOfDay(zone)?.toInstant()?.toEpochMilli(),
    endInclusive?.plusDays(1)?.atStartOfDay(zone)?.toInstant()?.toEpochMilli(),
)

private fun List<HistorySample>.stats(zone: ZoneId): HistoryStats {
    var workMs = 0L
    var restMs = 0L
    var focusSum = 0L
    var goalSum = 0L
    var focusCount = 0
    var goalCount = 0
    val daily = sortedMapOf<LocalDate, Long>()
    for (row in this) {
        workMs += row.workMs
        restMs += row.restMs
        if (row.focusScore != null) {
            focusSum += row.focusScore
            focusCount++
        }
        if (row.goalScore != null) {
            goalSum += row.goalScore
            goalCount++
        }
        val day = Instant.ofEpochMilli(row.startedAt).atZone(zone).toLocalDate()
        daily[day] = daily.getOrDefault(day, 0L) + row.workMs
    }
    return HistoryStats(workMs, restMs, focusCount.takeIf { it > 0 }?.let { focusSum.toDouble() / it },
        goalCount.takeIf { it > 0 }?.let { goalSum.toDouble() / it }, daily)
}
