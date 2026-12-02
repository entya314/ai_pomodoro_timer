package com.aiwork.pomodoro.ui

import android.os.SystemClock
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import com.aiwork.pomodoro.model.AppSettings
import com.aiwork.pomodoro.model.DraftStep
import com.aiwork.pomodoro.model.Kind
import com.aiwork.pomodoro.model.Plan
import com.aiwork.pomodoro.model.Preset
import com.aiwork.pomodoro.model.SetupDraft
import com.aiwork.pomodoro.model.SoundKind
import com.aiwork.pomodoro.model.Step
import com.aiwork.pomodoro.model.TimerState
import com.aiwork.pomodoro.model.TransitionMode
import com.aiwork.pomodoro.model.formatDuration
import com.aiwork.pomodoro.timer.TimerCommand
import com.aiwork.pomodoro.timer.TimerUiState
import kotlinx.coroutines.delay
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlin.math.abs

private val inputKeyboard = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Next)
private val clockFormat = DateTimeFormatter.ofPattern("HH:mm")
private val fullClockFormat = DateTimeFormatter.ofPattern("yyyy/MM/dd HH:mm")

private fun displayClock(wallMs: Long): String =
    Instant.ofEpochMilli(wallMs).atZone(ZoneId.systemDefault()).format(clockFormat)

private fun displayEndClock(wallMs: Long, now: Long): String {
    val zone = ZoneId.systemDefault()
    val end = Instant.ofEpochMilli(wallMs).atZone(zone)
    val today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
    return end.format(if (end.toLocalDate() == today) clockFormat else fullClockFormat)
}

private fun timerHours(seconds: Long) = formatDuration(seconds, hours = true)

private fun String.asDurationPart(max: Int): Int? = toIntOrNull()?.takeIf { it in 0..max }

@Composable
private fun NumberInput(
    value: String,
    onChange: (String) -> Unit,
    label: String,
    modifier: Modifier = Modifier,
    error: Boolean = false,
) {
    OutlinedTextField(
        value = value,
        onValueChange = onChange,
        modifier = modifier,
        label = { Text(label) },
        singleLine = true,
        keyboardOptions = inputKeyboard,
        isError = error,
    )
}

@Composable
private fun ConfirmTimerAction(
    title: String,
    message: String? = null,
    confirmLabel: String = "確認",
    cancel: () -> Unit,
    confirm: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = cancel,
        title = { Text(title) },
        text = message?.let { { Text(it) } },
        confirmButton = { TextButton(onClick = confirm) { Text(confirmLabel) } },
        dismissButton = { TextButton(onClick = cancel) { Text("キャンセル") } },
    )
}

@Composable
private fun CountdownDial(
    remaining: String,
    elapsed: String,
    progress: Float,
    accent: Color,
    durationLabel: String,
    modifier: Modifier = Modifier,
) {
    val track = MaterialTheme.colorScheme.surfaceVariant
    Box(
        modifier = modifier
            .widthIn(max = 320.dp)
            .fillMaxWidth()
            .aspectRatio(1f)
            .semantics(mergeDescendants = true) {
                progressBarRangeInfo = ProgressBarRangeInfo(progress, 0f..1f)
            },
        contentAlignment = Alignment.Center,
    ) {
        Canvas(Modifier.fillMaxSize()) {
            val stroke = 12.dp.toPx()
            val inset = stroke / 2
            drawCircle(track, radius = size.minDimension / 2 - inset, style = Stroke(stroke))
            if (progress > 0) {
                drawArc(
                    color = accent,
                    startAngle = -90f,
                    sweepAngle = 360f * progress,
                    useCenter = false,
                    topLeft = Offset(inset, inset),
                    size = Size(size.width - stroke, size.height - stroke),
                    style = Stroke(stroke, cap = StrokeCap.Round),
                )
            }
        }
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(
                text = durationLabel,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.labelLarge,
            )
            Text(
                text = remaining,
                style = MaterialTheme.typography.displayMedium.copy(
                    fontWeight = FontWeight.Bold,
                    fontFeatureSettings = "tnum",
                ),
                textAlign = TextAlign.Center,
            )
            if (elapsed.isNotEmpty()) Text("経過 $elapsed", style = MaterialTheme.typography.bodySmall)
        }
    }
}

private const val STEP_KEY_PREFIX = "timer-step-"

