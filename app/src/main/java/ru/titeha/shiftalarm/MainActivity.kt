package ru.titeha.shiftalarm

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.BasicAlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import ru.titeha.shiftalarm.data.AlarmEntity
import ru.titeha.shiftalarm.data.AlarmOverride
import ru.titeha.shiftalarm.data.AlarmPeriod
import ru.titeha.shiftalarm.data.SettingsStore
import ru.titeha.shiftalarm.schedule.AlarmTimes
import ru.titeha.shiftalarm.schedule.ShiftCycleCodec
import ru.titeha.shiftalarm.schedule.ShiftPresets
import ru.titeha.shiftalarm.schedule.WorkWeek
import ru.titeha.shiftalarm.schedule.WorkWeekPreset
import ru.titeha.shiftalarm.schedule.workWeekOf
import ru.titeha.shiftalarm.ui.AlarmEditorScreen
import ru.titeha.shiftalarm.ui.AlarmListViewModel
import ru.titeha.shiftalarm.alarm.CachedAlarm
import ru.titeha.shiftalarm.alarm.DirectBootAlarmStore
import ru.titeha.shiftalarm.alarm.SkippedMarkersSnapshot
import ru.titeha.shiftalarm.alarm.VendorSetup
import ru.titeha.shiftalarm.ui.AlarmReadinessBanner
import ru.titeha.shiftalarm.ui.GreetingCard
import ru.titeha.shiftalarm.ui.GreetingSheet
import ru.titeha.shiftalarm.ui.rememberDayGreeting
import ru.titeha.shiftalarm.ui.VendorSetupScreen
import ru.titeha.shiftalarm.ui.AlarmSaveState
import ru.titeha.shiftalarm.ui.DiagnosticsScreen
import ru.titeha.shiftalarm.ui.rememberCurrentMinute
import ru.titeha.shiftalarm.ui.SettingsScreen
import ru.titeha.shiftalarm.ui.nextPreviewText
import ru.titeha.shiftalarm.ui.previewNextOccurrence
import ru.titeha.shiftalarm.ui.skipNextOffer
import ru.titeha.shiftalarm.ui.theme.AppTheme
import ru.titeha.shiftalarm.ui.theme.ThemeMode
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter

class MainActivity : ComponentActivity() {
  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    setContent {
      val settings = remember { SettingsStore(applicationContext) }
      var themeMode by remember { mutableStateOf(settings.themeMode()) }
      var dynamicColor by remember { mutableStateOf(settings.dynamicColor()) }
      var fontScale by remember { mutableStateOf(settings.fontScale()) }
      var ringConfig by remember { mutableStateOf(settings.ringConfig()) }
      var dismissMode by remember { mutableStateOf(settings.dismissMode()) }
      var dayGreetingCard by remember { mutableStateOf(settings.dayGreetingCardEnabled()) }
      var dayGreetingNotif by remember { mutableStateOf(settings.dayGreetingNotificationEnabled()) }
      var weekStart by remember { mutableStateOf(settings.weekStart()) }
      var weekPairNaming by remember { mutableStateOf(settings.weekPairNaming()) }
      var workWeekPreset by remember { mutableStateOf(settings.workWeekPreset()) }
      var workWeekCustomMask by remember { mutableStateOf(settings.workWeekCustomMask()) }
      var preRingEnabled by remember { mutableStateOf(settings.preRingEnabled()) }
      // AUD-6/F-01: глобальная рабочая неделя — вход движка «след:». Берём из состояния экрана
      // (обновляется в onWorkWeek), а не из prefs внутри строки списка: иначе после смены
      // настройки подпись «след:» залипала бы на старом значении.
      val globalWeek = workWeekOf(workWeekPreset, workWeekCustomMask)
      val darkTheme = when (themeMode) {
        ThemeMode.SYSTEM -> isSystemInDarkTheme()
        ThemeMode.LIGHT -> false
        ThemeMode.DARK -> true
      }
      AppTheme(darkTheme = darkTheme, dynamicColor = dynamicColor, fontScale = fontScale) {
        val vm: AlarmListViewModel = viewModel()
        val state by vm.uiState.collectAsStateWithLifecycle()
        val saveState by vm.saveState.collectAsStateWithLifecycle()
        val editorSession by vm.editorSession.collectAsStateWithLifecycle()

        var showDiagnostics by remember { mutableStateOf(false) }
        var showSettings by remember { mutableStateOf(false) }
        var showVendorSetup by remember { mutableStateOf(false) }

        // Инструкция по автозапуску для агрессивных прошивок (Xiaomi и т.п.); null — прошивка не из них.
        val vendorGuide = remember { VendorSetup.forManufacturer(Build.MANUFACTURER) }
        var vendorDismissed by remember { mutableStateOf(settings.vendorSetupDismissed()) }

        // Пропущенные звонки (обнаружены планировщиком): показываем карточку, пока не закроют.
        val directBootStore = remember { DirectBootAlarmStore(applicationContext) }
        var missedAlarms by remember { mutableStateOf(directBootStore.readMissed()) }

        // AUD-6: планировщик пишет пропуски в фоне (locked boot/фоновое перепланирование),
        // пока экран не виден. Перечитываем хранилище на каждом ON_RESUME — иначе карточка
        // пропуска не появится до перезапуска приложения.
        val lifecycleOwner = LocalLifecycleOwner.current
        DisposableEffect(lifecycleOwner) {
          val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
              missedAlarms = directBootStore.readMissed()
              // A4: DE-маркеры могли измениться, пока экран был не виден (skip из плашки,
              // уборка) — перечитываем снимок, чтобы «след:» не отстал на старом T.
              vm.refreshSkippedMarkers()
            }
          }
          lifecycleOwner.lifecycle.addObserver(observer)
          onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
        }

