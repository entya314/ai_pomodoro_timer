package com.aiwork.pomodoro

import android.Manifest
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Icon
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aiwork.pomodoro.model.AppSettings
import com.aiwork.pomodoro.model.Config
import com.aiwork.pomodoro.model.HistoryFilter
import com.aiwork.pomodoro.model.Session
import com.aiwork.pomodoro.model.SessionStatus
import com.aiwork.pomodoro.model.SetupDraft
import com.aiwork.pomodoro.model.ThemeMode
import com.aiwork.pomodoro.model.TimerState
import com.aiwork.pomodoro.service.TimerService
import com.aiwork.pomodoro.timer.TimerCommand
import com.aiwork.pomodoro.ui.HistoryScreen
import com.aiwork.pomodoro.ui.RecordDetailScreen
import com.aiwork.pomodoro.ui.ReviewScreen
import com.aiwork.pomodoro.ui.SettingsScreen
import com.aiwork.pomodoro.ui.TimerRunningScreen
import com.aiwork.pomodoro.ui.TimerSetupScreen
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {
    private val app: PomodoroApplication get() = application as PomodoroApplication
    private val confirmEnd = MutableStateFlow<Long?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(statusBarStyle = SystemBarStyle.auto(0, 0), navigationBarStyle = SystemBarStyle.auto(0, 0))
        handleIntent(intent)
        setContent { PomodoroApp() }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
    }

    override fun onStart() {
        super.onStart()
        TimerService.activityVisible = true
        TimerService.clearCompletion(this)
    }

    override fun onStop() {
        TimerService.activityVisible = false
        super.onStop()
    }

    private fun handleIntent(intent: Intent) {
        if (intent.action == TimerService.ACTION_CONFIRM_END) {
            confirmEnd.value = intent.getLongExtra(TimerService.EXTRA_SESSION_ID, 0).takeIf { it > 0 }
            intent.action = null
        }
    }

    @Composable
    private fun PomodoroApp() {
        val repository = app.repository
        val scope = rememberCoroutineScope()
        val settings by repository.settings.collectAsStateWithLifecycle(initialValue = AppSettings())
        val savedDraft by repository.draft.collectAsStateWithLifecycle(initialValue = null)
        val presets by repository.presets.collectAsStateWithLifecycle(initialValue = emptyList())
        val timer by app.engine.state.collectAsStateWithLifecycle()
        val pendingReview by repository.pendingReview.collectAsStateWithLifecycle(initialValue = null)
        val endRequested by confirmEnd.collectAsState()
        val snackbar = remember { SnackbarHostState() }
        val homeState = rememberSaveableStateHolder()
        var draftOverride by remember { mutableStateOf<SetupDraft?>(null) }
        var tab by rememberSaveable { mutableStateOf(HomeTab.TIMER) }
        var detailsId by rememberSaveable { mutableStateOf<Long?>(null) }
        var editing by rememberSaveable { mutableStateOf(false) }
        var bootAttempt by remember { mutableStateOf(0) }
        var bootReady by remember { mutableStateOf(false) }
        var bootError by remember { mutableStateOf<String?>(null) }
        var starting by remember { mutableStateOf(false) }
        var savingReview by remember { mutableStateOf(false) }
        var fileBusy by remember { mutableStateOf(false) }
        var notificationsRequested by rememberSaveable { mutableStateOf(false) }
        var csvStart by rememberSaveable { mutableStateOf<String?>(null) }
        var csvEnd by rememberSaveable { mutableStateOf<String?>(null) }
        var csvQuery by rememberSaveable { mutableStateOf("") }
        var csvIntervals by rememberSaveable { mutableStateOf(false) }

        fun report(message: String) {
            scope.launch { snackbar.showSnackbar(message) }
        }

        fun perform(message: String, action: suspend () -> Unit) {
            scope.launch {
                try {
                    action()
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (error: Exception) {
                    report(error.localizedMessage?.takeIf(String::isNotBlank)?.let { "$message\n$it" } ?: message)
                }
            }
        }

        LaunchedEffect(bootAttempt) {
            bootReady = false
            bootError = null
            try {
                app.recoverBackup()
                if (bootAttempt > 0) draftOverride = null
                app.engine.dispatch(TimerCommand.Recover)
                if (app.engine.state.value.state in activeStates) TimerService.start(this@MainActivity)
                bootReady = true
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
                bootError = error.localizedMessage ?: "保存データを読み込めませんでした"
            }
        }

        val notificationPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (!granted) report("通知はオフです。タイマーは引き続き利用できます。")
        }
        val csvPicker = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/csv")) { uri ->
            if (uri != null) perform("CSVを保存できませんでした") {
                val filter = HistoryFilter(csvStart?.let(LocalDate::parse), csvEnd?.let(LocalDate::parse), csvQuery)
                repository.exportCsv(uri, filter, csvIntervals)
                report("CSVを保存しました")
            }
        }
        val backupPicker = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
            if (uri != null) perform("バックアップを保存できませんでした") {
                fileBusy = true
                try {
                    repository.exportBackup(uri)
                    report("バックアップを保存しました")
                } finally {
                    fileBusy = false
                }
            }
        }
        val restorePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) perform("バックアップを復元できませんでした") {
                fileBusy = true
                try {
                    app.restoreBackup(uri)
                    draftOverride = null
                    report("バックアップを復元しました。端末音源は必要に応じて選び直してください。")
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (error: Exception) {
                    // A journal may exist if the import stopped between the database and settings writes.
                    bootAttempt++
                    throw error
                } finally {
                    fileBusy = false
                }
            }
        }

        val dark = when (settings.theme) {
            ThemeMode.SYSTEM -> isSystemInDarkTheme()
            ThemeMode.LIGHT -> false
            ThemeMode.DARK -> true
        }
        val view = LocalView.current
        LaunchedEffect(dark, view) {
            WindowCompat.getInsetsController(window, view).apply {
                isAppearanceLightStatusBars = !dark
                isAppearanceLightNavigationBars = !dark
            }
        }
        val running = timer.state in activeStates
        LaunchedEffect(running, settings.keepScreenOn) {
            if (running && settings.keepScreenOn) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        LaunchedEffect(running, endRequested, bootReady, timer.sessionId) {
            if (endRequested != null && bootReady && (!running || endRequested != timer.sessionId)) {
                confirmEnd.value = null
            }
        }
        val recordFlow = remember(detailsId) { detailsId?.let(repository::observeRecord) ?: flowOf(null) }
        val selectedRecord by recordFlow.collectAsStateWithLifecycle(initialValue = null)
        val home = bootReady && !running && timer.state != TimerState.REVIEW && pendingReview == null && detailsId == null

        fun submitReview(session: Session, save: suspend () -> Unit) {
            if (savingReview) return
            savingReview = true
            perform("記録を更新できませんでした") {
                try {
                    withContext(NonCancellable) {
                        save()
                        if (session.status == SessionStatus.REVIEW) app.engine.dispatch(TimerCommand.ReviewResolved)
                    }
                    editing = false
                } finally {
                    savingReview = false
                }
            }
        }

        MaterialTheme(colorScheme = if (dark) nightColors else dayColors) {
            Scaffold(
                snackbarHost = { SnackbarHost(snackbar) },
                bottomBar = {
                    if (home) NavigationBar {
                        HomeTab.entries.forEach { item ->
                            NavigationBarItem(
                                selected = item == tab,
                                onClick = { if (!fileBusy) tab = item },
                                icon = { Icon(painterResource(item.icon), contentDescription = null) },
                                label = { Text(item.label) },
                            )
                        }
                    }
                },
            ) { padding ->
                Box(Modifier.fillMaxSize().padding(padding)) {
                    val newReview = pendingReview
                    val currentRecord = selectedRecord
                    val currentDraft = draftOverride ?: savedDraft
                    when {
                        !bootReady -> Column(
                            Modifier.align(Alignment.Center).padding(24.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(16.dp),
                        ) {
                            if (bootError == null) CircularProgressIndicator()
                            else {
                                Text("保存データを読み込めませんでした")
                                Text(bootError.orEmpty())
                                Button(onClick = { bootAttempt++ }) { Text("再試行") }
                            }
                        }
                        running -> TimerRunningScreen(
                            state = timer,
                            onCommand = { command -> scope.launch { app.engine.dispatch(command) } },
                            onBackground = { moveTaskToBack(true) },
                        )
                        newReview != null -> ReviewScreen(
                            session = newReview,
                            isNew = true,
                            saving = savingReview,
                            onStopAlarm = timer.alarmToken?.let { token ->
                                { scope.launch { app.engine.dispatch(TimerCommand.StopAlarm(token)) } }
                            },
                            onDraft = { input ->
                                if (!savingReview) perform("レビューの下書きを保存できませんでした") {
                                    repository.updateReview(newReview.id, input, save = false)
                                }
                            },
                            onSave = { input ->
                                submitReview(newReview) {
                                    repository.updateReview(newReview.id, input, save = true)
                                    tab = HomeTab.HISTORY
                                }
                            },
                            onDiscard = {
                                submitReview(newReview) {
                                    repository.deleteSession(newReview.id)
                                    tab = HomeTab.TIMER
                                }
                            },
                        )
                        timer.state == TimerState.REVIEW -> CircularProgressIndicator(Modifier.align(Alignment.Center))
                        editing && currentRecord != null -> ReviewScreen(
                            session = currentRecord,
                            onDraft = {},
                            onSave = { input ->
                                submitReview(currentRecord) {
                                    repository.updateReview(currentRecord.id, input, save = true)
                                    detailsId = null
                                }
                            },
                            onDiscard = {
                                editing = false
                                detailsId = null
                            },
                            isNew = false,
                            saving = savingReview,
                        )
                        detailsId != null -> RecordDetailScreen(
                            id = detailsId!!,
                            repository = repository,
                            onBack = { detailsId = null },
                            onEdit = { editing = true },
                            onDeleted = { detailsId = null },
                        )
                        tab == HomeTab.HISTORY -> homeState.SaveableStateProvider(HomeTab.HISTORY.name) {
                            HistoryScreen(
                                repository = repository,
                                onOpen = { detailsId = it },
                                onExport = { filter, intervals ->
                                    csvStart = filter.start?.toString()
                                    csvEnd = filter.endInclusive?.toString()
                                    csvQuery = filter.query
                                    csvIntervals = intervals
                                    csvPicker.launch(fileName(if (intervals) "intervals" else "sessions", "csv"))
                                },
                            )
                        }
                        tab == HomeTab.SETTINGS -> SettingsScreen(
                            settings = settings,
                            player = app.alarmPlayer,
                            busy = fileBusy,
                            onUpdate = { change -> perform("設定を保存できませんでした") { repository.updateSettings(change) } },
                            onBackup = { backupPicker.launch(fileName("backup", "json")) },
                            onRestore = { restorePicker.launch(arrayOf("application/json", "text/plain", "application/octet-stream")) },
                            onRequestNotifications = {
                                if (Build.VERSION.SDK_INT >= 33) notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
                            },
                        )
                        currentDraft == null -> CircularProgressIndicator(Modifier.align(Alignment.Center))
                        else -> TimerSetupScreen(
                            draft = currentDraft,
                            presets = presets,
                            settings = settings,
                            starting = starting,
                            onDraft = {
                                draftOverride = it
                                app.persistDraft(it) { report("タイマー設定の下書きを保存できませんでした") }
                            },
                            onSavePreset = { name, plan, id -> perform("プリセットを保存できませんでした") {
                                val saved = repository.savePreset(name, plan, id)
                                if (id == null) {
                                    val updated = (draftOverride ?: currentDraft).copy(presetId = saved)
                                    draftOverride = updated
                                    app.persistDraft(updated) { report("タイマー設定の下書きを保存できませんでした") }
                                }
                            } },
                            onDeletePreset = { id -> perform("プリセットを削除できませんでした") {
                                repository.deletePreset(id)
                                val draft = draftOverride ?: currentDraft
                                if (draft.presetId == id) {
                                    val updated = draft.copy(presetId = null)
                                    draftOverride = updated
                                    app.persistDraft(updated) { report("タイマー設定の下書きを保存できませんでした") }
                                }
                            } },
                            onStart = { plan, preset ->
                                if (!starting) {
                                    starting = true
                                    perform("タイマーを開始できませんでした") {
                                        try {
                                            TimerService.start(this@MainActivity)
                                            app.engine.dispatch(TimerCommand.Start(Config(plan, settings, preset?.name), preset?.id))
                                            if (Build.VERSION.SDK_INT >= 33 && !notificationsRequested &&
                                                checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED
                                            ) {
                                                notificationsRequested = true
                                                notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
                                            }
                                        } finally {
                                            starting = false
                                        }
                                    }
                                }
                            },
                        )
                    }
                }
            }

            BackHandler(enabled = home && tab != HomeTab.TIMER) { if (!fileBusy) tab = HomeTab.TIMER }
            val targetSession = endRequested
            if (targetSession != null && targetSession == timer.sessionId && running) {
                AlertDialog(
                    onDismissRequest = { confirmEnd.value = null },
                    title = { Text("作業を終了しますか？") },
                    confirmButton = {
                        TextButton(onClick = {
                            confirmEnd.value = null
                            scope.launch { app.engine.dispatch(TimerCommand.End(targetSession)) }
                        }) { Text("終了") }
                    },
                    dismissButton = { TextButton(onClick = { confirmEnd.value = null }) { Text("キャンセル") } },
                )
            }
            val timerError = timer.error
            if (bootReady && !running && timerError != null) AlertDialog(
                onDismissRequest = {},
                title = { Text("タイマーを復旧") },
                text = { Text(timerError) },
                confirmButton = {
                    TextButton(onClick = {
                        perform("タイマーを再開できませんでした") {
                            TimerService.start(this@MainActivity)
                            app.engine.dispatch(TimerCommand.Retry)
                        }
                    }) { Text("再試行") }
                },
            )
        }
    }
}