private class StepDrag {
    var source by mutableIntStateOf(-1)
        private set
    var target by mutableIntStateOf(-1)
        private set
    var translation by mutableFloatStateOf(0f)
        private set

    fun start(index: Int) {
        source = index
        target = index
        translation = 0f
    }

    fun move(delta: Float, list: LazyListState) {
        translation += delta
        val center = center(list) ?: return
        target = list.layoutInfo.visibleItemsInfo.mapNotNull { item ->
            val key = item.key as? String ?: return@mapNotNull null
            if (!key.startsWith(STEP_KEY_PREFIX)) return@mapNotNull null
            val index = key.removePrefix(STEP_KEY_PREFIX).toIntOrNull() ?: return@mapNotNull null
            index to abs(center - (item.offset + item.size / 2f))
        }.minByOrNull { it.second }?.first ?: source
    }

    fun center(list: LazyListState): Float? = list.layoutInfo.visibleItemsInfo
        .firstOrNull { it.key == "$STEP_KEY_PREFIX$source" }
        ?.let { it.offset + it.size / 2f + translation }

    fun clear() {
        source = -1
        target = -1
        translation = 0f
    }
}

@Composable
private fun DragHandle(
    index: Int,
    count: Int,
    list: LazyListState,
    drag: StepDrag,
    move: (Int, Int) -> Unit,
) {
    val currentMove by rememberUpdatedState(move)
    val dot = MaterialTheme.colorScheme.onSurfaceVariant
    Canvas(
        Modifier
            .size(48.dp)
            .semantics {
                contentDescription = "区間${index + 1}を並べ替え"
                customActions = buildList {
                    if (index > 0) add(CustomAccessibilityAction("上へ移動") {
                        currentMove(index, index - 1)
                        true
                    })
                    if (index < count - 1) add(CustomAccessibilityAction("下へ移動") {
                        currentMove(index, index + 1)
                        true
                    })
                }
            }
            .pointerInput(index, count, list, drag) {
                detectDragGestures(
                    onDragStart = { drag.start(index) },
                    onDrag = { change, amount ->
                        change.consume()
                        drag.move(amount.y, list)
                    },
                    onDragEnd = {
                        val target = drag.target
                        drag.clear()
                        if (target in 0 until count && target != index) currentMove(index, target)
                    },
                    onDragCancel = { drag.clear() },
                )
            },
    ) {
        for (column in -1..1 step 2) {
            for (row in -1..1) {
                drawCircle(dot, 1.7.dp.toPx(), center + Offset(column * 3.dp.toPx(), row * 6.dp.toPx()))
            }
        }
    }
}