        var saveWarning by remember { mutableStateOf<String?>(null) }

        val snackbarHostState = remember { SnackbarHostState() }

        // Контекстный запрос уведомлений (не вслепую на старте): по действию с будильником.
        val requestNotifications = rememberNotificationPermissionRequester()

        // Датчик шагов для жёсткого режима требует ACTIVITY_RECOGNITION (Android 10+) — запросим при выборе.
        val activityRecognitionLauncher = rememberLauncherForActivityResult(
          ActivityResultContracts.RequestPermission()
        ) { /* отказ не критичен: без датчика «Шаги» просто не будут считаться */ }

        LaunchedEffect(Unit) {
          vm.userMessages.collect { message ->
            snackbarHostState.showSnackbar(message)
          }
        }

        LaunchedEffect(saveState) {
          val result = saveState as? AlarmSaveState.Saved
            ?: return@LaunchedEffect

          /*
           * Данные уже сохранены. Закрываем редактор только после результата
           * ViewModel и отдельно показываем предупреждение AlarmManager.
           */
          vm.closeEditor()
          saveWarning = result.warningMessage
          vm.resetSaveState()

          // Будильник создан/сохранён — уместный момент попросить разрешение на уведомления.
          requestNotifications()
        }

        Box(modifier = Modifier.fillMaxSize()) {
        val currentEditor = editorSession
        when {
          showSettings -> {
            BackHandler { showSettings = false }
            SettingsScreen(
              themeMode = themeMode,
              dynamicColor = dynamicColor,
              onThemeMode = { themeMode = it; settings.setThemeMode(it) },
              onDynamicColor = { dynamicColor = it; settings.setDynamicColor(it) },
              fontScale = fontScale,
              onFontScale = { fontScale = it; settings.setFontScale(it) },
              ringConfig = ringConfig,
              onRingConfig = { ringConfig = it; settings.setRingConfig(it) },
              preRingEnabled = preRingEnabled,
              onPreRingEnabled = { v ->
                preRingEnabled = v
                settings.setPreRingEnabled(v)
                // Настройка влияет на расписание (пред-сигнал ставится/снимается) — перепланируем.
                vm.rescheduleAll()
              },
              weekStart = weekStart,
              onWeekStart = { weekStart = it; settings.setWeekStart(it) },
              weekPairNaming = weekPairNaming,
              onWeekPairNaming = { weekPairNaming = it; settings.setWeekPairNaming(it) },
              workWeekPreset = workWeekPreset,
              workWeekCustomMask = workWeekCustomMask,
              onWorkWeek = { preset, mask ->
                workWeekPreset = preset
                workWeekCustomMask = mask
                // Настройка влияет на следующий звонок — VM пишет её в DE-хранилище
                // и перепланирует будильники.
                vm.applyWorkWeek(preset, mask)
              },
              dismissMode = dismissMode,
              onDismissMode = { mode ->
                dismissMode = mode
                settings.setDismissMode(mode)
                // «Шаги» без разрешения на распознавание активности не считаются — просим при выборе.
                if (mode == ru.titeha.shiftalarm.alarm.DismissMode.STEPS &&
                  Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
                  ContextCompat.checkSelfPermission(
                    this@MainActivity, Manifest.permission.ACTIVITY_RECOGNITION
                  ) != PackageManager.PERMISSION_GRANTED
                ) {
                  activityRecognitionLauncher.launch(Manifest.permission.ACTIVITY_RECOGNITION)
                }
              },
              onRunSelfTest = { vm.runSelfTest() },
              onRefreshHolidays = { vm.refreshHolidays() },
              onOpenPhoneSetup = if (vendorGuide != null) {
                { showSettings = false; showVendorSetup = true }
              } else {
                null
              },
              dayGreetingCard = dayGreetingCard,
              onDayGreetingCard = { dayGreetingCard = it; settings.setDayGreetingCardEnabled(it) },
              dayGreetingNotification = dayGreetingNotif,
              onDayGreetingNotification = { dayGreetingNotif = it; settings.setDayGreetingNotificationEnabled(it) },
              onBack = { showSettings = false }
            )
          }

          showVendorSetup && vendorGuide != null -> {
            BackHandler { showVendorSetup = false }
            VendorSetupScreen(guide = vendorGuide, onBack = { showVendorSetup = false })
          }

          showDiagnostics -> {
            BackHandler { showDiagnostics = false }
            DiagnosticsScreen(onBack = { showDiagnostics = false })
          }

          currentEditor != null -> {
            AlarmEditorScreen(
              session = currentEditor,
              onSave = { alarm, periods, overrides ->
                vm.save(
                  alarm,
                  periods,
                  overrides
                )
              },
              // D5/P3.5: период может накрыть уже существующие датированные будильники.
              allAlarms = state.alarms,
              onSaveRemovingDated = { alarm, periods, overrides, dated ->
                vm.saveRemovingDated(
                  alarm,
                  periods,
                  overrides,
                  dated
                )
              },
              onCancel = {
                vm.resetSaveState()
                vm.closeEditor()
              },
              isSaving =
                saveState is AlarmSaveState.Saving,
              saveErrorMessage =
                (saveState as? AlarmSaveState.Failed)
                  ?.message,
              onDismissSaveError = {
                vm.resetSaveState()
              }
            )
          }

          else -> {
            AlarmListScreen(
              globalWeek = globalWeek,
              alarms = state.alarms,
              periodsByAlarm = state.periodsByAlarm,
              overridesByAlarm = state.overridesByAlarm,
              skippedMillisByAlarm = state.skippedMillisByAlarm,
              skippedMarkers = state.skippedMarkers,
              onAdd = {
                vm.resetSaveState()
                vm.openNewEditor(
                  defaultAlarm()
                )
              },
              onEdit = { alarm ->
                vm.resetSaveState()
                vm.openEditor(alarm)
              },
              onToggle = { alarm, on ->
                vm.setEnabled(alarm, on)
                // Включение будильника — уместный момент попросить разрешение на уведомления.
                if (on) requestNotifications()
              },
              onSkipNext = { alarm, triggerAtMillis ->
                vm.skipNextOccurrence(alarm, triggerAtMillis)
              },
              onDelete = { vm.delete(it) },
              onDuplicate = { vm.duplicate(it) },
              onOpenDiagnostics = { showDiagnostics = true },
              onOpenSettings = { showSettings = true },
              showVendorSetupHint = vendorGuide != null && !vendorDismissed,
              onOpenVendorSetup = { showVendorSetup = true },
              onDismissVendorSetup = {
                vendorDismissed = true
                settings.setVendorSetupDismissed()
              },
              missedAlarms = missedAlarms,
              vendorSetupAvailable = vendorGuide != null,
              onDismissMissed = {
                directBootStore.clearMissed()
                missedAlarms = emptyList()
              }
            )
          }
        }

        saveWarning?.let { warning ->
          AlertDialog(
            onDismissRequest = {
              saveWarning = null
            },
            title = {
              Text("Будильник сохранён")
            },
            text = {
              Text(warning)
            },
            confirmButton = {
              TextButton(
                onClick = {
                  saveWarning = null
                }
              ) {
                Text("Понятно")
              }
            }
          )
        }

          SnackbarHost(
            hostState = snackbarHostState,
            modifier = Modifier.align(Alignment.BottomCenter)
          )
        }
      }
    }
  }
}

