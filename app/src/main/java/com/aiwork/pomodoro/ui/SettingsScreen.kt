package com.aiwork.pomodoro.ui

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.OpenableColumns
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.core.app.NotificationManagerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import com.aiwork.pomodoro.audio.AlarmPlayer
import com.aiwork.pomodoro.audio.AndroidAlarmCatalog
import com.aiwork.pomodoro.model.AppSettings
import com.aiwork.pomodoro.model.Sound
import com.aiwork.pomodoro.model.SoundKind
import com.aiwork.pomodoro.model.ThemeMode
import com.aiwork.pomodoro.model.TransitionMode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
fun SettingsScreen(
    settings: AppSettings,
    player: AlarmPlayer,
    busy: Boolean,
    onUpdate: ((AppSettings) -> AppSettings) -> Unit,
    onBackup: () -> Unit,
    onRestore: () -> Unit,
    onRequestNotifications: () -> Unit,
) {
    val context = LocalContext.current
    var activeSelection by rememberSaveable { mutableStateOf<AlarmSlot?>(null) }
    var fileSelection by rememberSaveable { mutableStateOf<AlarmSlot?>(null) }
    var previewing by remember { mutableStateOf<AlarmSlot?>(null) }
    var fileError by remember { mutableStateOf<String?>(null) }
    var restoreConfirmation by rememberSaveable { mutableStateOf(false) }
    var duration by rememberSaveable { mutableStateOf(settings.alarmDurationSec.toString()) }
    var durationFocused by remember { mutableStateOf(false) }
    var displayedVolume by remember { mutableStateOf(settings.volumePercent.toFloat()) }
    var notificationsEnabled by remember { mutableStateOf(notificationsEnabled(context)) }
    var unrestrictedBattery by remember { mutableStateOf(hasUnrestrictedBattery(context)) }

    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        notificationsEnabled = notificationsEnabled(context)
        unrestrictedBattery = hasUnrestrictedBattery(context)
    }
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) {
        player.stopPreview()
        previewing = null
    }
    LaunchedEffect(settings.alarmDurationSec, durationFocused) {
        if (!durationFocused) duration = settings.alarmDurationSec.toString()
    }
    LaunchedEffect(settings.volumePercent) { displayedVolume = settings.volumePercent.toFloat() }
    DisposableEffect(player) { onDispose { player.stopPreview() } }

    val filePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val slot = fileSelection
        fileSelection = null
        if (slot != null && uri != null) {
            runCatching {
                context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                Sound(SoundKind.DEVICE_FILE, uri.toString(), displayName(context, uri))
            }.onSuccess { sound ->
                fileError = null
                onUpdate { slot.replace(it, sound) }
            }.onFailure {
                fileError = "音声ファイルへのアクセスを保存できませんでした。別のファイルを選択してください。"
            }
        }
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize().padding(horizontal = 20.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        item {
            Text("設定", Modifier.padding(top = 22.dp), style = MaterialTheme.typography.headlineMedium)
        }
        item {
            SettingsSection("表示") {
                SettingsChoice("テーマ", settings.theme, ThemeMode.entries, ThemeMode::display) { value ->
                    onUpdate { it.copy(theme = value) }
                }
                HorizontalDivider()
                SettingsSwitch("タイマー実行中は画面を点灯", settings.keepScreenOn) { value ->
                    onUpdate { it.copy(keepScreenOn = value) }
                }
            }
        }
        item {
            SettingsSection("アラーム") {
                SettingsChoice("次の区間を開始", settings.transitionMode, TransitionMode.entries, { it.label }) { value ->
                    onUpdate { it.copy(transitionMode = value) }
                }
                HorizontalDivider()
                AlarmSlot.entries.forEach { slot ->
                    val sound = slot.get(settings)
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(slot.label, style = MaterialTheme.typography.titleSmall)
                            Text(sound.display(), style = MaterialTheme.typography.bodyMedium)
                        }
                        TextButton(
                            onClick = { activeSelection = slot },
                            enabled = !busy,
                        ) { Text("変更") }
                        TextButton(
                            onClick = {
                                if (previewing == slot) {
                                    player.stopPreview()
                                    previewing = null
                                } else {
                                    player.stopPreview()
                                    previewing = slot
                                    player.preview(sound, settings.alarmDurationSec, settings.volumePercent) {
                                        if (previewing == slot) previewing = null
                                    }
                                }
                            },
                            enabled = !busy && sound.kind != SoundKind.SILENT && settings.volumePercent > 0,
                        ) { Text(if (previewing == slot) "停止" else "試聴") }
                    }
                }
                fileError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                HorizontalDivider()
                OutlinedTextField(
                    value = duration,
                    onValueChange = { value ->
                        if (value.length <= 3 && value.all { it in '0'..'9' }) {
                            duration = value
                            value.toIntOrNull()?.takeIf { it in 1..300 }?.let { seconds ->
                                onUpdate { it.copy(alarmDurationSec = seconds) }
                            }
                        }
                    },
                    label = { Text("鳴動時間（秒）") },
                    supportingText = { Text("1〜300秒") },
                    isError = (duration.toIntOrNull() ?: 0) !in 1..300,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().onFocusChanged { durationFocused = it.isFocused },
                )
                Text("音量 ${displayedVolume.toInt()}%")
                Slider(
                    value = displayedVolume,
                    onValueChange = { displayedVolume = it },
                    valueRange = 0f..100f,
                    onValueChangeFinished = { onUpdate { it.copy(volumePercent = displayedVolume.toInt()) } },
                )
                SettingsSwitch("アラーム時に振動", settings.vibration) { value ->
                    onUpdate { it.copy(vibration = value) }
                }
            }
        }
        item {
            SettingsSection("バックアップ") {
                Text("プリセット・記録・設定をJSONファイルに保存します。")
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = onBackup, enabled = !busy) { Text("保存") }
                    OutlinedButton(onClick = { restoreConfirmation = true }, enabled = !busy) { Text("復元") }
                    if (busy) CircularProgressIndicator()
                }
            }
        }
        item {
            SettingsSection("権限と動作状況") {
                Text(if (notificationsEnabled) "通知はオンです" else "通知はオフです。タイマーは利用できます。")
                if (!notificationsEnabled) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (Build.VERSION.SDK_INT >= 33) {
                            TextButton(onClick = onRequestNotifications) { Text("通知を許可") }
                        }
                        TextButton(onClick = {
                            context.startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                                .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName))
                        }) { Text("端末の設定") }
                    }
                }
                Text(if (unrestrictedBattery) "電池の最適化は対象外です" else "電池の最適化が有効です")
                Text(
                    "端末の省電力設定により鳴動が遅れる場合があります。アプリを強制停止した場合、次回起動時にタイマーの状態を確認します。",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
        item { Box(Modifier.padding(bottom = 8.dp)) }
    }

    activeSelection?.let { slot ->
        SoundPicker(
            slot = slot,
            onDismiss = { activeSelection = null },
            onChoose = { sound ->
                player.stopPreview()
                previewing = null
                activeSelection = null
                onUpdate { slot.replace(it, sound) }
            },
            onFile = {
                player.stopPreview()
                previewing = null
                activeSelection = null
                fileSelection = slot
                filePicker.launch(arrayOf("audio/*"))
            },
        )
    }
    if (restoreConfirmation) {
        AlertDialog(
            onDismissRequest = { restoreConfirmation = false },
            title = { Text("バックアップを復元しますか？") },
            text = { Text("現在のプリセット・記録・設定が、選んだファイルの内容で置き換わります。") },
            dismissButton = { TextButton(onClick = { restoreConfirmation = false }) { Text("キャンセル") } },
            confirmButton = {
                Button(onClick = {
                    restoreConfirmation = false
                    onRestore()
                }, enabled = !busy) { Text("ファイルを選ぶ") }
            },
        )
    }
}