@Composable
fun TimerSetupScreen(
    draft: SetupDraft,
    presets: List<Preset>,
    onDraft: (SetupDraft) -> Unit,
    onSavePreset: (String, Plan, Long?) -> Unit,
    onDeletePreset: (Long) -> Unit,
    onStart: (Plan, Preset?) -> Unit,
    modifier: Modifier = Modifier,
    starting: Boolean = false,
    settings: AppSettings = AppSettings(),
) {
    val plan = draft.toPlan()
    val preset = presets.firstOrNull { it.id == draft.presetId }
    val savedDraft = preset?.plan?.toDraft(preset.id) ?: SetupDraft()
    val isEdited = draft != savedDraft
    val list = rememberLazyListState()
    val drag = remember { StepDrag() }
    val focus = LocalFocusManager.current
    var managePresets by rememberSaveable { mutableStateOf(false) }
    var presetToLoad by rememberSaveable { mutableStateOf<Long?>(null) }
    var presetToDelete by rememberSaveable { mutableStateOf<Long?>(null) }
    var overwrite by rememberSaveable { mutableStateOf(false) }
    var editPresetName by rememberSaveable { mutableStateOf(false) }
    var renaming by rememberSaveable { mutableStateOf(false) }
    var presetName by rememberSaveable { mutableStateOf("") }

    fun moveStep(from: Int, to: Int) {
        focus.clearFocus()
        onDraft(draft.copy(steps = draft.steps.toMutableList().apply { add(to, removeAt(from)) }))
    }

    Column(modifier.fillMaxSize()) {
        LazyColumn(
            state = list,
            modifier = Modifier.weight(1f).fillMaxWidth(),
            contentPadding = PaddingValues(horizontal = 20.dp, vertical = 20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item(key = "title") {
                Text("タイマー", style = MaterialTheme.typography.headlineLarge, fontWeight = FontWeight.Bold)
            }
            item(key = "presets") {
                OutlinedCard(Modifier.fillMaxWidth()) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text("プリセット", style = MaterialTheme.typography.labelMedium)
                            Text(preset?.name ?: "未選択", style = MaterialTheme.typography.titleMedium)
                        }
                        TextButton(onClick = { managePresets = true }) { Text("管理") }
                    }
                }
            }
            item(key = "steps-heading") {
                Text("区間", style = MaterialTheme.typography.titleLarge)
            }
            itemsIndexed(draft.steps, key = { index, _ -> "$STEP_KEY_PREFIX$index" }) { index, step ->
                val updateStep: (DraftStep) -> Unit = { replacement ->
                    onDraft(draft.copy(steps = draft.steps.toMutableList().apply { set(index, replacement) }))
                }
                val highlighted = drag.target == index && drag.source != index
                StepEditor(
                    step = step,
                    index = index,
                    count = draft.steps.size,
                    list = list,
                    drag = drag,
                    highlighted = highlighted,
                    onEdit = updateStep,
                    onMove = ::moveStep,
                    onDuplicate = {
                        onDraft(draft.copy(steps = draft.steps.toMutableList().apply { add(index + 1, step) }))
                    },
                    onDelete = {
                        onDraft(draft.copy(steps = draft.steps.toMutableList().apply { removeAt(index) }))
                    },
                    modifier = Modifier
                        .zIndex(if (drag.source == index) 1f else 0f)
                        .graphicsLayer { translationY = if (drag.source == index) drag.translation else 0f },
                )
            }
            item(key = "add-step") {
                OutlinedButton(
                    onClick = {
                        val titles = draft.steps.map { it.title }.toSet()
                        val title = (1..50).map { "${Kind.WORK.label}$it" }.first { it !in titles }
                        onDraft(draft.copy(steps = draft.steps + DraftStep(title = title)))
                    },
                    enabled = draft.steps.size < 50,
                    modifier = Modifier.fillMaxWidth(),
                ) { Text("区間を追加") }
            }
            item(key = "repeats") {
                RepeatEditor(draft, onDraft)
            }
            item(key = "totals") {
                if (plan != null) {
                    PlanSummary(plan, settings)
                } else if (
                    draft.steps.isNotEmpty() && draft.steps.all { it.kind == Kind.REST } &&
                    !draft.infinite && draft.repeats.toIntOrNull() == 1 && draft.omitFinalRest
                ) {
                    Text("最終休憩を省略すると実行する区間がありません。", color = MaterialTheme.colorScheme.error)
                }
            }
        }
        Surface(tonalElevation = 2.dp) {
            Button(
                onClick = { if (plan != null && !starting) onStart(plan, preset) },
                modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 12.dp).heightIn(min = 52.dp),
                enabled = plan != null && !starting,
            ) {
                Text(if (starting) "開始中…" else "開始")
            }
        }
    }

    if (managePresets) {
        AlertDialog(
            onDismissRequest = { managePresets = false },
            title = { Text("プリセット管理") },
            text = {
                Column(Modifier.heightIn(max = 320.dp).verticalScroll(rememberScrollState())) {
                    if (presets.isEmpty()) Text("保存されたプリセットはありません。")
                    presets.forEach { item ->
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Text(item.name, Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
                            TextButton(onClick = {
                                managePresets = false
                                if (isEdited && item.plan.toDraft(item.id) != draft) presetToLoad = item.id
                                else onDraft(item.plan.toDraft(item.id))
                            }) { Text("読込") }
                            var menuExpanded by remember(item.id) { mutableStateOf(false) }
                            Box {
                                TextButton(
                                    onClick = { menuExpanded = true },
                                    modifier = Modifier.semantics { contentDescription = "${item.name}の操作" },
                                ) { Text("⋮") }
                                DropdownMenu(
                                    expanded = menuExpanded,
                                    onDismissRequest = { menuExpanded = false },
                                ) {
                                    DropdownMenuItem(text = { Text("改名") }, onClick = {
                                        menuExpanded = false
                                        managePresets = false
                                        renaming = true
                                        presetName = item.name
                                        presetToLoad = item.id
                                        editPresetName = true
                                    })
                                    DropdownMenuItem(text = { Text("削除") }, onClick = {
                                        menuExpanded = false
                                        managePresets = false
                                        presetToDelete = item.id
                                    })
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(enabled = plan != null, onClick = {
                    managePresets = false
                    renaming = false
                    presetName = ""
                    editPresetName = true
                }) { Text("新規保存") }
            },
            dismissButton = {
                Row {
                    if (preset != null) {
                        TextButton(enabled = plan != null, onClick = {
                            managePresets = false
                            overwrite = true
                        }) { Text("上書き") }
                    }
                    TextButton(onClick = { managePresets = false }) { Text("閉じる") }
                }
            },
        )
    }

    val selectedForAction = presets.firstOrNull { it.id == presetToLoad }
    if (editPresetName) {
        val chosenName = presetName.trim()
        val duplicate = presets.any { it.name == chosenName && (!renaming || it.id != selectedForAction?.id) }
        val namedPlan = if (renaming) selectedForAction?.plan else plan
        val closeEditor = {
            editPresetName = false
            presetToLoad = null
        }
        AlertDialog(
            onDismissRequest = closeEditor,
            title = { Text(if (renaming) "プリセットを改名" else "プリセットを保存") },
            text = {
                OutlinedTextField(
                    value = presetName,
                    onValueChange = { presetName = it.take(50) },
                    label = { Text("名前") },
                    singleLine = true,
                    isError = duplicate,
                    supportingText = if (duplicate) ({ Text("同じ名前が使われています。") }) else null,
                )
            },
            confirmButton = {
                TextButton(
                    enabled = chosenName.isNotEmpty() && !duplicate && namedPlan != null,
                    onClick = {
                        if (namedPlan != null) onSavePreset(chosenName, namedPlan, selectedForAction?.id)
                        closeEditor()
                    },
                ) { Text("保存") }
            },
            dismissButton = { TextButton(onClick = closeEditor) { Text("キャンセル") } },
        )
    } else if (selectedForAction != null) {
        ConfirmTimerAction(
            title = "プリセットを読み込みますか？",
            message = "未保存の編集が「${selectedForAction.name}」の設定に置き換わります。",
            confirmLabel = "読込",
            cancel = { presetToLoad = null },
            confirm = {
                onDraft(selectedForAction.plan.toDraft(selectedForAction.id))
                presetToLoad = null
            },
        )
    }

    val delete = presets.firstOrNull { it.id == presetToDelete }
    if (delete != null) {
        ConfirmTimerAction(
            title = "プリセットを削除しますか？",
            message = delete.name,
            confirmLabel = "削除",
            cancel = { presetToDelete = null },
            confirm = {
                onDeletePreset(delete.id)
                presetToDelete = null
            },
        )
    }

    if (overwrite && preset != null && plan != null) {
        ConfirmTimerAction(
            title = "プリセットを上書きしますか？",
            message = preset.name,
            confirmLabel = "上書き",
            cancel = { overwrite = false },
            confirm = {
                onSavePreset(preset.name, plan, preset.id)
                overwrite = false
            },
        )
    }
}

@Composable
private fun StepEditor(
    step: DraftStep,
    index: Int,
    count: Int,
    list: LazyListState,
    drag: StepDrag,
    highlighted: Boolean,
    onEdit: (DraftStep) -> Unit,
    onMove: (Int, Int) -> Unit,
    onDuplicate: () -> Unit,
    onDelete: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val minute = step.minutes.asDurationPart(999)
    val second = step.seconds.asDurationPart(59)
    val zero = minute == 0 && second == 0
    var menuExpanded by remember { mutableStateOf(false) }
    OutlinedCard(
        modifier.fillMaxWidth(),
        colors = CardDefaults.outlinedCardColors(
            containerColor = if (highlighted) MaterialTheme.colorScheme.secondaryContainer
                else MaterialTheme.colorScheme.surface,
        ),
    ) {
        Column(
            Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                DragHandle(index, count, list, drag, onMove)
                OutlinedTextField(
                    value = step.title,
                    onValueChange = { onEdit(step.copy(title = it.take(200))) },
                    modifier = Modifier.weight(1f),
                    label = { Text("タイトル") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
                )
                Box {
                    IconButton(
                        onClick = { menuExpanded = true },
                        modifier = Modifier.semantics { contentDescription = "区間${index + 1}の操作" },
                    ) { Text("⋮") }
                    DropdownMenu(expanded = menuExpanded, onDismissRequest = { menuExpanded = false }) {
                        DropdownMenuItem(text = { Text("複製") }, enabled = count < 50, onClick = {
                            menuExpanded = false
                            onDuplicate()
                        })
                        DropdownMenuItem(text = { Text("削除") }, enabled = count > 1, onClick = {
                            menuExpanded = false
                            onDelete()
                        })
                        DropdownMenuItem(text = { Text("上へ移動") }, enabled = index > 0, onClick = {
                            menuExpanded = false
                            onMove(index, index - 1)
                        })
                        DropdownMenuItem(text = { Text("下へ移動") }, enabled = index < count - 1, onClick = {
                            menuExpanded = false
                            onMove(index, index + 1)
                        })
                    }
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                KindPicker(step.kind, { onEdit(step.copy(kind = it)) }, Modifier.weight(1.2f))
                NumberInput(step.minutes, { onEdit(step.copy(minutes = it.take(8))) }, "分", Modifier.weight(1f), minute == null || zero)
                NumberInput(step.seconds, { onEdit(step.copy(seconds = it.take(8))) }, "秒", Modifier.weight(1f), second == null || zero)
            }
            if (minute == null || second == null || zero) {
                Text(
                    text = if (zero) "1秒以上に設定してください。" else "分は0〜999、秒は0〜59で入力してください。",
                    modifier = Modifier.padding(top = 4.dp),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun KindPicker(value: Kind, select: (Kind) -> Unit, modifier: Modifier = Modifier) {
    var expanded by remember { mutableStateOf(false) }
    ExposedDropdownMenuBox(expanded, onExpandedChange = { expanded = it }, modifier = modifier) {
        OutlinedTextField(
            value = value.label,
            onValueChange = {},
            readOnly = true,
            modifier = Modifier.menuAnchor(MenuAnchorType.PrimaryNotEditable).fillMaxWidth(),
            label = { Text("種別") },
            singleLine = true,
        )
        ExposedDropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            Kind.entries.forEach { kind ->
                DropdownMenuItem(text = { Text(kind.label) }, onClick = {
                    expanded = false
                    select(kind)
                })
            }
        }
    }
}

@Composable
private fun RepeatEditor(draft: SetupDraft, onDraft: (SetupDraft) -> Unit) {
    val invalid = (draft.repeats.toIntOrNull() ?: 0) !in 1..999
    OutlinedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("繰り返し", style = MaterialTheme.typography.titleMedium)
            SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                listOf(false, true).forEachIndexed { index, infinite ->
                    SegmentedButton(
                        selected = draft.infinite == infinite,
                        onClick = { onDraft(draft.copy(infinite = infinite)) },
                        shape = SegmentedButtonDefaults.itemShape(index, 2),
                        label = { Text(if (infinite) "無限" else "有限") },
                    )
                }
            }
            if (!draft.infinite) {
                NumberInput(draft.repeats, { onDraft(draft.copy(repeats = it.take(8))) }, "周回数", Modifier.fillMaxWidth(), invalid)
                if (invalid) Text(
                    "1〜999周の範囲で入力してください。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("最終周の末尾休憩を省略", Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                Switch(
                    checked = draft.omitFinalRest && !draft.infinite,
                    onCheckedChange = { onDraft(draft.copy(omitFinalRest = it)) },
                    enabled = !draft.infinite,
                    modifier = Modifier.semantics { contentDescription = "最終周の末尾休憩を省略" },
                )
            }
        }
    }
}

@Composable
private fun PlanSummary(plan: Plan, settings: AppSettings) {
    val totals = plan.totals()
    OutlinedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("計画時間", style = MaterialTheme.typography.titleMedium)
            SummaryValue("1周", timerHours(totals.perCycleSec))
            SummaryValue("作業合計", totals.workSec?.let(::timerHours) ?: "—")
            SummaryValue("休憩合計", totals.restSec?.let(::timerHours) ?: "—")
            HorizontalDivider(Modifier.padding(vertical = 4.dp))
            SummaryValue("合計", totals.totalSec?.let(::timerHours) ?: "—", emphasized = true)
            SummaryValue("アラーム待機（予定）", plannedAlarmWait(plan, settings)?.let(::timerHours) ?: "—")
        }
    }
}

private fun plannedAlarmWait(plan: Plan, settings: AppSettings): Long? {
    val repeats = plan.repeatCount ?: return null
    if (settings.transitionMode != TransitionMode.AFTER_ALARM) return 0L

    val finalCycle = if (plan.omitFinalRest) plan.steps.dropLastWhile { it.kind == Kind.REST } else plan.steps
    val finalStep = finalCycle.lastOrNull() ?: plan.steps.last()
    val endingCounts = Kind.entries.associateWith { kind ->
        (repeats.toLong() - 1) * plan.steps.count { it.kind == kind } +
            finalCycle.count { it.kind == kind } - if (finalStep.kind == kind) 1L else 0L
    }
    val workRings = settings.vibration || (settings.volumePercent > 0 && settings.workSound.kind != SoundKind.SILENT)
    val restRings = settings.vibration || (settings.volumePercent > 0 && settings.restSound.kind != SoundKind.SILENT)
    val workAlarmCount = if (workRings) endingCounts.getValue(Kind.WORK) else 0L
    val restAlarmCount = if (restRings) endingCounts.getValue(Kind.REST) else 0L
    return (workAlarmCount + restAlarmCount) * settings.alarmDurationSec
}

@Composable
private fun SummaryValue(label: String, value: String, emphasized: Boolean = false) {
    Row(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val style = if (emphasized) MaterialTheme.typography.titleMedium else MaterialTheme.typography.bodyMedium
        Text(label, Modifier.weight(1f), style = style)
        Text(value, style = style.copy(fontFeatureSettings = "tnum"), textAlign = TextAlign.End)
    }
}

@Composable
fun TimerRunningScreen(
    state: TimerUiState,
    onCommand: (TimerCommand) -> Unit,
    onBackground: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var confirmEnd by rememberSaveable { mutableStateOf(false) }
    var confirmBackground by rememberSaveable { mutableStateOf(false) }
    var lastSkipMono by remember(state.sessionId) { mutableLongStateOf(-1_000L) }
    val now by produceState(System.currentTimeMillis()) {
        while (true) {
            val wall = System.currentTimeMillis()
            value = wall
            delay(1_000 - wall.mod(1_000L))
        }
    }
    val sessionId = state.sessionId
    val step = state.currentStep
    val running = state.state == TimerState.RUNNING
    val paused = state.state == TimerState.PAUSED
    val waiting = state.state == TimerState.WAITING
    val duringAlarm = state.state == TimerState.ALARM
    val rest = step?.kind == Kind.REST
    val accent = if (rest) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.primary
    val accentContainer = if (rest) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.primaryContainer
    val onAccentContainer = if (rest) MaterialTheme.colorScheme.onSecondaryContainer else MaterialTheme.colorScheme.onPrimaryContainer
    val accentContent = if (rest) MaterialTheme.colorScheme.onSecondary else MaterialTheme.colorScheme.onPrimary
    val accentButton = ButtonDefaults.buttonColors(containerColor = accent, contentColor = accentContent)
    val kindLabel = step?.kind?.label ?: "タイマー"
    val pending = duringAlarm || waiting
    val title = when {
        duringAlarm -> "アラーム鳴動中"
        waiting -> "次の区間を開始できます"
        else -> step?.title?.ifBlank { null } ?: if (rest) "休憩中" else "作業中"
    }
    val displayElapsed = state.elapsedMs.coerceIn(0, state.durationMs.coerceAtLeast(0))
    val remaining = (state.remainingMs.coerceAtLeast(0) + 999) / 1_000
    val progress = if (state.durationMs > 0) (displayElapsed.toDouble() / state.durationMs).toFloat() else 0f

    BackHandler { confirmBackground = true }

    Column(
        modifier = modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = { confirmBackground = true }) { Text("戻る") }
            Spacer(Modifier.weight(1f))
            Text(displayClock(now), style = MaterialTheme.typography.titleMedium.copy(fontFeatureSettings = "tnum"))
        }
        Surface(color = accentContainer, contentColor = onAccentContainer, shape = CircleShape) {
            Text(
                if (paused) "$kindLabel · 一時停止中" else kindLabel,
                Modifier.padding(horizontal = 18.dp, vertical = 7.dp),
                style = MaterialTheme.typography.labelLarge,
            )
        }
        Text(
            title,
            style = MaterialTheme.typography.headlineSmall,
            fontWeight = FontWeight.SemiBold,
            textAlign = TextAlign.Center,
        )
        if (step != null) {
            val cycles = state.repeatCount?.let { "全${it}周" } ?: "∞"
            Text(
                "${state.cycleNo}周目 / $cycles　·　区間 ${state.stepIndex + 1}",
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodyMedium,
            )
        }
        CountdownDial(
            remaining = if (pending && step != null) formatDuration(step.durationSec.toLong()) else formatDuration(remaining),
            elapsed = if (pending) "" else "${formatDuration(displayElapsed / 1_000)} / ${formatDuration(state.durationMs / 1_000)}",
            progress = progress.coerceIn(0f, 1f),
            accent = accent,
            durationLabel = if (pending) "次の区間の時間" else "残り時間",
        )
        OutlinedCard(Modifier.fillMaxWidth()) {
            Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                SummaryValue("次の区間", describeStep(state.nextStep))
                SummaryValue("累計作業時間", timerHours(state.totalWorkMs / 1_000))
                SummaryValue("終了予定", state.estimatedEndAt?.let { displayEndClock(it, now) } ?: "—")
            }
        }

        state.error?.let { error ->
            Surface(
                modifier = Modifier.fillMaxWidth(),
                color = MaterialTheme.colorScheme.errorContainer,
                contentColor = MaterialTheme.colorScheme.onErrorContainer,
                shape = RoundedCornerShape(12.dp),
            ) {
                Row(Modifier.padding(start = 16.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(error, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                    TextButton(onClick = { onCommand(TimerCommand.Retry) }) { Text("再試行") }
                }
            }
        }

        if (sessionId != null) {
            val enabled = state.error == null
            if (running || paused) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = {
                            onCommand(if (running) TimerCommand.Pause(sessionId, state.generation)
                                else TimerCommand.Resume(sessionId, state.generation))
                        },
                        colors = accentButton,
                        enabled = enabled,
                        modifier = Modifier.weight(1f).heightIn(min = 52.dp),
                    ) { Text(if (running) "一時停止" else "再開") }
                    OutlinedButton(
                        onClick = {
                            val at = SystemClock.elapsedRealtime()
                            if (at - lastSkipMono >= 350) {
                                lastSkipMono = at
                                onCommand(TimerCommand.Skip(sessionId, state.generation))
                            }
                        },
                        enabled = enabled,
                        modifier = Modifier.weight(1f).heightIn(min = 52.dp),
                    ) { Text("スキップ") }
                }
            }
            if (waiting) {
                Button(
                    onClick = { onCommand(TimerCommand.Next(sessionId, state.generation)) },
                    colors = accentButton,
                    enabled = enabled,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp),
                ) { Text("次を開始") }
            }
            state.alarmToken?.let { token ->
                OutlinedButton(
                    onClick = { onCommand(TimerCommand.StopAlarm(token)) },
                    enabled = enabled,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                ) { Text("音を停止") }
            }
            if (running || paused || waiting || duringAlarm) {
                TextButton(
                    onClick = { confirmEnd = true },
                    enabled = enabled,
                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                ) { Text("終了") }
            }
        }
    }

    if (confirmEnd && sessionId != null) {
        ConfirmTimerAction(
            title = "作業を終了しますか？",
            confirmLabel = "終了",
            cancel = { confirmEnd = false },
            confirm = {
                confirmEnd = false
                onCommand(TimerCommand.End(sessionId))
            },
        )
    }
    if (confirmBackground) {
        ConfirmTimerAction(
            title = "バックグラウンドで継続",
            message = "通知からタイマー画面に戻れます。",
            confirmLabel = "継続",
            cancel = { confirmBackground = false },
            confirm = {
                confirmBackground = false
                onBackground()
            },
        )
    }
}

private fun describeStep(step: Step?): String = if (step == null) {
    "全体終了"
} else {
    buildString {
        append(step.kind.label)
        if (step.title.isNotBlank()) append("　${step.title}")
        append("　${formatDuration(step.durationSec.toLong())}")
    }
}