/** Карточка «звонок мог не прозвенеть» — приложение не отработало срабатывание (обычно OEM-выгрузка). */
@Composable
private fun MissedAlarmCard(
  missed: List<CachedAlarm>,
  vendorSetupAvailable: Boolean,
  onOpenVendorSetup: () -> Unit,
  onDismiss: () -> Unit,
  modifier: Modifier = Modifier
) {
  Card(modifier = modifier.fillMaxWidth()) {
    Column(Modifier.padding(12.dp)) {
      Text(
        "Звонок мог не прозвенеть",
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.error
      )
      Spacer(Modifier.height(4.dp))
      val fmt = remember { DateTimeFormatter.ofPattern("dd.MM HH:mm") }
      missed.takeLast(3).forEach { m ->
        val time = Instant.ofEpochMilli(m.triggerAtMillis)
          .atZone(ZoneId.systemDefault()).format(fmt)
        Text("• ${m.label.ifBlank { "Будильник" }} — $time", style = MaterialTheme.typography.bodySmall)
      }
      Spacer(Modifier.height(8.dp))
      Text(
        "Похоже, система выгрузила приложение. Настройте автозапуск и энергосбережение, чтобы это не повторялось.",
        style = MaterialTheme.typography.labelSmall
      )
      Spacer(Modifier.height(8.dp))
      Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        if (vendorSetupAvailable) {
          Button(onClick = onOpenVendorSetup) { Text("Настроить телефон") }
        }
        TextButton(onClick = onDismiss) { Text("Понятно") }
      }
    }
  }
}