@Composable
private fun SettingsSection(title: String, content: @Composable () -> Unit) {
    ElevatedCard(Modifier.fillMaxWidth()) {
        Column(
            Modifier.fillMaxWidth().padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(title, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.primary)
            content()
        }
    }
}

@Composable
private fun SettingsSwitch(title: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(title, Modifier.weight(1f))
        Switch(checked = checked, onCheckedChange = onChange)
    }
}

@Composable
private fun <T> SettingsChoice(title: String, value: T, options: List<T>, label: (T) -> String, onSelect: (T) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Row(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(title, Modifier.weight(1f))
        Box {
            TextButton(onClick = { expanded = true }) { Text(label(value)) }
            DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                options.forEach { option ->
                    DropdownMenuItem(text = { Text(label(option)) }, onClick = {
                        expanded = false
                        onSelect(option)
                    })
                }
            }
        }
    }
}

@Composable
private fun SoundPicker(slot: AlarmSlot, onDismiss: () -> Unit, onChoose: (Sound) -> Unit, onFile: () -> Unit) {
    val context = LocalContext.current
    var systemSounds by remember { mutableStateOf<List<Sound>?>(null) }
    LaunchedEffect(context) {
        systemSounds = withContext(Dispatchers.IO) {
            AndroidAlarmCatalog.list(context).map { Sound(SoundKind.SYSTEM_ALARM, it.uri, it.title) }
        }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(slot.label) },
        text = {
            LazyColumn(Modifier.fillMaxWidth().heightIn(max = 440.dp)) {
                items(builtInSounds) { sound ->
                    TextButton(onClick = { onChoose(sound) }, modifier = Modifier.fillMaxWidth()) {
                        Text(sound.display(), Modifier.fillMaxWidth())
                    }
                }
                item {
                    TextButton(onClick = onFile, modifier = Modifier.fillMaxWidth()) {
                        Text("端末の音声ファイルを選択", Modifier.fillMaxWidth())
                    }
                    HorizontalDivider()
                    Text("Android のアラーム音", Modifier.padding(top = 12.dp), style = MaterialTheme.typography.titleSmall)
                }
                val loaded = systemSounds
                if (loaded == null) item { CircularProgressIndicator(Modifier.padding(12.dp)) }
                else if (loaded.isEmpty()) item { Text("選択できるアラーム音がありません", Modifier.padding(vertical = 8.dp)) }
                else items(loaded, key = { it.uri.orEmpty() }) { sound ->
                    TextButton(onClick = { onChoose(sound) }, modifier = Modifier.fillMaxWidth()) {
                        Text(sound.display(), Modifier.fillMaxWidth())
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("閉じる") } },
    )
}

private enum class AlarmSlot(val label: String) {
    WORK("作業終了音"),
    REST("休憩終了音"),
    FINISH("全体終了音");

    fun get(settings: AppSettings) = when (this) {
        WORK -> settings.workSound
        REST -> settings.restSound
        FINISH -> settings.finishSound
    }

    fun replace(settings: AppSettings, sound: Sound) = when (this) {
        WORK -> settings.copy(workSound = sound)
        REST -> settings.copy(restSound = sound)
        FINISH -> settings.copy(finishSound = sound)
    }
}

private val builtInSounds = listOf(SoundKind.BEEP, SoundKind.BUILTIN_1, SoundKind.BUILTIN_2, SoundKind.SILENT).map { Sound(it) }

private fun ThemeMode.display() = when (this) {
    ThemeMode.SYSTEM -> "端末に従う"
    ThemeMode.LIGHT -> "ライト"
    ThemeMode.DARK -> "ダーク"
}

private fun Sound.display() = when (kind) {
    SoundKind.BEEP -> "ビープ"
    SoundKind.BUILTIN_1 -> "内蔵メロディ1"
    SoundKind.BUILTIN_2 -> "内蔵メロディ2"
    SoundKind.DEVICE_FILE -> title ?: "端末の音声ファイル"
    SoundKind.SYSTEM_ALARM -> title ?: "Android のアラーム音"
    SoundKind.SILENT -> "無音"
}

private fun displayName(context: Context, uri: Uri): String? = runCatching {
    context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
        if (cursor.moveToFirst()) cursor.getString(0) else null
    }
}.getOrNull()

private fun notificationsEnabled(context: Context) = NotificationManagerCompat.from(context).areNotificationsEnabled()

private fun hasUnrestrictedBattery(context: Context) =
    context.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(context.packageName)