private enum class HomeTab(val icon: Int, val label: String) {
    TIMER(R.drawable.ic_timer_tab, "タイマー"),
    HISTORY(R.drawable.ic_records_tab, "記録"),
    SETTINGS(R.drawable.ic_settings_tab, "設定"),
}

private val activeStates = setOf(TimerState.RUNNING, TimerState.PAUSED, TimerState.ALARM, TimerState.WAITING)

private val dayColors = lightColorScheme(
    primary = Color(0xFF225CC6),
    primaryContainer = Color(0xFFDBE7FF),
    onPrimaryContainer = Color(0xFF0B317C),
    secondary = Color(0xFF386653),
    secondaryContainer = Color(0xFFC9EADA),
    background = Color(0xFFF8FAFD),
    surface = Color(0xFFF8FAFD),
    surfaceVariant = Color(0xFFE5EBF3),
)
private val nightColors = darkColorScheme(
    primary = Color(0xFFAAC7FF),
    primaryContainer = Color(0xFF154897),
    onPrimaryContainer = Color(0xFFDCE8FF),
    secondary = Color(0xFFA6D2B9),
    secondaryContainer = Color(0xFF214C3A),
    background = Color(0xFF10161F),
    surface = Color(0xFF10161F),
    surfaceVariant = Color(0xFF293342),
)

private fun fileName(type: String, extension: String): String {
    val now = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss"))
    return "pomodoro_${type}_$now.$extension"
}
