package com.aiwork.pomodoro.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.DateRangePicker
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberDateRangePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aiwork.pomodoro.data.LocalRepository
import com.aiwork.pomodoro.model.HistoryFilter
import com.aiwork.pomodoro.model.HistoryResult
import com.aiwork.pomodoro.model.HistoryStats
import com.aiwork.pomodoro.model.IntervalLog
import com.aiwork.pomodoro.model.ReviewInput
import com.aiwork.pomodoro.model.Session
import com.aiwork.pomodoro.model.formatDuration
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.launch
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.time.temporal.TemporalAdjusters
import java.util.Locale
import kotlin.math.roundToInt

private val recordTimestampFormat = DateTimeFormatter.ofPattern("yyyy/MM/dd HH:mm:ss", Locale.JAPAN)
private val recordShortDateFormat = DateTimeFormatter.ofPattern("M/d", Locale.JAPAN)

private enum class RecordPeriod(val label: String) {
    TODAY("今日"),
    WEEK("今週"),
    MONTH("今月"),
    ALL("全期間"),
    CUSTOM("日付指定"),
}

private data class RecordDates(val first: LocalDate, val last: LocalDate)

private fun RecordPeriod.dates(today: LocalDate, custom: RecordDates?): RecordDates? = when (this) {
    RecordPeriod.TODAY -> RecordDates(today, today)
    RecordPeriod.WEEK -> {
        val monday = today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
        RecordDates(monday, monday.plusDays(6))
    }
    RecordPeriod.MONTH -> RecordDates(today.withDayOfMonth(1), today.withDayOfMonth(today.lengthOfMonth()))
    RecordPeriod.ALL -> null
    RecordPeriod.CUSTOM -> custom
}

private fun Long.localDate(zone: ZoneId): LocalDate = Instant.ofEpochMilli(this).atZone(zone).toLocalDate()

private fun Long.formattedTimestamp(zone: ZoneId): String =
    recordTimestampFormat.format(Instant.ofEpochMilli(this).atZone(zone))

private fun formatRecordDuration(millis: Long): String = formatDuration(millis / 1_000, hours = true)

private fun durationParts(millis: Long): List<String> {
    val seconds = millis / 1_000
    return listOf((seconds / 3_600).toString(), (seconds / 60 % 60).toString(), (seconds % 60).toString())
}