/** Скрываемая карточка «Настроить телефон» для агрессивных прошивок (автозапуск после ребута). */
@Composable
private fun VendorSetupHintCard(
  onOpen: () -> Unit,
  onDismiss: () -> Unit,
  modifier: Modifier = Modifier
) {
  Card(modifier = modifier.fillMaxWidth()) {
    Column(Modifier.padding(12.dp)) {
      Text("Настройте телефон для надёжности", style = MaterialTheme.typography.titleSmall)
      Spacer(Modifier.height(4.dp))
      Text(
        "На этой прошивке будильник может не сработать после перезагрузки, пока не разрешён " +
          "автозапуск. Настроить нужно один раз.",
        style = MaterialTheme.typography.bodySmall
      )
      Spacer(Modifier.height(8.dp))
      Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Button(onClick = onOpen) { Text("Настроить") }
        TextButton(onClick = onDismiss) { Text("Скрыть") }
      }
    }
  }
}

private fun defaultAlarm() = AlarmEntity(
  hour = 7, minute = 0,
  mode = AlarmEntity.MODE_WEEKLY,
  daysMask = AlarmTimes.maskOf(*DayOfWeek.entries.toTypedArray()),
  enabled = true
)

@Composable
private fun AlarmListScreen(
  alarms: List<AlarmEntity>,
  periodsByAlarm: Map<Long, List<AlarmPeriod>>,
  overridesByAlarm: Map<Long, List<AlarmOverride>>,
  globalWeek: WorkWeek,
  skippedMillisByAlarm: Map<Long, Set<Long>> = emptyMap(),
  skippedMarkers: SkippedMarkersSnapshot = SkippedMarkersSnapshot.Loading,
  onAdd: () -> Unit,
  onEdit: (AlarmEntity) -> Unit,
  onToggle: (AlarmEntity, Boolean) -> Unit,
  onSkipNext: (AlarmEntity, Long) -> Unit,
  onDelete: (AlarmEntity) -> Unit,
  onDuplicate: (AlarmEntity) -> Unit,
  onOpenDiagnostics: () -> Unit,
  onOpenSettings: () -> Unit,
  showVendorSetupHint: Boolean = false,
  onOpenVendorSetup: () -> Unit = {},
  onDismissVendorSetup: () -> Unit = {},
  missedAlarms: List<CachedAlarm> = emptyList(),
  vendorSetupAvailable: Boolean = false,
  onDismissMissed: () -> Unit = {}
) {
  val currentMinute = rememberCurrentMinute()
  val dayGreeting = rememberDayGreeting()
  Scaffold(
    floatingActionButton = {
      // Плавающая кнопка «+»: правый нижний угол, поверх списка, чуть крупнее стандартной, круглая.
      FloatingActionButton(
        onClick = onAdd,
        modifier = Modifier.size(64.dp),
        shape = CircleShape
      ) {
        Icon(
          Icons.Filled.Add,
          contentDescription = "Добавить будильник",
          modifier = Modifier.size(30.dp)
        )
      }
    }
  ) { padding ->
    Column(
      modifier = Modifier
        .fillMaxSize()
        .padding(padding)
        .padding(16.dp)
    ) {
      Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
      ) {
        Text(
          "Будильники",
          style = MaterialTheme.typography.headlineSmall,
          modifier = Modifier.weight(1f)
        )
        // Диагностика — пиктограммой рядом с настройками: слово в шапке читалось как часть
        // названия экрана («Будильники Диагностика»), а это не диагностическая программа
        // (замечание владельца, 2026-10-10).
        IconButton(onClick = onOpenDiagnostics) {
          Icon(Icons.Filled.Info, contentDescription = "Диагностика")
        }
        IconButton(onClick = onOpenSettings) {
          Icon(Icons.Filled.Settings, contentDescription = "Настройки")
        }
      }
      Spacer(Modifier.height(12.dp))

      // Предупреждение о разрешениях, мешающих звонку (показывается только при проблемах).
      AlarmReadinessBanner(Modifier.padding(bottom = 12.dp))

      // Пропущенный звонок (система выгрузила приложение) — реактивная подсказка.
      if (missedAlarms.isNotEmpty()) {
        MissedAlarmCard(
          missed = missedAlarms,
          vendorSetupAvailable = vendorSetupAvailable,
          onOpenVendorSetup = onOpenVendorSetup,
          onDismiss = onDismissMissed,
          modifier = Modifier.padding(bottom = 12.dp)
        )
      }

      // Подсказка «Настроить телефон» для агрессивных прошивок (автозапуск). Скрываемая.
      if (showVendorSetupHint) {
        VendorSetupHintCard(
          onOpen = onOpenVendorSetup,
          onDismiss = onDismissVendorSetup,
          modifier = Modifier.padding(bottom = 12.dp)
        )
      }

      // Карточка «Настроение дня» после «Стоп» (праздник + фраза дня). Информационная, необязательная.
      dayGreeting.greeting?.let { greeting ->
        var showGreetingSheet by remember { mutableStateOf(false) }
        GreetingCard(
          greeting = greeting,
          onClick = { showGreetingSheet = true },
          onClose = dayGreeting.onClose,
          modifier = Modifier.padding(bottom = 12.dp)
        )
        if (showGreetingSheet) {
          GreetingSheet(greeting = greeting, onDismiss = { showGreetingSheet = false })
        }
      }

      if (alarms.isEmpty()) {
        Text("Список пуст. Добавьте будильник.", style = MaterialTheme.typography.bodyMedium)
      } else {
        LazyColumn(
          verticalArrangement = Arrangement.spacedBy(8.dp),
          // Нижний отступ, чтобы последний будильник не прятался за плавающей кнопкой.
          contentPadding = PaddingValues(bottom = 88.dp)
        ) {
          items(alarms, key = { it.id }) { alarm ->
            AlarmRow(
              alarm = alarm,
              periods = periodsByAlarm[alarm.id].orEmpty(),
              overrides = overridesByAlarm[alarm.id].orEmpty(),
              skippedMillis = skippedMillisByAlarm[alarm.id].orEmpty(),
              skippedMarkers = skippedMarkers,
              now = currentMinute,
              globalWeek = globalWeek,
              onClick = { onEdit(alarm) },
              onToggle = { on -> onToggle(alarm, on) },
              onSkipNext = { triggerAtMillis -> onSkipNext(alarm, triggerAtMillis) },
              onDelete = { onDelete(alarm) },
              onDuplicate = { onDuplicate(alarm) }
            )
          }
        }
      }
    }
  }
}

/**
 * P2 (1.2.0): снимок подтверждения выключения из строки списка.
 *
 * [skipAtMillis] — точное T, показанное пользователю в момент открытия диалога: дальнейшее
 * переписывание preview (минутный тик, новый skip) не меняет то, что подтверждает пользователь.
 * `null` — пропуск недоступен, причина в [skipUnavailableReason].
 */
private data class OffConfirm(
  val skipAtMillis: Long? = null,
  val skipTimeText: String? = null,
  val skipUnavailableReason: String? = null,
)

@Composable
private fun AlarmRow(
  alarm: AlarmEntity,
  periods: List<AlarmPeriod>,
  overrides: List<AlarmOverride>,
  skippedMillis: Set<Long>,
  skippedMarkers: SkippedMarkersSnapshot,
  now: LocalDateTime,
  globalWeek: WorkWeek,
  onClick: () -> Unit,
  onToggle: (Boolean) -> Unit,
  onSkipNext: (Long) -> Unit,
  onDelete: () -> Unit,
  onDuplicate: () -> Unit
) {
  var offConfirm by remember { mutableStateOf<OffConfirm?>(null) }
  var confirmDelete by remember { mutableStateOf(false) }
  var menuOpen by remember { mutableStateOf(false) }

  // P2: ближайший звонок и его подпись считаются ДО диалога, чтобы подтверждение пропуска
  // получило тот же T, который виден в строке «след:» (и чтобы его можно было заморозить в снимке).
  val dayOverrides = remember(overrides) {
    overrides.mapNotNull {
      it.toDayOverrideOrNull()
    }
  }

  val next = remember(
    alarm,
    periods,
    dayOverrides,
    now,
    globalWeek,
    skippedMillis
  ) {
    if (!alarm.enabled) {
      null
    } else {
      previewNextOccurrence(
        alarm = alarm,
        periods = periods,
        overrides = dayOverrides,
        now = now,
        globalWeek = globalWeek,
        skippedMillis = skippedMillis
      )
    }
  }

  // «След:» учитывает пропуски CE+DE; пока снимок маркеров не загружен/недоступен —
  // ожидание/неизвестность, а не старое T как достоверный план.
  val previewText = remember(next, skippedMarkers, now) {
    nextPreviewText(
      next = next,
      markers = skippedMarkers,
      today = now.toLocalDate(),
      wallNowMillis = System.currentTimeMillis()
    )
  }

  Card(
    modifier = Modifier
      .fillMaxWidth()
      .clickable(onClick = onClick)
  ) {
    Row(
      modifier = Modifier
        .fillMaxWidth()
        .padding(16.dp),
      verticalAlignment = Alignment.CenterVertically
    ) {
      Column(modifier = Modifier.weight(1f)) {
        val timeText = remember(alarm) { AlarmTimes.headlineTimeLabel(alarm) }
        val title = if (alarm.label.isBlank()) timeText else "$timeText · ${alarm.label}"
        Text(title, style = MaterialTheme.typography.headlineMedium)
        Text(describe(alarm), style = MaterialTheme.typography.bodyMedium)
        if (previewText != null) {
          Text(previewText, style = MaterialTheme.typography.bodySmall)
        }
      }
      // Выключение — с подтверждением (чтобы не отключить случайно); включение — сразу.
      Switch(
        checked = alarm.enabled,
        onCheckedChange = { on ->
          if (on) {
            onToggle(true)
          } else {
            val offer = skipNextOffer(
              alarm = alarm,
              next = next,
              markers = skippedMarkers,
              today = now.toLocalDate(),
              wallNowMillis = System.currentTimeMillis()
            )
            offConfirm = OffConfirm(
              skipAtMillis = offer.triggerAtMillis,
              skipTimeText = offer.timeText,
              skipUnavailableReason = offer.unavailableReason
            )
          }
        }
      )
      Spacer(Modifier.width(4.dp))
      IconButton(onClick = { confirmDelete = true }) {
        Icon(Icons.Filled.Delete, contentDescription = "Удалить будильник")
      }
      Box {
        if (!AlarmTimes.isDated(alarm)) {
          IconButton(onClick = { menuOpen = true }) {
            Icon(Icons.Filled.MoreVert, contentDescription = "Ещё")
          }
          DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
            val duplicateText =
              if (alarm.mode == AlarmEntity.MODE_SHIFT) "Дублировать (выключенным)"
              else "Дублировать (+5 мин)"
            DropdownMenuItem(
              text = { Text(duplicateText) },
              onClick = { menuOpen = false; onDuplicate() }
            )
          }
        }
      }
    }
  }

  offConfirm?.let { confirm ->
    if (AlarmTimes.isOneShot(alarm)) {
      val dated = AlarmTimes.isDated(alarm)
      // Разовый будильник: прежнее выключение целиком, «пропустить и продолжить расписание»
      // здесь смысла не имеет (единственное срабатывание и есть весь расписание).
      // Датированный при выключении удаляется (D2) — диалог объясняет удаление.
      AlertDialog(
        onDismissRequest = { offConfirm = null },
        title = { Text(if (dated) "Удалить будильник?" else "Выключить будильник?") },
        text = {
          Text(
            if (dated) {
              "Датированный будильник удаляется при выключении: истёкших выключенных записей не остаётся."
            } else {
              "Он не будет звонить, пока снова не включишь."
            }
          )
        },
        confirmButton = {
          TextButton(onClick = { offConfirm = null; onToggle(false) }) {
            Text(if (dated) "Удалить" else "Выключить")
          }
        },
        dismissButton = {
          TextButton(onClick = { offConfirm = null }) { Text("Отмена") }
        }
      )
    } else {
      RecurringOffDialog(
        confirm = confirm,
        onSkip = { at -> offConfirm = null; onSkipNext(at) },
        onDisable = { offConfirm = null; onToggle(false) },
        onCancel = { offConfirm = null }
      )
    }
  }

  if (confirmDelete) {
    AlertDialog(
      onDismissRequest = { confirmDelete = false },
      title = { Text("Удалить будильник?") },
      text = { Text("Настройки этого будильника будут потеряны безвозвратно.") },
      confirmButton = {
        TextButton(onClick = { onDelete(); confirmDelete = false }) { Text("Удалить") }
      },
      dismissButton = {
        TextButton(onClick = { confirmDelete = false }) { Text("Отмена") }
      }
    )
  }
}