private fun durationMillis(hours: String, minutes: String, seconds: String): Long? {
    val h = hours.toIntOrNull() ?: return null
    val m = minutes.toIntOrNull() ?: return null
    val s = seconds.toIntOrNull() ?: return null
    if (h !in 0..999_999 || m !in 0..59 || s !in 0..59) return null
    return (h * 3_600L + m * 60 + s) * 1_000
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun HistoryScreen(
    repository: LocalRepository,
    onOpen: (Long) -> Unit,
    onExport: (HistoryFilter, Boolean) -> Unit,
) {
    val zone = ZoneId.systemDefault()
    val today = LocalDate.now(zone)
    var period by rememberSaveable { mutableStateOf(RecordPeriod.TODAY) }
    var customStart by rememberSaveable { mutableStateOf<String?>(null) }
    var customEnd by rememberSaveable { mutableStateOf<String?>(null) }
    var query by rememberSaveable { mutableStateOf("") }
    var dateDialog by rememberSaveable { mutableStateOf(false) }
    var exportDialog by rememberSaveable { mutableStateOf(false) }
    val custom = customStart?.let { start ->
        customEnd?.let { end -> RecordDates(LocalDate.parse(start), LocalDate.parse(end)) }
    }
    val dates = period.dates(today, custom)
    val filter = HistoryFilter(dates?.first, dates?.last, query)
    var limit by rememberSaveable(period, customStart, customEnd, query) { mutableIntStateOf(50) }
    var attempt by remember(filter, limit) { mutableIntStateOf(0) }
    var loadFailed by remember(filter, limit, attempt) { mutableStateOf(false) }
    val history = key(filter) {
        val flow = remember(repository, filter, limit, attempt) {
            repository.history(filter, limit).catch { loadFailed = true }
        }
        val result by flow.collectAsStateWithLifecycle<HistoryResult?>(initialValue = null)
        result
    }
    val list = rememberLazyListState()

    LazyColumn(
        state = list,
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            RecordHeading("記録") {
                OutlinedButton(onClick = { exportDialog = true }) { Text("CSV出力") }
            }
        }
        item {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                RecordPeriod.entries.forEach { entry ->
                    FilterChip(
                        selected = period == entry,
                        onClick = {
                            if (entry == RecordPeriod.CUSTOM) dateDialog = true else period = entry
                        },
                        label = { Text(entry.label) },
                    )
                }
            }
            if (period == RecordPeriod.CUSTOM && dates != null) {
                Text(
                    "${dates.first} 〜 ${dates.last}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        item {
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                modifier = Modifier.fillMaxWidth(),
                label = { Text("タイトル・レビューを検索") },
                singleLine = true,
            )
        }
        if (loadFailed) {
            item {
                RecordMessage("記録を読み込めませんでした。")
                TextButton(onClick = { attempt++ }) { Text("再試行") }
            }
        } else if (history == null) {
            item { Text("記録を読み込んでいます", style = MaterialTheme.typography.bodyMedium) }
        } else {
            val daily = history.stats.dailyWorkMs
            val chartDates = dates ?: if (daily.isEmpty()) null else RecordDates(daily.keys.min(), daily.keys.max())
            item { HistorySummary(history.stats, chartDates) }
            if (history.sessions.isEmpty()) {
                item { Text("記録がありません", style = MaterialTheme.typography.bodyLarge) }
            } else {
                item { Text("${history.totalCount}件", style = MaterialTheme.typography.labelLarge) }
                items(history.sessions, key = { it.id }) { session ->
                    HistoryItem(session, zone, onClick = { onOpen(session.id) })
                }
                if (history.sessions.size < history.totalCount) {
                    item {
                        OutlinedButton(
                            onClick = { limit = minOf(limit + 50, history.totalCount) },
                            enabled = history.sessions.size >= limit,
                            modifier = Modifier.fillMaxWidth(),
                        ) { Text("さらに表示") }
                    }
                }
            }
        }
    }
    if (dateDialog) {
        RecordDateDialog(
            initial = custom ?: RecordDates(today, today),
            onDismiss = { dateDialog = false },
            onSelect = { selected ->
                customStart = selected.first.toString()
                customEnd = selected.last.toString()
                period = RecordPeriod.CUSTOM
                dateDialog = false
            },
        )
    }
    if (exportDialog) {
        RecordExportDialog(
            onDismiss = { exportDialog = false },
            onConfirm = { all, intervals ->
                exportDialog = false
                onExport(if (all) HistoryFilter(null, null, "") else filter, intervals)
            },
        )
    }
}

@Composable
private fun RecordExportDialog(
    onDismiss: () -> Unit,
    onConfirm: (all: Boolean, intervals: Boolean) -> Unit,
) {
    var all by rememberSaveable { mutableStateOf(false) }
    var intervals by rememberSaveable { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("CSV出力") },
        text = {
            Column {
                Text("対象期間", style = MaterialTheme.typography.titleSmall)
                Column(Modifier.selectableGroup()) {
                    RecordExportOption("現在の絞り込み", !all) { all = false }
                    RecordExportOption("全期間", all) { all = true }
                }
                Text("記録の種類", style = MaterialTheme.typography.titleSmall)
                Column(Modifier.selectableGroup()) {
                    RecordExportOption("セッション", !intervals) { intervals = false }
                    RecordExportOption("区間ログ", intervals) { intervals = true }
                }
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("キャンセル") } },
        confirmButton = {
            TextButton(onClick = { onConfirm(all, intervals) }) { Text("保存先を選ぶ") }
        },
    )
}

@Composable
private fun RecordExportOption(label: String, selected: Boolean, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .selectable(selected = selected, role = Role.RadioButton, onClick = onClick)
            .heightIn(min = 48.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = selected, onClick = null)
        Text(label, modifier = Modifier.padding(start = 12.dp))
    }
}

@Composable
private fun HistorySummary(stats: HistoryStats, dates: RecordDates?) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(20.dp)) {
                RecordMetric("作業合計", formatRecordDuration(stats.workMs), Modifier.weight(1f))
                RecordMetric("休憩合計", formatRecordDuration(stats.restMs), Modifier.weight(1f))
            }
            Row(horizontalArrangement = Arrangement.spacedBy(20.dp)) {
                RecordMetric("平均集中力", stats.avgFocus?.let { "%.1f".format(Locale.JAPAN, it) } ?: "—", Modifier.weight(1f))
                RecordMetric("平均達成度", stats.avgGoal?.let { "%.1f".format(Locale.JAPAN, it) } ?: "—", Modifier.weight(1f))
            }
            if (dates != null) RecordDayChart(dates, stats.dailyWorkMs)
        }
    }
}

@Composable
private fun RecordMetric(label: String, value: String, modifier: Modifier = Modifier) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value, style = MaterialTheme.typography.titleMedium)
    }
}

@Composable
private fun HistoryItem(record: Session, zone: ZoneId, onClick: () -> Unit) {
    Card(onClick = onClick, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(record.title, maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleMedium)
            Text(
                record.startedAt.formattedTimestamp(zone),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                "作業 ${formatRecordDuration(record.effectiveWorkMs)}・休憩 ${formatRecordDuration(record.effectiveRestMs)}",
                style = MaterialTheme.typography.bodyMedium,
            )
        }
    }
}

@Composable
fun RecordDetailScreen(
    id: Long,
    repository: LocalRepository,
    onBack: () -> Unit,
    onEdit: () -> Unit,
    onDeleted: () -> Unit,
) {
    val record by remember(repository, id) { repository.observeRecord(id) }
        .collectAsStateWithLifecycle(initialValue = null)
    val logs by remember(repository, id) { repository.observeLogs(id) }
        .collectAsStateWithLifecycle(initialValue = emptyList())
    val zone = ZoneId.systemDefault()
    val scope = rememberCoroutineScope()
    var confirmDelete by rememberSaveable(id) { mutableStateOf(false) }
    var deleting by remember(id) { mutableStateOf(false) }
    var error by remember(id) { mutableStateOf<String?>(null) }
    BackHandler(enabled = !deleting) { onBack() }
    LazyColumn(
        Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            RecordHeading("記録の詳細") { TextButton(onClick = onBack, enabled = !deleting) { Text("戻る") } }
        }
        record?.let { session ->
            item {
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text(session.title, style = MaterialTheme.typography.titleLarge)
                        RecordTimestampFields(session, zone)
                        Row(horizontalArrangement = Arrangement.spacedBy(20.dp)) {
                            RecordMetric("作業", formatRecordDuration(session.effectiveWorkMs), Modifier.weight(1f))
                            RecordMetric("休憩", formatRecordDuration(session.effectiveRestMs), Modifier.weight(1f))
                        }
                        if (session.editedWorkMs != null || session.editedRestMs != null) {
                            Text(
                                "実測　作業 ${formatRecordDuration(session.measuredWorkMs)}・休憩 ${formatRecordDuration(session.measuredRestMs)}",
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(20.dp)) {
                            RecordMetric("集中力", session.focusScore?.toString() ?: "—", Modifier.weight(1f))
                            RecordMetric("達成度", session.goalScore?.toString() ?: "—", Modifier.weight(1f))
                        }
                        Text("完了 ${session.completedCycles}周・${session.endReason?.label ?: "—"}")
                        if (session.review.isNotBlank()) {
                            Text("レビュー", style = MaterialTheme.typography.titleSmall)
                            Text(session.review)
                        }
                    }
                }
            }
            item {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = onEdit, enabled = !deleting, modifier = Modifier.weight(1f)) { Text("編集") }
                    OutlinedButton(
                        onClick = { confirmDelete = true },
                        enabled = !deleting,
                        modifier = Modifier.weight(1f),
                    ) { Text("削除") }
                }
                RecordMessage(error)
            }
            item { Text("区間別の実績", style = MaterialTheme.typography.titleMedium) }
            if (logs.isEmpty()) item { Text("区間ログがありません") }
            items(logs, key = { it.ordinal }) { log -> RecordIntervalItem(log) }
        }
    }
    if (confirmDelete) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text("削除してよろしいですか？") },
            text = { Text("この記録と区間ログを削除します。") },
            dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text("キャンセル") } },
            confirmButton = {
                TextButton(onClick = {
                    confirmDelete = false
                    deleting = true
                    error = null
                    scope.launch {
                        try {
                            repository.deleteSession(id)
                            onDeleted()
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Exception) {
                            error = "記録を削除できませんでした。もう一度お試しください。"
                        } finally {
                            deleting = false
                        }
                    }
                }) { Text("削除") }
            },
        )
    }
}