/**
 * P2: три равнозначных выбора при выключении повторяющегося будильника.
 *
 * Кнопки с рамкой, одинаковая ширина и один столбец: так они читаются как три варианта одного
 * решения, а при крупном шрифте не превращаются в нечитабельный ряд и не разъезжаются по краям.
 * [confirm] — снимок из момента открытия диалога: T не пересчитывается под пользователем.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun RecurringOffDialog(
  confirm: OffConfirm,
  onSkip: (Long) -> Unit,
  onDisable: () -> Unit,
  onCancel: () -> Unit
) {
  val skipAt = confirm.skipAtMillis
  BasicAlertDialog(onDismissRequest = onCancel) {
    Surface(
      shape = MaterialTheme.shapes.extraLarge,
      color = MaterialTheme.colorScheme.surfaceContainerHigh,
      tonalElevation = 6.dp
    ) {
      Column(
        modifier = Modifier
          .fillMaxWidth()
          .padding(horizontal = 24.dp, vertical = 20.dp)
      ) {
        Text("Отключить будильник?", style = MaterialTheme.typography.headlineSmall)
        Spacer(Modifier.height(10.dp))
        Text(
          if (skipAt != null) {
            "Ближайший звонок: ${confirm.skipTimeText}. Расписание продолжит работать."
          } else {
            confirm.skipUnavailableReason
              ?: "Ближайший звонок неизвестен — выключить его нельзя."
          },
          style = MaterialTheme.typography.bodyMedium
        )
        Spacer(Modifier.height(18.dp))
        OutlinedButton(
          onClick = { skipAt?.let(onSkip) },
          enabled = skipAt != null,
          modifier = Modifier.fillMaxWidth()
        ) { Text("Выключить этот звонок") }
        Spacer(Modifier.height(8.dp))
        OutlinedButton(
          onClick = onDisable,
          modifier = Modifier.fillMaxWidth()
        ) { Text("Выключить совсем") }
        Spacer(Modifier.height(8.dp))
        OutlinedButton(
          onClick = onCancel,
          modifier = Modifier.fillMaxWidth()
        ) { Text("Отмена") }
      }
    }
  }
}

private val DOW_SHORT = listOf("Пн", "Вт", "Ср", "Чт", "Пт", "Сб", "Вс")

private fun describe(alarm: AlarmEntity): String {
  if (alarm.mode == AlarmEntity.MODE_SHIFT) {
    alarm.cycleSpec?.let { spec ->
      val slots = ShiftCycleCodec.decodeOrNull(spec)

      if (!slots.isNullOrEmpty()) {
        return "Смены: свой цикл (${slots.size} дн.)"
      }
    }
    val title = ShiftPresets.byId(alarm.presetId)?.title
      ?: if (alarm.presetId.isBlank()) "график не выбран" else alarm.presetId
    return "Смены: $title"
  }
  // Режим «По выходным и праздникам» — собственное значение mode (фаза D): подпись определяется
  // по режиму, а маска дней в этом режиме на расчёт не влияет, поэтому перечислять её неверно.
  if (alarm.mode == AlarmEntity.MODE_CALENDAR) {
    return "По выходным и праздникам"
  }
  // Датированный разовый (1.2.0): в карточке видна выбранная местная дата, а не только время.
  if (AlarmTimes.isDated(alarm)) {
    val date = alarm.targetEpochDay?.let { LocalDate.ofEpochDay(it) } ?: return "Разовый"
    return "Разово: %02d.%02d.%d".format(date.dayOfMonth, date.monthValue, date.year)
  }
  val mask = alarm.daysMask
  return when {
    mask == 0 -> if (alarm.deleteAfterFiring) "Разовый (удалится)" else "Разовый"
    mask == AlarmTimes.maskOf(*DayOfWeek.entries.toTypedArray()) -> "Каждый день"
    else -> DayOfWeek.entries
      .filter { AlarmTimes.maskHas(mask, it) }
      .joinToString(", ") { DOW_SHORT[it.value - 1] }
  }
}

/**
 * Контекстный запрос разрешения на уведомления (Android 13+).
 *
 * Системный диалог НЕ дёргается вслепую на старте. Вместо этого возвращается функция «запросить,
 * если нужно»: при создании/включении будильника показываем короткое обоснование, и только по
 * «Разрешить» — системный диалог. Спрашиваем один раз (флаг в [SettingsStore]); дальше постоянный
 * путь в настройки даёт баннер готовности. На Android < 13 и при уже выданном разрешении — no-op.
 */
@Composable
private fun rememberNotificationPermissionRequester(): () -> Unit {
  val context = LocalContext.current
  val settings = remember { SettingsStore(context) }
  var showRationale by remember { mutableStateOf(false) }

  val launcher = rememberLauncherForActivityResult(
    ActivityResultContracts.RequestPermission()
  ) { /* результат не важен: статус покажет баннер готовности */ }

  if (showRationale) {
    AlertDialog(
      onDismissRequest = { showRationale = false },
      title = { Text("Разрешить уведомления?") },
      text = {
        Text(
          "Будильнику нужны уведомления, чтобы показать экран звонка и кнопку «Стоп». " +
            "Без них сигнал может не всплыть."
        )
      },
      confirmButton = {
        TextButton(onClick = {
          showRationale = false
          settings.setNotificationPromptDone()
          launcher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }) { Text("Разрешить") }
      },
      dismissButton = {
        TextButton(onClick = {
          showRationale = false
          settings.setNotificationPromptDone()
        }) { Text("Не сейчас") }
      }
    )
  }

  return {
    if (
      Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
      ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
      PackageManager.PERMISSION_GRANTED &&
      !settings.notificationPromptDone()
    ) {
      showRationale = true
    }
  }
}