@Composable
private fun RecordIntervalItem(log: IntervalLog) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(
                "${log.cycleNo}周目・区間 ${log.stepIndex + 1}・${log.kind.label}",
                style = MaterialTheme.typography.titleSmall,
            )
            if (log.title.isNotBlank()) Text(log.title)
            Text(
                "実績 ${formatRecordDuration(log.actualMs)} / 設定 ${formatRecordDuration(log.plannedMs)}",
                style = MaterialTheme.typography.bodyMedium,
            )
            Text(log.result.label, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun RecordTimestampFields(session: Session, zone: ZoneId) {
    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Text("開始　${session.startedAt.formattedTimestamp(zone)}", style = MaterialTheme.typography.bodyMedium)
        Text("終了　${session.endedAt?.formattedTimestamp(zone) ?: "—"}", style = MaterialTheme.typography.bodyMedium)
        if (session.clockAnomaly) {
            RecordMessage("端末時刻の変更により開始と終了の日時が逆転しています。")
        }
    }
}

@Composable
fun ReviewScreen(
    session: Session,
    onDraft: (ReviewInput) -> Unit,
    onSave: (ReviewInput) -> Unit,
    onDiscard: () -> Unit,
    isNew: Boolean,
    saving: Boolean = false,
    onStopAlarm: (() -> Unit)? = null,
) {
    val storedDraft = session.reviewDraft.takeIf { isNew }
    val previousWork = session.effectiveWorkMs
    val previousRest = session.effectiveRestMs
    val workValues = storedDraft?.workText?.takeIf { it.size == 3 } ?: durationParts(previousWork)
    val restValues = storedDraft?.restText?.takeIf { it.size == 3 } ?: durationParts(previousRest)
    var title by rememberSaveable(session.id, isNew) { mutableStateOf(storedDraft?.title ?: session.title) }
    var workHours by rememberSaveable(session.id, isNew) { mutableStateOf(workValues[0]) }
    var workMinutes by rememberSaveable(session.id, isNew) { mutableStateOf(workValues[1]) }
    var workSeconds by rememberSaveable(session.id, isNew) { mutableStateOf(workValues[2]) }
    var restHours by rememberSaveable(session.id, isNew) { mutableStateOf(restValues[0]) }
    var restMinutes by rememberSaveable(session.id, isNew) { mutableStateOf(restValues[1]) }
    var restSeconds by rememberSaveable(session.id, isNew) { mutableStateOf(restValues[2]) }
    var focus by rememberSaveable(session.id, isNew) {
        mutableStateOf(if (storedDraft != null) storedDraft.focusScore else session.focusScore)
    }
    var goal by rememberSaveable(session.id, isNew) {
        mutableStateOf(if (storedDraft != null) storedDraft.goalScore else session.goalScore)
    }
    var review by rememberSaveable(session.id, isNew) { mutableStateOf(storedDraft?.review ?: session.review) }
    var confirmDiscard by rememberSaveable(session.id, isNew) { mutableStateOf(false) }

    fun input(keepDraftText: Boolean): ReviewInput {
        val work = durationMillis(workHours, workMinutes, workSeconds)
        val rest = durationMillis(restHours, restMinutes, restSeconds)
        return ReviewInput(
            title = if (keepDraftText) title else title.trim(),
            workMs = if (work == null || work == previousWork / 1_000 * 1_000) session.editedWorkMs else work,
            restMs = if (rest == null || rest == previousRest / 1_000 * 1_000) session.editedRestMs else rest,
            focusScore = focus,
            goalScore = goal,
            review = review,
            workText = if (keepDraftText) listOf(workHours, workMinutes, workSeconds) else null,
            restText = if (keepDraftText) listOf(restHours, restMinutes, restSeconds) else null,
        )
    }

    fun persistDraft() {
        if (isNew && !saving) onDraft(input(keepDraftText = true))
    }

    fun exit() {
        if (saving) return
        if (isNew) confirmDiscard = true else onDiscard()
    }

    val valid = title.isNotBlank() &&
        durationMillis(workHours, workMinutes, workSeconds) != null &&
        durationMillis(restHours, restMinutes, restSeconds) != null
    BackHandler { exit() }

    Column(
        Modifier
            .fillMaxSize()
            .imePadding()
            .padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        RecordHeading(if (isNew) "作業レビュー" else "記録を編集") {
            TextButton(onClick = ::exit, enabled = !saving) { Text(if (isNew) "破棄" else "キャンセル") }
        }
        if (onStopAlarm != null) {
            OutlinedButton(
                onClick = onStopAlarm,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
            ) { Text("音を停止") }
        }
        Column(
            Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(bottom = 8.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            RecordTimestampFields(session, ZoneId.systemDefault())
            OutlinedTextField(
                value = title,
                onValueChange = {
                    if (it.length <= 100) {
                        title = it
                        persistDraft()
                    }
                },
                modifier = Modifier.fillMaxWidth(),
                label = { Text("作業タイトル") },
                isError = title.isBlank(),
                supportingText = if (title.isBlank()) ({ Text("作業タイトルを入力してください。") }) else null,
                singleLine = true,
                enabled = !saving,
            )
            RecordDurationFields(
                "作業時間", workHours, workMinutes, workSeconds,
                onHours = {
                    workHours = it
                    persistDraft()
                },
                onMinutes = {
                    workMinutes = it
                    persistDraft()
                },
                onSeconds = {
                    workSeconds = it
                    persistDraft()
                },
                enabled = !saving,
            )
            RecordDurationFields(
                "休憩時間", restHours, restMinutes, restSeconds,
                onHours = {
                    restHours = it
                    persistDraft()
                },
                onMinutes = {
                    restMinutes = it
                    persistDraft()
                },
                onSeconds = {
                    restSeconds = it
                    persistDraft()
                },
                enabled = !saving,
            )
            RecordScore(
                title = "集中力",
                value = focus,
                enabled = !saving,
                onChange = { focus = it },
                onFinished = {
                    focus = focus ?: 0
                    persistDraft()
                },
                onClear = {
                    focus = null
                    persistDraft()
                },
            )
            RecordScore(
                title = "達成度",
                value = goal,
                enabled = !saving,
                onChange = { goal = it },
                onFinished = {
                    goal = goal ?: 0
                    persistDraft()
                },
                onClear = {
                    goal = null
                    persistDraft()
                },
            )
            OutlinedTextField(
                value = review,
                onValueChange = {
                    if (it.length <= 2_000) {
                        review = it
                        persistDraft()
                    }
                },
                modifier = Modifier.fillMaxWidth(),
                label = { Text("レビュー（任意）") },
                minLines = 3,
                maxLines = 6,
                enabled = !saving,
            )
        }
        Button(
            onClick = { onSave(input(keepDraftText = false)) },
            enabled = valid && !saving,
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
        ) { Text(if (saving) "保存中…" else "保存") }
        if (isNew) {
            OutlinedButton(
                onClick = { onSave(input(keepDraftText = false).copy(focusScore = null, goalScore = null)) },
                enabled = valid && !saving,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
            ) { Text("評価せず保存") }
        }
        Spacer(Modifier.height(4.dp))
    }

    if (confirmDiscard) {
        AlertDialog(
            onDismissRequest = { confirmDiscard = false },
            title = { Text("この記録を破棄しますか？") },
            text = { Text("レビューと区間ログも削除されます。") },
            dismissButton = { TextButton(onClick = { confirmDiscard = false }) { Text("キャンセル") } },
            confirmButton = {
                TextButton(onClick = {
                    confirmDiscard = false
                    onDiscard()
                }) { Text("破棄") }
            },
        )
    }
}

@Composable
private fun RecordHeading(title: String, action: (@Composable () -> Unit)? = null) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            text = title,
            modifier = Modifier.weight(1f),
            style = MaterialTheme.typography.headlineSmall,
        )
        action?.invoke()
    }
}

@Composable
private fun RecordMessage(message: String?) {
    if (message != null) {
        Text(message, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
private fun RecordDurationFields(
    title: String,
    hours: String,
    minutes: String,
    seconds: String,
    onHours: (String) -> Unit,
    onMinutes: (String) -> Unit,
    onSeconds: (String) -> Unit,
    enabled: Boolean,
) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(title, style = MaterialTheme.typography.titleSmall)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            RecordNumberField(hours, onHours, "$title・時", "時", 999_999, Modifier.weight(1.6f), enabled)
            RecordNumberField(minutes, onMinutes, "$title・分", "分", 59, Modifier.weight(1f), enabled)
            RecordNumberField(seconds, onSeconds, "$title・秒", "秒", 59, Modifier.weight(1f), enabled)
        }
        if (durationMillis(hours, minutes, seconds) == null) {
            RecordMessage("時は0〜999999、分と秒は0〜59で指定してください。")
        }
    }
}

@Composable
private fun RecordNumberField(
    value: String,
    onChange: (String) -> Unit,
    description: String,
    label: String,
    limit: Int,
    modifier: Modifier,
    enabled: Boolean,
) {
    OutlinedTextField(
        value = value,
        onValueChange = { if (it.length <= limit.toString().length && it.all { char -> char in '0'..'9' }) onChange(it) },
        modifier = modifier.semantics { contentDescription = description },
        label = { Text(label) },
        singleLine = true,
        isError = value.toIntOrNull()?.let { it in 0..limit } != true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
        enabled = enabled,
    )
}

@Composable
private fun RecordScore(
    title: String,
    value: Int?,
    enabled: Boolean,
    onChange: (Int) -> Unit,
    onFinished: () -> Unit,
    onClear: () -> Unit,
) {
    val displayValue = value?.toString() ?: "未評価"
    Column {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 48.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("$title　$displayValue", style = MaterialTheme.typography.titleSmall)
            if (value != null) {
                TextButton(onClick = onClear, enabled = enabled) { Text("未評価にする") }
            }
        }
        Slider(
            value = (value ?: 0).toFloat(),
            onValueChange = { onChange(it.roundToInt()) },
            onValueChangeFinished = onFinished,
            valueRange = 0f..10f,
            steps = 9,
            enabled = enabled,
            modifier = Modifier.fillMaxWidth().semantics {
                contentDescription = title
                stateDescription = displayValue
            },
        )
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text("0", style = MaterialTheme.typography.labelMedium)
            Text("10", style = MaterialTheme.typography.labelMedium)
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun RecordDateDialog(
    initial: RecordDates,
    onDismiss: () -> Unit,
    onSelect: (RecordDates) -> Unit,
) {
    val state = rememberDateRangePickerState(
        initialSelectedStartDateMillis = initial.first.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli(),
        initialSelectedEndDateMillis = initial.last.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli(),
    )
    val first = state.selectedStartDateMillis?.localDate(ZoneOffset.UTC)
    val last = state.selectedEndDateMillis?.localDate(ZoneOffset.UTC)
    DatePickerDialog(
        onDismissRequest = onDismiss,
        confirmButton = {
            TextButton(
                onClick = { if (first != null && last != null) onSelect(RecordDates(first, last)) },
                enabled = first != null && last != null,
            ) { Text("適用") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("キャンセル") } },
    ) {
        DateRangePicker(
            state = state,
            modifier = Modifier.heightIn(max = 510.dp),
            title = { Text("記録の期間", Modifier.padding(horizontal = 24.dp, vertical = 16.dp)) },
        )
    }
}

@Composable
private fun RecordDayChart(
    dates: RecordDates,
    workByDate: Map<LocalDate, Long>,
) {
    val peak = workByDate.values.maxOrNull()?.coerceAtLeast(1) ?: 1
    val days = (ChronoUnit.DAYS.between(dates.first, dates.last) + 1).toInt().coerceAtLeast(0)
    val barColor = MaterialTheme.colorScheme.primary
    val baselineColor = MaterialTheme.colorScheme.outlineVariant
    val scroll = rememberLazyListState()
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("日別の作業時間", style = MaterialTheme.typography.titleSmall)
        LazyRow(state = scroll, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            items(days, key = { index -> dates.first.plusDays(index.toLong()).toEpochDay() }) { index ->
                val date = dates.first.plusDays(index.toLong())
                val work = workByDate[date] ?: 0
                Column(
                    modifier = Modifier
                        .width(72.dp)
                        .semantics { contentDescription = "$date 作業時間 ${formatRecordDuration(work)}" },
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Canvas(Modifier.width(28.dp).height(60.dp)) {
                        val height = (size.height * (work.toDouble() / peak).toFloat()).coerceAtLeast(1.dp.toPx())
                        drawRoundRect(
                            color = if (work > 0) barColor else baselineColor,
                        topLeft = Offset(0f, size.height - height),
                        size = Size(size.width, height),
                        cornerRadius = CornerRadius(4.dp.toPx()),
                        )
                    }
                    Spacer(Modifier.height(4.dp))
                    Text(recordShortDateFormat.format(date), style = MaterialTheme.typography.labelSmall)
                    Text(
                        formatRecordDuration(work),
                        style = MaterialTheme.typography.labelSmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}
