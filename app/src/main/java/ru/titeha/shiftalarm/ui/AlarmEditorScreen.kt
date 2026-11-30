package ru.titeha.shiftalarm.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.BasicAlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import ru.titeha.shiftalarm.data.AlarmEntity
import ru.titeha.shiftalarm.data.AlarmOverride
import ru.titeha.shiftalarm.data.AlarmPeriod
import ru.titeha.shiftalarm.data.CalendarRangeEdits
import ru.titeha.shiftalarm.schedule.AlarmTimes
import ru.titeha.shiftalarm.schedule.CycleAnchor
import ru.titeha.shiftalarm.schedule.HolidayModePolicy
import ru.titeha.shiftalarm.schedule.PeriodKind
import ru.titeha.shiftalarm.schedule.ProductionCalendars
import ru.titeha.shiftalarm.schedule.ScheduleOverrides
import ru.titeha.shiftalarm.schedule.ShiftCategory
import ru.titeha.shiftalarm.schedule.ShiftCycleCodec
import ru.titeha.shiftalarm.schedule.ShiftPresets
import ru.titeha.shiftalarm.schedule.ShiftCycle
import ru.titeha.shiftalarm.schedule.ShiftEngine
import ru.titeha.shiftalarm.schedule.ShiftSchedule
import ru.titeha.shiftalarm.schedule.ShiftType
import ru.titeha.shiftalarm.schedule.VacationSick
import ru.titeha.shiftalarm.schedule.WeekPairNaming
import ru.titeha.shiftalarm.schedule.orderedDaysOfWeek
import ru.titeha.shiftalarm.schedule.resolve
import ru.titeha.shiftalarm.data.SettingsStore
import androidx.compose.ui.platform.LocalContext
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Locale

private val DOW_SHORT = listOf("Пн", "Вт", "Ср", "Чт", "Пт", "Сб", "Вс")

/** Дата в формате текущей локали устройства (РФ/КЗ → 25.06.2026, US → Jun 25, 2026). */
internal fun LocalDate.localized(): String =
  format(DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM).withLocale(Locale.getDefault()))

@Composable
fun AlarmEditorScreen(
  session: AlarmEditorSession,
  onSave: (AlarmEntity, List<AlarmPeriod>, List<AlarmOverride>) -> Unit,
  onCancel: () -> Unit,
  /** D5/P3.5: все будильники списка — вход cross-alarm проверки периода. */
  allAlarms: List<AlarmEntity>,
  /** D5/P3.5: удалить перечисленные датированные безопасной границей и только затем сохранить. */
  onSaveRemovingDated: (
    AlarmEntity,
    List<AlarmPeriod>,
    List<AlarmOverride>,
    List<AlarmEntity>
  ) -> Unit,
  isSaving: Boolean = false,
  saveErrorMessage: String? = null,
  onDismissSaveError: () -> Unit = {}
) {
  val focusManager = LocalFocusManager.current

  val currentMinute = rememberCurrentMinute()

  /*
 * Состояние принадлежит ViewModel-сессии, а не экземпляру композиции.
 * После поворота новый экран получает тот же объект с тем же черновиком.
 */
  var draft by session.draftState
  var periods by session.periodsState
  var overrides by session.overridesState
  var method by session.methodState
  var showDiscardDialog by session.discardDialogState
  // Отдельный экран редактора графика смен (UI05): цикл-редактор не смешивается с общим.
  var showShiftEditor by remember { mutableStateOf(false) }
  // D5/P3.5: период накрыл датированные будильники — ждём выбора пользователя до записи.
  var datedConflict by remember { mutableStateOf(emptyList<AlarmEntity>()) }
  var confirmDatedRemoval by remember { mutableStateOf(false) }

  val isNew = session.isNew
  val currentAlarm = session.currentAlarm()
  val hasUnsavedChanges =
    session.hasUnsavedChanges()

  fun requestCancel() {
    if (isSaving) {
      return
    }
    if (hasUnsavedChanges) {
      showDiscardDialog = true
    } else {
      onCancel()
    }
  }

  BackHandler {
    requestCancel()
  }
  val validation = remember(draft, method, currentMinute) {
    when (method) {
      EditMethod.ONCE -> AlarmEditorValidator.validateOnce(effective(draft, EditMethod.ONCE), currentMinute)
      EditMethod.WEEKLY -> AlarmEditorValidator.validateWeekly(draft)
      EditMethod.CALENDAR -> AlarmEditorValidator.validateCalendar(draft)
      EditMethod.SHIFT -> AlarmEditorValidator.validateShift(draft)
    }
  }

  /**
   * D5/P3.5: сохранить, если периоды не накрыли чужие датированные будильники.
   *
   * Проверяются только дни, которые черновик накрывает впервые, поэтому повторное сохранение
   * уже известного пересечения не блокирует запись.
   */
  fun requestSave() {
    if (isSaving || !validation.canSave) {
      return
    }

    val conflicts = DatedPeriodWarning.crossAlarmConflicts(
      currentPeriods = periods,
      savedPeriods = session.initialPeriods(),
      alarms = allAlarms,
      editingAlarmId = currentAlarm.id
    )

    if (conflicts.isEmpty()) {
      onSave(currentAlarm, periods, overrides)
    } else {
      datedConflict = conflicts
    }
  }

  if (showShiftEditor) {
    ShiftEditorScreen(
      draft = draft,
      onChange = { draft = it },
      periods = periods,
      onPeriodsChange = { periods = it },
      overrides = overrides,
      onOverridesChange = { overrides = it },
      onBack = { showShiftEditor = false },
    )
    return
  }

  Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
  Column(
    modifier = Modifier
      .fillMaxSize()
      .verticalScroll(rememberScrollState())
      .padding(16.dp),
    horizontalAlignment = Alignment.Start
  ) {
    Text(
      if (isNew) "Новый будильник" else "Будильник",
      style = MaterialTheme.typography.headlineSmall,
      textAlign = TextAlign.Center,
      modifier = Modifier.fillMaxWidth()
    )

    // ── Основное ──
    SectionCard("Основное") {
      OutlinedTextField(
        value = draft.label,
        onValueChange = { draft = draft.copy(label = it) },
        label = { Text("Название (необязательно)") },
        singleLine = true,
        keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences, imeAction = ImeAction.Done),
        keyboardActions = KeyboardActions(onDone = { focusManager.clearFocus() } ),
        modifier = Modifier.fillMaxWidth()
      )
      Spacer(Modifier.height(8.dp))
      Row(verticalAlignment = Alignment.CenterVertically) {
        Switch(checked = draft.enabled, onCheckedChange = { draft = draft.copy(enabled = it) })
        Spacer(Modifier.width(8.dp))
        Text("Включён", style = MaterialTheme.typography.bodyMedium)
      }
    }
    // ── Когда звонить ──
    Spacer(Modifier.height(16.dp))
    SectionCard("Когда звонить") {
      EqualChips(
        items = listOf(EditMethod.ONCE, EditMethod.WEEKLY, EditMethod.CALENDAR, EditMethod.SHIFT),
        columns = 1,
        label = {
          when (it) {
            EditMethod.ONCE -> "Разово"
            EditMethod.WEEKLY -> "По дням недели"
            EditMethod.CALENDAR -> "По выходным и праздникам"
            EditMethod.SHIFT -> "По графику"
          }
        },
        selected = { method == it },
        onSelect = { m ->
          if (method == m) return@EqualChips
          when (m) {
            EditMethod.ONCE -> {
              method = EditMethod.ONCE
              // Разовый по умолчанию удаляется после срабатывания (для нового способа — вкл).
              // honorHolidays сбрасываем: праздничная переклассификация к разовому неприменима.
              draft = draft.copy(mode = AlarmEntity.MODE_WEEKLY, deleteAfterFiring = true, honorHolidays = false)
            }
            EditMethod.WEEKLY -> {
              method = EditMethod.WEEKLY
              draft = draft.copy(mode = AlarmEntity.MODE_WEEKLY, targetEpochDay = null)
            }
            EditMethod.CALENDAR -> {
              method = EditMethod.CALENDAR
              // Инвариант D-1: в этом режиме календарь не выключается. Инвариант D-5: полярность
              // не трогаем — legacy-колонка, расчёт читает её только у режима calendar.
              draft = draft.copy(
                mode = AlarmEntity.MODE_CALENDAR,
                honorHolidays = true,
                deleteAfterFiring = false,
                targetEpochDay = null
              )
            }
            EditMethod.SHIFT -> {
              method = EditMethod.SHIFT
              draft = HolidayModePolicy.normalize(
                draft.copy(
                  mode = AlarmEntity.MODE_SHIFT,
                  targetEpochDay = null,
                  // Никакой график по умолчанию не выбран (владелец, 2026-10-10):
                  // пользователь осознанно берёт шаблон или собирает свой с чистого листа.
                  presetId = "",
                  cycleSpec = null,
                  anchorEpochDay =
                    if (draft.anchorEpochDay == 0L) {
                      LocalDate.now().toEpochDay()
                    } else {
                      draft.anchorEpochDay
                    }
                )
              )
              // Первый выбор режима — сразу проваливаемся в настройки графика
              // (владелец, 2026-10-10): иначе пользователь не поймёт, что график надо настроить.
              showShiftEditor = true
            }
          }
        },
      )
      Spacer(Modifier.height(12.dp))
      when (method) {
        EditMethod.ONCE -> OnceContent(draft, { draft = it }, periods, { periods = it })
        EditMethod.WEEKLY -> WeeklyDaysContent(draft, { draft = it }, rememberEditorWeekStart())
        EditMethod.CALENDAR -> CalendarContent(draft) { draft = it }
        EditMethod.SHIFT -> {
          // Точка входа в отдельный экран редактора графика (UI05): в общем редакторе
          // остаётся только сводка «какой график выбран».
          val spec = draft.cycleSpec?.let { ShiftCycleCodec.decodeOrNull(it) }
          val graphTitle = if (spec != null) {
            "свой цикл (${spec.size} дн.)"
          } else {
            ShiftPresets.byId(draft.presetId)?.title
              ?: if (draft.presetId.isBlank()) "не выбран" else draft.presetId
          }
          Text("График: $graphTitle", style = MaterialTheme.typography.bodyMedium)
          Spacer(Modifier.height(8.dp))
          Button(
            onClick = { showShiftEditor = true },
            modifier = Modifier.fillMaxWidth()
          ) { Text("Настроить график") }
        }
      }
    }
    // ── Когда не звонить ──
    // Legacy-разовому («ближайшее время») вся секция не нужна. Датированному периоды тоже НЕ
    // глушат звонок (D5), но секция остаётся: предупреждение должно срабатывать в обе стороны,
    // включая создание/правку периода поверх выбранной даты.
    val datedOnce = method == EditMethod.ONCE && draft.targetEpochDay != null
    if (method != EditMethod.ONCE || datedOnce) {
      Spacer(Modifier.height(16.dp))
      SectionCard("Когда не звонить") {
        if (datedOnce) {
          Text(
            "Датированный звонок не глушится отпуском, больничным и праздниками. " +
              "Если дата попадёт в период, редактор предупредит.",
            style = MaterialTheme.typography.bodySmall
          )
          Spacer(Modifier.height(8.dp))
        }
        // «По выходным и праздникам»: тумблер «Учитывать праздники» не показываем — календарь в этом
        // режиме не выключается (инвариант D-1).
        if (method != EditMethod.CALENDAR && !datedOnce) {
          HolidaySection(draft = draft, onChange = { draft = it })
          Spacer(Modifier.height(16.dp))
        }
        // Периоды-глушилки (отпуск/больничный/за свой счёт/сессия) — и сменам, и «по дням недели»
        // (офисные 5/2 тоже уходят в отпуск), и режиму календаря (инвариант D-4).
        VacationSection(
          alarmId = draft.id,
          periods = periods,
          periodKinds = periodKindsFor(draft),
          // Через replacePeriod: пересекающиеся части старых периодов вырезаются, поэтому перекрытий
          // не возникает — иначе «заморозка цикла» считала бы дни пересечения дважды (F-2).
          onAdd = { periods = CalendarRangeEdits.replacePeriod(periods, it) },
          onRemove = { p -> periods = periods - p }
        )
        if (method == EditMethod.SHIFT) {
          Spacer(Modifier.height(16.dp))
          FreezeCycleToggle(draft) { draft = it }
        }
      }
      }
    // ── Проверка ──
    Spacer(Modifier.height(16.dp))
    SectionCard("Проверка") {
      SchedulePreview(alarm = currentAlarm, periods = periods, overrides = overrides, now = currentMinute)
      if (method == EditMethod.WEEKLY || method == EditMethod.CALENDAR) {
        // Календарь обоих способов рисует точки через AlarmTimes.firesOn — режим различает их сам.
        Spacer(Modifier.height(8.dp))
        WeeklyCalendarSection(currentAlarm, periods, onPeriodsChange = { periods = it })
      }
    }
    if (!validation.canSave) {
      Spacer(Modifier.height(16.dp))
      EditorValidationCard(validation)
    }

    saveErrorMessage?.let { message ->
      Spacer(Modifier.height(16.dp))

      EditorSaveErrorCard(
        message = message,
        onDismiss = onDismissSaveError
      )
    }

    Spacer(Modifier.height(24.dp))

    Row(
      modifier = Modifier.fillMaxWidth(),
      horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
      OutlinedButton(onClick = ::requestCancel, enabled = !isSaving, modifier = Modifier.weight(1f)) { Text("Отмена") }
      Button(
        onClick = { requestSave() },
        enabled = validation.canSave && !isSaving,
        modifier = Modifier.weight(1f)
      ) {
        if (isSaving) {
          CircularProgressIndicator(
            modifier = Modifier.size(18.dp),
            strokeWidth = 2.dp,
            color = MaterialTheme.colorScheme.onPrimary
          )

          Spacer(Modifier.width(8.dp))
          Text("Сохранение")
        } else {
          Text("Сохранить")
        }
      }
    }
  }

    // D5/P3.5: период накрыл датированные будильники — три варианта до финального сохранения.
    if (datedConflict.isNotEmpty() && !confirmDatedRemoval) {
      PeriodDatedConflictDialog(
        dated = datedConflict,
        onKeepPeriod = {
          datedConflict = emptyList()
          onSave(currentAlarm, periods, overrides)
        },
        onRemoveDated = { confirmDatedRemoval = true },
        onCancel = { datedConflict = emptyList() }
      )
    }

    // Удаление — необратимое действие: отдельное явное подтверждение перед безопасной границей.
    if (confirmDatedRemoval && datedConflict.isNotEmpty()) {
      AlertDialog(
        onDismissRequest = { confirmDatedRemoval = false },
        title = { Text("Удалить датированные будильники без возврата?") },
        text = {
          Column {
            Text(
              "Период будет сохранён после удаления. Если удалить не удастся, период не сохранится."
            )
            Spacer(Modifier.height(8.dp))
            datedConflict.forEach { alarm ->
              Text("• ${datedAlarmLine(alarm)}", style = MaterialTheme.typography.bodyMedium)
            }
          }
        },
        confirmButton = {
          TextButton(
            onClick = {
              val toRemove = datedConflict
              datedConflict = emptyList()
              confirmDatedRemoval = false
              onSaveRemovingDated(currentAlarm, periods, overrides, toRemove)
            }
          ) { Text("Удалить и сохранить") }
        },
        dismissButton = {
          TextButton(onClick = { confirmDatedRemoval = false }) { Text("Отмена") }
        }
      )
    }

    if (showDiscardDialog) {
      AlertDialog(
        onDismissRequest = {
          showDiscardDialog = false
        },
        title = {
          Text("Не сохранять изменения?")
        },
        text = {
          Text("В редакторе есть несохранённые изменения.")
        },
        confirmButton = {
          TextButton(
            onClick = {
              showDiscardDialog = false
              onCancel()
            }
          ) {
            Text("Не сохранять")
          }
        },
        dismissButton = {
          TextButton(
            onClick = {
              showDiscardDialog = false
            }
          ) {
            Text("Продолжить")
          }
        }
      )
    }
  }
}

/**
 * Блокирующие проблемы текущего черновика.
 *
 * Карточка находится рядом с кнопкой сохранения, чтобы пользователь видел причину,
 * по которой действие недоступно.
 */
@Composable
private fun EditorValidationCard(validation: AlarmEditorValidation) {
  Surface(
    modifier = Modifier.fillMaxWidth(),
    shape = RoundedCornerShape(12.dp),
    color = MaterialTheme.colorScheme.errorContainer,
    contentColor = MaterialTheme.colorScheme.onErrorContainer
  ) {
    Column(Modifier.padding(12.dp)) {
      Text(
        "Нужно исправить перед сохранением",
        style = MaterialTheme.typography.titleSmall,
        fontWeight = FontWeight.Bold
      )

      validation.issues.forEach { issue ->
        Spacer(Modifier.height(4.dp))
        Text(
          "• ${issue.message}",
          style = MaterialTheme.typography.bodySmall
        )
      }
    }
  }
}

/** Ошибка транзакционной записи данных будильника. */
@Composable
private fun EditorSaveErrorCard(
  message: String,
  onDismiss: () -> Unit
) {
  Surface(
    modifier = Modifier.fillMaxWidth(),
    shape = RoundedCornerShape(12.dp),
    color = MaterialTheme.colorScheme.errorContainer,
    contentColor =
      MaterialTheme.colorScheme.onErrorContainer
  ) {
    Column(
      Modifier.padding(12.dp)
    ) {
      Text(
        "Не удалось сохранить",
        style = MaterialTheme.typography.titleSmall,
        fontWeight = FontWeight.Bold
      )

      Spacer(Modifier.height(4.dp))
      Text(
        message,
        style = MaterialTheme.typography.bodySmall
      )

      TextButton(
        onClick = onDismiss
      ) {
        Text("Скрыть")
      }
    }
  }
}

/** Крупная кнопка-время: открывает компактный пикер по тапу (общая для «Разово» и «По дням недели»). */
@Composable
private fun TimeButton(draft: AlarmEntity, onChange: (AlarmEntity) -> Unit) {
  var pickingTime by remember { mutableStateOf(false) }
  Row(verticalAlignment = Alignment.CenterVertically) {
    Text("Время:", style = MaterialTheme.typography.titleMedium)
    Spacer(Modifier.width(8.dp))
    TextButton(onClick = { pickingTime = true }) {
      Text("%02d:%02d".format(draft.hour, draft.minute), style = MaterialTheme.typography.displaySmall)
    }
  }
  if (pickingTime) {
    TimePickerDialog(
      time = LocalTime.of(draft.hour, draft.minute),
      onPick = { t -> onChange(draft.copy(hour = t.hour, minute = t.minute)) },
      onDismiss = { pickingTime = false }
    )
  }
}

/** Способ «Разово»: ближайшее время либо явная календарная дата (1.2.0). */
@Composable
private fun OnceContent(
  draft: AlarmEntity,
  onChange: (AlarmEntity) -> Unit,
  periods: List<AlarmPeriod>,
  onPeriodsChange: (List<AlarmPeriod>) -> Unit,
) {
  val dated = draft.targetEpochDay != null
  var pickingDate by remember { mutableStateOf(false) }

  EqualChips(
    items = listOf(false, true),
    columns = 2,
    label = { if (it) "На дату" else "Ближайшее время" },
    selected = { dated == it },
    onSelect = { wantsDate ->
      if (wantsDate == dated) return@EqualChips
      onChange(
        if (wantsDate) {
          // На дату: стартуем с сегодняшнего дня; пользователь выбирает дату и время.
          draft.copy(
            targetEpochDay = draft.targetEpochDay ?: LocalDate.now().toEpochDay(),
            deleteAfterFiring = false
          )
        } else {
          draft.copy(targetEpochDay = null)
        }
      )
    },
  )
  Spacer(Modifier.height(8.dp))

  if (dated) {
    val target = draft.targetEpochDay?.let { LocalDate.ofEpochDay(it) } ?: LocalDate.now()
    Row(verticalAlignment = Alignment.CenterVertically) {
      Text("Дата:", style = MaterialTheme.typography.titleMedium)
      Spacer(Modifier.width(8.dp))
      TextButton(onClick = { pickingDate = true }) {
        Text(target.localized(), style = MaterialTheme.typography.titleMedium)
      }
    }
    TimeButton(draft, onChange)
    Spacer(Modifier.height(8.dp))
    Text(
      "Прозвонит один раз в выбранные дату и время. После срабатывания будильник удалится.",
      style = MaterialTheme.typography.bodySmall
    )
    if (pickingDate) {
      StartDatePickerDialog(
        initial = target,
        onPick = { picked -> onChange(draft.copy(targetEpochDay = picked.toEpochDay())) },
        onDismiss = { pickingDate = false }
      )
    }

    // D5: предупреждение в обе стороны (дата внутри периода / период поверх даты). Периоды не
    // меняют момент звонка — поэтому выбор только «оставить» или «убрать период».
    val covering = draft.targetEpochDay
      ?.let { DatedPeriodWarning.periodsCovering(periods, it) }
      .orEmpty()
    var warningDismissed by remember(draft.targetEpochDay, covering) { mutableStateOf(false) }
    if (covering.isNotEmpty() && !warningDismissed) {
      Spacer(Modifier.height(12.dp))
      DatedPeriodWarningCard(
        covering = covering,
        onKeep = { warningDismissed = true },
        onRemovePeriods = { onPeriodsChange(periods - covering.toSet()) },
      )
    }
  } else {
    TimeButton(draft, onChange)
    Spacer(Modifier.height(8.dp))
    Text(
      "Прозвонит один раз в ближайшее наступление этого времени.",
      style = MaterialTheme.typography.bodySmall
    )
    Spacer(Modifier.height(8.dp))
    Row(verticalAlignment = Alignment.CenterVertically) {
      Switch(
        checked = draft.deleteAfterFiring,
        onCheckedChange = { onChange(draft.copy(deleteAfterFiring = it)) }
      )
      Spacer(Modifier.width(8.dp))
      Text("Удалить после срабатывания", style = MaterialTheme.typography.bodyMedium)
    }
  }
}

/** D5: дата датированного будильника попадает в период без будильника. */
@Composable
private fun DatedPeriodWarningCard(
  covering: List<AlarmPeriod>,
  onKeep: () -> Unit,
  onRemovePeriods: () -> Unit,
) {
  val ranges = covering.joinToString("; ") { p ->
    val from = LocalDate.ofEpochDay(p.fromEpochDay).localized()
    val to = LocalDate.ofEpochDay(p.toEpochDay).localized()
    if (from == to) from else "$from – $to"
  }
  Surface(
    modifier = Modifier.fillMaxWidth(),
    shape = RoundedCornerShape(12.dp),
    color = MaterialTheme.colorScheme.secondaryContainer,
    contentColor = MaterialTheme.colorScheme.onSecondaryContainer
  ) {
    Column(Modifier.padding(12.dp)) {
      Text(
        "Дата попадает в период без будильника",
        style = MaterialTheme.typography.titleSmall,
        fontWeight = FontWeight.Bold
      )
      Spacer(Modifier.height(4.dp))
      Text(
        "$ranges. Датированный звонок всё равно прозвучит: периоды не глушат и не переносят выбранную дату.",
        style = MaterialTheme.typography.bodySmall
      )
      Spacer(Modifier.height(8.dp))
      OutlinedButton(onClick = onKeep, modifier = Modifier.fillMaxWidth()) {
        Text("Оставить звонок")
      }
      Spacer(Modifier.height(8.dp))
      OutlinedButton(onClick = onRemovePeriods, modifier = Modifier.fillMaxWidth()) {
        Text("Убрать период")
      }
    }
  }
}

/**
 * D5/P3.5: сохранение периода накрыло датированные будильники других записей.
 *
 * Три равнозначных выбора столбцом (как в диалоге выключения повторяющегося): оставить период
 * (датированные продолжат звонить), убрать датированные (с отдельным подтверждением удаления)
 * или отменить сохранение. Молчаливого удаления/глушения нет.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun PeriodDatedConflictDialog(
  dated: List<AlarmEntity>,
  onKeepPeriod: () -> Unit,
  onRemoveDated: () -> Unit,
  onCancel: () -> Unit,
) {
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
        Text(
          "Период накрывает датированные будильники",
          style = MaterialTheme.typography.headlineSmall
        )
        Spacer(Modifier.height(10.dp))
        Text(
          "Отпуск и больничный не глушат выбранную дату — эти звонки прозвучат:",
          style = MaterialTheme.typography.bodyMedium
        )
        Spacer(Modifier.height(8.dp))
        dated.forEach { alarm ->
          Text(
            "• ${datedAlarmLine(alarm)}",
            style = MaterialTheme.typography.bodyMedium
          )
        }
        Spacer(Modifier.height(14.dp))
        OutlinedButton(onClick = onKeepPeriod, modifier = Modifier.fillMaxWidth()) {
          Text("Оставить период")
        }
        Spacer(Modifier.height(8.dp))
        OutlinedButton(onClick = onRemoveDated, modifier = Modifier.fillMaxWidth()) {
          Text("Убрать датированные")
        }
        Spacer(Modifier.height(8.dp))
        OutlinedButton(onClick = onCancel, modifier = Modifier.fillMaxWidth()) {
          Text("Отмена")
        }
      }
    }
  }
}

/** Метка, дата и время датированной записи для списка в предупреждении (D5/P3.5). */
private fun datedAlarmLine(alarm: AlarmEntity): String {
  val title = alarm.label.ifBlank { "Без названия" }
  val day = alarm.targetEpochDay?.let { LocalDate.ofEpochDay(it).localized() }.orEmpty()
  val time = "%02d:%02d".format(alarm.hour, alarm.minute)
  return "$title — $day, $time"
}

/**
 * Способ «По выходным и праздникам»: только время + пояснение.
 *
 * Секции дней повтора здесь нет: маска в этом режиме в расчёте не участвует
 * (инвариант D-2 фазы D) и не обнуляется, поэтому возврат в «По дням недели» дни сохраняет.
 */
@Composable
private fun CalendarContent(draft: AlarmEntity, onChange: (AlarmEntity) -> Unit) {
  TimeButton(draft, onChange)
  Spacer(Modifier.height(8.dp))
  Text(
    "Звонит в выходные и праздники, в том числе перенесённые. Дни повтора не задаются.",
    style = MaterialTheme.typography.bodySmall
  )
  // Чьи «выходные» — глобальная рабочая неделя пользователя из настроек (TC04, Q5).
  val context = LocalContext.current
  val globalWeek = remember { SettingsStore(context).globalWorkWeek() }
  val workDays = DayOfWeek.entries
    .filter { it in globalWeek.workingDays }
    .joinToString(", ") { DOW_SHORT[it.value - 1] }
  Text(
    "Ваша рабочая неделя: $workDays. Выходные — остальные дни.",
    style = MaterialTheme.typography.bodySmall
  )
}

/** Фактический день начала недели из настройки (AUTO → из локали) — только для порядка отображения. */
@Composable
private fun rememberEditorWeekStart(): DayOfWeek {
  val context = LocalContext.current
  return remember { SettingsStore(context).weekStart().resolve(Locale.getDefault()) }
}

/** Нейминг пары учебных недель из настроек — для бейджа «сейчас: …» в календаре. */
@Composable
private fun rememberEditorWeekPairNaming(): WeekPairNaming {
  val context = LocalContext.current
  return remember { SettingsStore(context).weekPairNaming() }
}

/** Способ «По дням недели»: время + пресеты дней + чекбоксы дней. */
@Composable
private fun WeeklyDaysContent(
  draft: AlarmEntity,
  onChange: (AlarmEntity) -> Unit,
  weekStart: DayOfWeek = DayOfWeek.MONDAY,
) {
  TimeButton(draft, onChange)
  Spacer(Modifier.height(16.dp))

  Text("Дни повтора:", style = MaterialTheme.typography.titleMedium)
  Spacer(Modifier.height(8.dp))
  // Дни повтора — нейтральные (звонок может быть не по работе: тренировка, кружок). «Рабочая неделя»
  // как понятие движка (work/off + начало недели) — отдельная будущая настройка, см. roadmap.
  val allDays = AlarmTimes.maskOf(*DayOfWeek.entries.toTypedArray())
  val weekdays = AlarmTimes.maskOf(
    DayOfWeek.MONDAY, DayOfWeek.TUESDAY, DayOfWeek.WEDNESDAY, DayOfWeek.THURSDAY, DayOfWeek.FRIDAY
  )
  val weekends = AlarmTimes.maskOf(DayOfWeek.SATURDAY, DayOfWeek.SUNDAY)
  Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
      OutlinedButton(
        onClick = { onChange(draft.copy(daysMask = allDays)) },
        modifier = Modifier.weight(1f)
      ) { Text("Все") }
      OutlinedButton(
        onClick = { onChange(draft.copy(daysMask = weekdays)) },
        modifier = Modifier.weight(1f)
      ) { Text("Будни") }
    }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
      OutlinedButton(
        onClick = { onChange(draft.copy(daysMask = weekends)) },
        modifier = Modifier.weight(1f)
      ) { Text("Выходные") }
      OutlinedButton(
        onClick = { onChange(draft.copy(daysMask = 0)) },
        modifier = Modifier.weight(1f)
      ) { Text("Очистить") }
    }
  }
  Spacer(Modifier.height(8.dp))
  FlowRow(
    modifier = Modifier.fillMaxWidth(),
    horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterHorizontally)
  ) {
    orderedDaysOfWeek(weekStart).forEach { day ->
      val on = AlarmTimes.maskHas(draft.daysMask, day)
      val toggle = {
        val bit = AlarmTimes.bitOf(day)
        onChange(draft.copy(daysMask = if (on) draft.daysMask and bit.inv() else draft.daysMask or bit))
      }
      Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.clickable { toggle() }
      ) {
        Checkbox(checked = on, onCheckedChange = { toggle() })
        Text(DOW_SHORT[day.value - 1])
      }
    }
  }
  if (draft.daysMask == 0) {
    Spacer(Modifier.height(8.dp))
    Text(
      "Дни не выбраны — выбери дни повтора или воспользуйся пресетами.",
      style = MaterialTheme.typography.bodySmall
    )
  }
}

/** Тумблер «Заморозить цикл на время отпуска» (только для графика). */
@Composable
private fun FreezeCycleToggle(draft: AlarmEntity, onChange: (AlarmEntity) -> Unit) {
  Row(
    modifier = Modifier.fillMaxWidth(),
    verticalAlignment = Alignment.CenterVertically
  ) {
    Switch(
      checked = draft.freezeCycleDuringOff,
      onCheckedChange = { onChange(draft.copy(freezeCycleDuringOff = it)) }
    )
    Spacer(Modifier.width(8.dp))
    Column {
      Text("Заморозить цикл на время отпуска", style = MaterialTheme.typography.bodyMedium)
      Text(
        if (draft.freezeCycleDuringOff)
          "После отпуска цикл продолжится с той смены, где ты ушёл."
        else
          "Цикл крутится по календарю; после отпуска — смена «по графику».",
        style = MaterialTheme.typography.bodySmall
      )
    }
  }
}

/** Строка «Следующий звонок: дата · время» — из боевого расчёта [AlarmTimes.next] (тот же движок). */
@Composable
private fun NextRingLine(alarm: AlarmEntity, periods: List<AlarmPeriod>, overrides: List<AlarmOverride>, now: LocalDateTime) {
  val context = LocalContext.current
  // Глобальная рабочая неделя — вход движка (TC03); настройка в DE-хранилище.
  val globalWeek = remember { SettingsStore(context).globalWorkWeek() }
  val dayOverrides = remember(overrides) { overrides.mapNotNull { it.toDayOverrideOrNull() } }
  val next = remember(alarm, periods, dayOverrides, now, globalWeek) {
    AlarmTimes.next(alarm, periods, dayOverrides, now, globalWeek)
  }
  Text(
    next?.let { "Следующий звонок: ${it.toLocalDate().localized()} · %02d:%02d".format(it.hour, it.minute) }
      ?: "Следующий звонок: не запланирован",
    style = MaterialTheme.typography.bodyMedium
  )
}

/**
 * Превью «Проверка»: строка «Следующий звонок» + для графика мини-лента 14 дней (цвет типа +
 * колокольчик) и строки ближайших звонков (с «накануне» для ночей); для «по дням недели» — ближайшие
 * 3 срабатывания. Всё считается движком ([AlarmTimes]/[ShiftEngine]) — совпадает с реальным звонком.
 */
@Composable
private fun SchedulePreview(alarm: AlarmEntity, periods: List<AlarmPeriod>, overrides: List<AlarmOverride>, now: LocalDateTime) {
  val dark = MaterialTheme.colorScheme.surface.luminance() < 0.5f
  val today = now.toLocalDate()
  val previewContext = LocalContext.current
  // Глобальная рабочая неделя — вход движка (TC03); настройка в DE-хранилище.
  val globalWeek = remember { SettingsStore(previewContext).globalWorkWeek() }
  val dayOverrides = remember(overrides) { overrides.mapNotNull { it.toDayOverrideOrNull() } }

  NextRingLine(
    alarm = alarm,
    periods = periods,
    overrides = overrides,
    now = now
  )

  if (alarm.mode == AlarmEntity.MODE_SHIFT) {
    val calendar = remember(alarm.honorHolidays, today) {
      ProductionCalendars.calendarFor(alarm.honorHolidays, today.year)
    }
    val schedule = remember(alarm, periods, dayOverrides) {
      AlarmTimes.shiftScheduleOf(alarm, periods, dayOverrides)
    }
    if (schedule == null) {
      Text("Не удалось построить график для превью.", style = MaterialTheme.typography.bodySmall)
    } else {
      Spacer(Modifier.height(8.dp))
      Text("Ближайшие дни", style = MaterialTheme.typography.labelMedium)
      Spacer(Modifier.height(4.dp))
      PreviewStrip(schedule, calendar, today, days = 14, dark = dark)
      Spacer(Modifier.height(8.dp))
      val occ = remember(schedule, calendar, now) { ShiftEngine.nextAlarms(now, schedule, count = 6, calendar = calendar) }
      if (occ.isEmpty()) {
        Text("Ближайших звонков нет.", style = MaterialTheme.typography.bodySmall)
      } else {
        occ.forEach { OccurrenceRow(it) }
      }
    }
  } else if (alarm.mode == AlarmEntity.MODE_CALENDAR || alarm.daysMask != 0) {
    // «По дням недели» и «По выходным и праздникам» — ближайшие 3 срабатывания тем же движком.
    // Для calendar маска не показатель (инвариант D-2), поэтому режим проверяется отдельно:
    // иначе запись с пустой маской осталась бы только со строкой «Следующий звонок» выше.
    val firings = remember(alarm, periods, dayOverrides, now, globalWeek) {
      buildList {
        var cursor = now
        repeat(3) {
          val f = AlarmTimes.next(alarm, periods, dayOverrides, cursor, globalWeek) ?: return@buildList
          add(f)
          cursor = f
        }
      }
    }
    if (firings.isNotEmpty()) {
      Spacer(Modifier.height(4.dp))
      Text("Ближайшие дни", style = MaterialTheme.typography.labelMedium)
      firings.forEach {
        Text(
          "• ${it.toLocalDate().localized()} · %02d:%02d".format(it.hour, it.minute),
          style = MaterialTheme.typography.bodySmall
        )
      }
    }
  }
}

/** Мини-лента ближайших [days] дней: цвет типа смены + число + колокольчик, если звонит. */
@Composable
private fun PreviewStrip(
  schedule: ShiftSchedule,
  calendar: ru.titeha.shiftalarm.schedule.ProductionCalendar?,
  start: LocalDate,
  days: Int,
  dark: Boolean
) {
  val onCell = onCellColor(dark)
  Row(
    modifier = Modifier
      .fillMaxWidth()
      .horizontalScroll(rememberScrollState()),
    horizontalArrangement = Arrangement.spacedBy(3.dp)
  ) {
    for (k in 0 until days) {
      val d = start.plusDays(k.toLong())
      val cat = ShiftEngine.shiftOn(d, schedule).category
      val rings = ShiftEngine.wakeTimeOn(d, schedule, calendar) != null
      Column(
        modifier = Modifier
          .width(34.dp)
          .background(colorOf(categoryToDayKind(cat), dark), RoundedCornerShape(6.dp))
          .padding(vertical = 4.dp),
        horizontalAlignment = Alignment.CenterHorizontally
      ) {
        Text(DOW_SHORT[d.dayOfWeek.value - 1], color = onCell, style = MaterialTheme.typography.labelSmall, maxLines = 1)
        Text("${d.dayOfMonth}", color = onCell, style = MaterialTheme.typography.labelMedium, maxLines = 1)
        if (rings) {
          Icon(Icons.Filled.Notifications, contentDescription = null, tint = onCell, modifier = Modifier.size(11.dp))
        } else {
          Spacer(Modifier.height(11.dp))
        }
      }
    }
  }
}

/** Строка ближайшего звонка смены: «Пн 13 · Утро · звонок 05:30» (для ночи — «звонок накануне»). */
@Composable
private fun OccurrenceRow(occ: ru.titeha.shiftalarm.schedule.AlarmOccurrence) {
  val dow = DOW_SHORT[occ.servedDate.dayOfWeek.value - 1]
  val label = labelOfCategory(occ.shift.category)
  val time = "%02d:%02d".format(occ.ringAt.hour, occ.ringAt.minute)
  val alarm = if (occ.eveningBefore) "звонок накануне, $time" else "звонок $time"
  Text("$dow ${occ.servedDate.dayOfMonth} · $label · $alarm", style = MaterialTheme.typography.bodySmall)
}

/** День развёрнутого цикла: индекс + слот + порядковый номер внутри своего блока. */
private data class CycleDay(
  val index: Int,
  val slot: ShiftType,
  val ordinalInBlock: Int,
  val blockSize: Int
)

/** Развернуть слоты в дни с метаданными блока (порядковый номер дня внутри блока). */
private fun cycleDaysOf(slots: List<ShiftType>): List<CycleDay> {
  val result = mutableListOf<CycleDay>()
  var idx = 0
  ShiftCycle.group(slots).forEach { run ->
    for (o in 0 until run.count) {
      result.add(CycleDay(idx, run.slot, o + 1, run.count))
      idx++
    }
  }
  return result
}

/** Дата вопроса-якоря: «ср 15 июля» (день недели + число + месяц в родительном формате). */
private val QUESTION_DATE_FMT = DateTimeFormatter.ofPattern("EEE d MMMM", Locale.getDefault())
private fun LocalDate.questionFormat(): String = format(QUESTION_DATE_FMT)

/**
 * Якорь цикла через вопрос «Сегодня, ... — какая смена?». Пользователь выбирает тип, а при
 * неоднозначности (тип встречается несколько раз) — конкретный день цикла. Хранение — [CycleAnchor]:
 * опорная дата = сегодня − индекс выбранного дня, инвариант «сегодня резолвится в выбранный день».
 * Для существующего будильника показывается summary из текущего anchor.
 */
@Composable
private fun CycleAnchorQuestion(draft: AlarmEntity, onChange: (AlarmEntity) -> Unit) {
  val today = remember { LocalDate.now() }
  val slots = remember(draft.cycleSpec, draft.presetId) { AlarmTimes.shiftBase(draft)?.slots ?: emptyList() }
  if (slots.isEmpty()) {
    Text("Цикл не задан.", style = MaterialTheme.typography.bodySmall)
    return
  }
  val days = remember(slots) { cycleDaysOf(slots) }
  val currentIndex = CycleAnchor.todayIndex(today, LocalDate.ofEpochDay(draft.anchorEpochDay), slots.size)
  val anchorDate = LocalDate.ofEpochDay(draft.anchorEpochDay)
  val dark = MaterialTheme.colorScheme.surface.luminance() < 0.5f

  var picking by remember { mutableStateOf(false) }
  var chosenCat by remember { mutableStateOf<ShiftCategory?>(null) }
  var pickingDate by remember { mutableStateOf(false) }
  var showAdvanced by remember { mutableStateOf(false) }

  fun applyIndex(idx: Int) {
    onChange(draft.copy(anchorEpochDay = CycleAnchor.anchorDateForToday(today, idx).toEpochDay()))
    picking = false
    chosenCat = null
  }

  if (!picking) {
    val cur = days.getOrNull(currentIndex) ?: days.first()
    Row(verticalAlignment = Alignment.CenterVertically) {
      // Значение в скобках — всегда отдельной строкой: иначе длинный текст сдвигает кнопку
      // «Изменить» и она расползается на две строки (замечание владельца, 2026-10-10).
      Column(Modifier.weight(1f)) {
        Text(
          "Сегодня: ${labelOfCategory(cur.slot.category)}",
          style = MaterialTheme.typography.bodyMedium
        )
        Text(
          "(${cur.ordinalInBlock}-й из ${cur.blockSize})",
          style = MaterialTheme.typography.bodySmall
        )
      }
      TextButton(onClick = { picking = true; chosenCat = null }) { Text("Изменить") }
    }
    return
  }

  Text("Сегодня, ${today.questionFormat()} — какая смена?", style = MaterialTheme.typography.bodyMedium)
  Spacer(Modifier.height(6.dp))
  val cats = remember(days) { days.map { it.slot.category }.distinct() }
  EqualChips(
    items = cats,
    columns = 2,
    label = { labelOfCategory(it) },
    selected = { chosenCat == it },
    onSelect = { cat ->
      val candidates = days.filter { it.slot.category == cat }
      if (candidates.size == 1) applyIndex(candidates.first().index) else chosenCat = cat
    },
  )

  // Дизамбигуация: тип встречается несколько раз → показать дни, выбрать конкретный.
  chosenCat?.let { cat ->
    if (days.count { it.slot.category == cat } > 1) {
      Spacer(Modifier.height(8.dp))
      Text("Который из этих дней — сегодня?", style = MaterialTheme.typography.bodyMedium)
      Spacer(Modifier.height(4.dp))
      Row(
        modifier = Modifier
          .fillMaxWidth()
          .horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(3.dp)
      ) {
        days.forEach { di ->
          val isCandidate = di.slot.category == cat
          DaySquare(di, isCandidate, dark) { applyIndex(di.index) }
        }
      }
    }
  }

  // Дополнительно — альтернатива для вахты: «Начало цикла с даты» (день 1 = эта дата, можно будущую).
  Spacer(Modifier.height(8.dp))
  TextButton(onClick = { showAdvanced = !showAdvanced }) {
    Text(if (showAdvanced) "Скрыть дополнительно" else "Дополнительно")
  }
  if (showAdvanced) {
    Row(verticalAlignment = Alignment.CenterVertically) {
      Text("Начало цикла с даты:", style = MaterialTheme.typography.bodySmall)
      Spacer(Modifier.width(8.dp))
      TextButton(onClick = { pickingDate = true }) { Text(anchorDate.localized()) }
    }
    Text("День 1 цикла — эта дата (можно будущую: «заезд с …»).", style = MaterialTheme.typography.labelSmall)
  }
  TextButton(onClick = { picking = false; chosenCat = null }) { Text("Отмена") }

  if (pickingDate) {
    StartDatePickerDialog(
      initial = anchorDate,
      onPick = { d ->
        onChange(draft.copy(anchorEpochDay = d.toEpochDay()))
        picking = false
        chosenCat = null
      },
      onDismiss = { pickingDate = false }
    )
  }
}

/** Квадратик дня цикла: цвет типа + номер дня; кандидат — с подписью «N-й», прочие приглушены. */
@Composable
private fun DaySquare(day: CycleDay, active: Boolean, dark: Boolean, onClick: () -> Unit) {
  val onCell = onCellColor(dark)
  Column(
    modifier = Modifier
      .width(40.dp)
      .then(if (!active) Modifier.alpha(0.4f) else Modifier)
      .background(colorOf(categoryToDayKind(day.slot.category), dark), RoundedCornerShape(6.dp))
      .then(if (active) Modifier.clickable { onClick() } else Modifier)
      .padding(vertical = 4.dp),
    horizontalAlignment = Alignment.CenterHorizontally
  ) {
    Text("${day.index + 1}", color = onCell, style = MaterialTheme.typography.labelMedium, maxLines = 1)
    Text(
      if (active) "${day.ordinalInBlock}-й" else "",
      color = onCell,
      style = MaterialTheme.typography.labelSmall,
      maxLines = 1
    )
  }
}

/** Диалог выбора даты начала цикла (Material3). */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun StartDatePickerDialog(initial: LocalDate, onPick: (LocalDate) -> Unit, onDismiss: () -> Unit) {
  val state = rememberDatePickerState(initialSelectedDateMillis = initial.toEpochDay() * 86_400_000L)
  DatePickerDialog(
    onDismissRequest = onDismiss,
    confirmButton = {
      TextButton(onClick = {
        state.selectedDateMillis?.let { onPick(LocalDate.ofEpochDay(it / 86_400_000L)) }
        onDismiss()
      }) { Text("Готово") }
    },
    dismissButton = { TextButton(onClick = onDismiss) { Text("Отмена") } }
  ) { DatePicker(state = state) }
}

/** Сворачиваемый календарь недельного будильника (наглядно видно эффект «учитывать праздники»). */
@Composable
private fun WeeklyCalendarSection(
  alarm: AlarmEntity,
  periods: List<AlarmPeriod>,
  onPeriodsChange: (List<AlarmPeriod>) -> Unit,
) {
  var show by remember { mutableStateOf(false) }
  var rangeMode by remember { mutableStateOf(false) }
  var rangeStart by remember { mutableStateOf<LocalDate?>(null) }
  var pending by remember { mutableStateOf<Pair<LocalDate, LocalDate>?>(null) }

  TextButton(onClick = { show = !show }) {
    Text(if (show) "Скрыть календарь" else "Календарь")
  }
  if (show) {
    EqualChips(
      items = listOf(false, true),
      columns = 2,
      label = { if (it) "Диапазон" else "Один день" },
      selected = { rangeMode == it },
      onSelect = { v -> rangeMode = v; rangeStart = null },
    )
    Spacer(Modifier.height(4.dp))
    Text(
      when {
        !rangeMode -> "Нажми на день, чтобы добавить/убрать период (отпуск, больничный…)."
        rangeStart == null -> "Диапазон: нажми первый день."
        else -> "Начало: ${rangeStart!!.localized()}. Нажми второй день."
      },
      style = MaterialTheme.typography.bodySmall
    )
    Text("Или зажми день и веди пальцем — выделит диапазон.", style = MaterialTheme.typography.labelSmall)
    Spacer(Modifier.height(4.dp))
    WeeklyCalendar(
      alarm = alarm,
      weekStart = rememberEditorWeekStart(),
      periods = periods,
      highlightDay = rangeStart,
      onDayClick = { day ->
        if (!rangeMode) {
          pending = day to day
        } else {
          val start = rangeStart
          if (start == null) {
            rangeStart = day
          } else {
            pending = if (day.isBefore(start)) day to start else start to day
            rangeStart = null
          }
        }
      },
      onRangeSelected = { from, to -> pending = from to to; rangeStart = null }
    )
  }

  pending?.let { (from, to) ->
    val title = if (from == to) from.localized() else "${from.localized()} — ${to.localized()}"
    WeeklyPeriodDialog(
      title = title,
      periodKinds = periodKindsFor(alarm),
      onPickPeriod = { kind ->
        onPeriodsChange(applyPeriodRange(periods, alarm.id, from, to, kind))
        pending = null
      },
      onClear = {
        onPeriodsChange(clearPeriodRange(periods, from, to))
        pending = null
      },
      onDismiss = { pending = null }
    )
  }
}

/** Диалог периода без будильника для недельного календаря (без подмен смен). */
@Composable
private fun WeeklyPeriodDialog(
  title: String,
  periodKinds: List<PeriodKind>,
  onPickPeriod: (PeriodKind) -> Unit,
  onClear: () -> Unit,
  onDismiss: () -> Unit,
) {
  AlertDialog(
    onDismissRequest = onDismiss,
    title = { Text(title) },
    text = {
      Column(Modifier.verticalScroll(rememberScrollState())) {
        Text("Период (без будильника):", style = MaterialTheme.typography.bodyMedium)
        Spacer(Modifier.height(4.dp))
        periodKinds.forEach { kind ->
          TextButton(onClick = { onPickPeriod(kind) }, modifier = Modifier.fillMaxWidth()) {
            Text(kind.label, modifier = Modifier.fillMaxWidth())
          }
        }
        Spacer(Modifier.height(8.dp))
        TextButton(onClick = onClear, modifier = Modifier.fillMaxWidth()) {
          Text("Убрать период на этих днях", modifier = Modifier.fillMaxWidth())
        }
      }
    },
    confirmButton = {},
    dismissButton = { TextButton(onClick = onDismiss) { Text("Отмена") } }
  )
}

/**
 * Применить период типа [kind] на диапазон [from]..[to] к списку [periods]. Больничный, попавший в
 * отпуск, продлевает отпуск (ТК РФ, [VacationSick.applySick]); прочие типы заменяют только выбранную
 * часть. Общий помощник для сменного и недельного календарей.
 */
private fun applyPeriodRange(
  periods: List<AlarmPeriod>,
  alarmId: Long,
  from: LocalDate,
  to: LocalDate,
  kind: PeriodKind,
): List<AlarmPeriod> {
  val fromEpochDay = from.toEpochDay()
  val toEpochDay = to.toEpochDay()
  if (kind != PeriodKind.SICK) {
    return CalendarRangeEdits.replacePeriod(
      periods = periods,
      replacement = AlarmPeriod(alarmId = alarmId, fromEpochDay = fromEpochDay, toEpochDay = toEpochDay, reason = kind.label)
    )
  }
  // Больничный: отпуск ПРОДЛЕВАЕМ (ТК РФ); каникулы НЕ трогаем (строго фиксированы, это не отпуск);
  // прочие периоды режем на диапазоне.
  val fixedBreaks = periods.filter { PeriodKind.fromReason(it.reason) == PeriodKind.SCHOOL_BREAK }
  val nonVacation = CalendarRangeEdits.removeFromPeriods(
    periods = periods.filter {
      val k = PeriodKind.fromReason(it.reason)
      k != PeriodKind.VACATION && k != PeriodKind.SCHOOL_BREAK
    },
    fromEpochDay = fromEpochDay,
    toEpochDay = toEpochDay
  )
  val vacationSpans = periods
    .filter { PeriodKind.fromReason(it.reason) == PeriodKind.VACATION }
    .map { VacationSick.Span(from = it.fromEpochDay, to = it.toEpochDay, kind = PeriodKind.VACATION) }
  val sick = VacationSick.Span(from = fromEpochDay, to = toEpochDay, kind = PeriodKind.SICK)
  val vacationAndSick = VacationSick.applySick(periods = vacationSpans, sick = sick).map {
    AlarmPeriod(alarmId = alarmId, fromEpochDay = it.from, toEpochDay = it.to, reason = it.kind.label)
  }
  return (fixedBreaks + nonVacation + vacationAndSick).sortedWith(
    compareBy<AlarmPeriod> { it.fromEpochDay }.thenBy { it.toEpochDay }.thenBy { it.reason }
  )
}

/**
 * Типы периодов, уместные для будильника. Учебному будильнику (флаг [AlarmEntity.isStudy]) — каникулы,
 * сессия, больничный; остальным (офис 5/2, смены, вахта неделя/неделя) — рабочие + сессия (для
 * заочника). Больничный есть везде. Флаг явный, а не эвристика по форме цикла: «14 дней + понедельник»
 * неотличимо от вахты неделя/неделя.
 */
private fun periodKindsFor(alarm: AlarmEntity): List<PeriodKind> {
  return if (alarm.isStudy) {
    listOf(PeriodKind.SCHOOL_BREAK, PeriodKind.SESSION, PeriodKind.SICK)
  } else {
    listOf(PeriodKind.VACATION, PeriodKind.SICK, PeriodKind.DAYOFF, PeriodKind.UNPAID, PeriodKind.SESSION)
  }
}

/** Убрать периоды на диапазоне [from]..[to]. */
private fun clearPeriodRange(periods: List<AlarmPeriod>, from: LocalDate, to: LocalDate): List<AlarmPeriod> =
  CalendarRangeEdits.removeFromPeriods(periods = periods, fromEpochDay = from.toEpochDay(), toEpochDay = to.toEpochDay())

@Composable
private fun ShiftCalendarAndOverrides(
  draft: AlarmEntity,
  periods: List<AlarmPeriod>,
  overrides: List<AlarmOverride>,
  onPeriodsChange: (List<AlarmPeriod>) -> Unit,
  onOverridesChange: (List<AlarmOverride>) -> Unit
) {
  var showCalendar by remember { mutableStateOf(false) }
  var rangeMode by remember { mutableStateOf(false) }
  var rangeStart by remember { mutableStateOf<LocalDate?>(null) }
  // Ожидающая правки цель (диалог открыт): from..to; один день = from == to.
  var pending by remember { mutableStateOf<Pair<LocalDate, LocalDate>?>(null) }
  // Текущее расписание с применёнными правками — общее для календаря и обработчика правок.
  val schedule = AlarmTimes.shiftScheduleOf(draft, periods, overrides.mapNotNull { it.toDayOverrideOrNull() })
  TextButton(onClick = { showCalendar = !showCalendar }) {
    Text(if (showCalendar) "Скрыть: календарь и правки" else "Календарь и правки")
  }
  if (showCalendar) {
    if (schedule != null) {
      EqualChips(
        items = listOf(false, true),
        columns = 2,
        label = { if (it) "Диапазон" else "Один день" },
        selected = { rangeMode == it },
        onSelect = { v -> rangeMode = v; rangeStart = null },
      )
      Spacer(Modifier.height(4.dp))
      Text(
        when {
          !rangeMode -> "Нажми на день, чтобы подменить смену."
          rangeStart == null -> "Диапазон: нажми первый день блока."
          else -> "Начало: ${rangeStart!!.localized()}. Нажми второй день блока."
        },
        style = MaterialTheme.typography.bodySmall
      )
      Text(
        "Или зажми день и веди пальцем — выделит диапазон в этом месяце.",
        style = MaterialTheme.typography.labelSmall
      )
      Spacer(Modifier.height(4.dp))
      ShiftCalendarView(
        schedule,
        onDayClick = { day ->
          if (!rangeMode) {
            pending = day to day
          } else {
            val start = rangeStart
            if (start == null) {
              rangeStart = day
            } else {
              pending = if (day.isBefore(start)) day to start else start to day
              rangeStart = null
            }
          }
        },
        highlightDay = rangeStart,
        honorHolidays = draft.honorHolidays,
        weekStart = rememberEditorWeekStart(),
        weekPairNaming = rememberEditorWeekPairNaming(),
        isStudy = draft.isStudy,
        onRangeSelected = { from, to -> pending = from to to; rangeStart = null }
      )
    } else {
      Text("Не удалось построить график для календаря.", style = MaterialTheme.typography.bodySmall)
    }
  }

  pending?.let { (from, to) ->
    val title = if (from == to) from.localized() else "${from.localized()} — ${to.localized()}"
    // Периоды, пересекающие выбранный диапазон (для замены/снятия).
    DayOverrideDialog(
      title = title,
      periodKinds = periodKindsFor(draft),
      onPickCategory = { category ->
        // Умная отмена ночи: одиночный «Выходной» на ночь-дне снимает звонок, будящий на ЭТУ
        // ночь (он на предыдущем дне), но сохраняет исходящий звонок (см. ScheduleOverrides).
        val isSingleNightOff = from == to && category == ShiftCategory.OFF && schedule != null &&
          ShiftEngine.shiftOn(from, schedule).category == ShiftCategory.NIGHT
        if (isSingleNightOff) {
          var next = overrides
          ScheduleOverrides.cancelNight(from) { ShiftEngine.shiftOn(it, schedule!!) }.forEach { o ->
            next = next.withExactOverride(
              draft.id, o.from, o.to, o.shift.category, o.shift.wakeTime, o.shift.name
            )
          }
          onOverridesChange(next)
        } else {
          onOverridesChange(overrides.withOverrideRange(draft.id, from, to, category))
        }
        onPeriodsChange(
          CalendarRangeEdits.removeFromPeriods(
            periods = periods,
            fromEpochDay = from.toEpochDay(),
            toEpochDay = to.toEpochDay()
          )
        ) // смена перекрывает период на этих днях
        pending = null
      },
      onPickPeriod = { kind ->
        // Период (без будильника) на день/диапазон; снимаем пересекающие правки-смены.
        onOverridesChange(
          CalendarRangeEdits.removeFromOverrides(
            overrides = overrides,
            fromEpochDay = from.toEpochDay(),
            toEpochDay = to.toEpochDay()
          )
        )
        onPeriodsChange(applyPeriodRange(periods, draft.id, from, to, kind))
        pending = null
      },
      onClear = {
        onOverridesChange(
          CalendarRangeEdits.removeFromOverrides(
            overrides = overrides,
            fromEpochDay = from.toEpochDay(),
            toEpochDay = to.toEpochDay()
          )
        )

        onPeriodsChange(
          CalendarRangeEdits.removeFromPeriods(
            periods = periods,
            fromEpochDay = from.toEpochDay(),
            toEpochDay = to.toEpochDay()
          )
        )
        pending = null
      },
      onDismiss = { pending = null }
    )
  }
}

/** Русский ярлык категории для метки правки. */
private fun labelOfCategory(category: ShiftCategory): String = when (category) {
  ShiftCategory.DAY -> "День"
  ShiftCategory.NIGHT -> "Ночь"
  ShiftCategory.OFF -> "Выходной"
}

/**
 * Заменить/добавить правку на [from]..[to] сменой категории [category] (выходной = без звонка).
 * Один день = `from == to`. Время звонка — по категории ([defaultAlarmFor]). Пересекающиеся старые
 * правки снимаются, чтобы не накапливались.
 */
private fun List<AlarmOverride>.withOverrideRange(
  alarmId: Long,
  from: LocalDate,
  to: LocalDate,
  category: ShiftCategory
): List<AlarmOverride> = withExactOverride(
  alarmId, from, to, category,
  if (category == ShiftCategory.OFF) null else ShiftCycle.defaultAlarmFor(category),
  labelOfCategory(category)
)

/** Как [withOverrideRange], но с явными временем звонка [wakeTime] и подписью [name]. */
private fun List<AlarmOverride>.withExactOverride(
  alarmId: Long,
  from: LocalDate,
  to: LocalDate,
  category: ShiftCategory,
  wakeTime: LocalTime?,
  name: String
): List<AlarmOverride> {
  val ovr = AlarmOverride(
    alarmId = alarmId,
    fromEpochDay = from.toEpochDay(),
    toEpochDay = to.toEpochDay(),
    category = category.name,
    wakeMinutes = wakeTime?.let { it.hour * 60 + it.minute },
    name = name
  )
  return CalendarRangeEdits.replaceOverride(
    overrides = this,
    replacement = ovr
  )
}

/**
 * Диалог правки дня/диапазона: выбрать смену (Утро/День/Ночь/Выходной), задать период без
 * будильника (отпуск/больничный/отгул/свой счёт) или вернуть по графику. [title] — дата или
 * «дата — дата». Времена звонка смены — по категории ([defaultAlarmFor]); точную минуту позже.
 */
@Composable
private fun DayOverrideDialog(
  title: String,
  periodKinds: List<PeriodKind>,
  onPickCategory: (ShiftCategory) -> Unit,
  onPickPeriod: (PeriodKind) -> Unit,
  onClear: () -> Unit,
  onDismiss: () -> Unit
) {
  AlertDialog(
    onDismissRequest = onDismiss,
    title = { Text(title) },
    text = {
      Column(Modifier.verticalScroll(rememberScrollState())) {
        Text("Сделать сменой:", style = MaterialTheme.typography.bodyMedium)
        Spacer(Modifier.height(4.dp))
        listOf(
          ShiftCategory.DAY, ShiftCategory.NIGHT, ShiftCategory.OFF
        ).forEach { cat ->
          TextButton(
            onClick = { onPickCategory(cat) },
            modifier = Modifier.fillMaxWidth()
          ) {
            val suffix = if (cat == ShiftCategory.OFF) "" else
              " (${ShiftCycle.defaultAlarmFor(cat).format(DateTimeFormatter.ofPattern("HH:mm"))})"
            Text(labelOfCategory(cat) + suffix, modifier = Modifier.fillMaxWidth())
          }
        }
        Spacer(Modifier.height(8.dp))
        Text("Период (без будильника):", style = MaterialTheme.typography.bodyMedium)
        Spacer(Modifier.height(4.dp))
        periodKinds.forEach { kind ->
          TextButton(
            onClick = { onPickPeriod(kind) },
            modifier = Modifier.fillMaxWidth()
          ) {
            Text(kind.label, modifier = Modifier.fillMaxWidth())
          }
        }
        Spacer(Modifier.height(8.dp))
        TextButton(onClick = onClear, modifier = Modifier.fillMaxWidth()) {
          Text("Вернуть по графику", modifier = Modifier.fillMaxWidth())
        }
      }
    },
    confirmButton = {},
    dismissButton = { TextButton(onClick = onDismiss) { Text("Отмена") } }
  )
}

/**
 * Отдельный экран редактора графика смен (UI05, требование владельца 2026-10-09): цикл-редактор,
 * привязка цикла и календарь смен живут здесь, а не в общем редакторе будильника. Кнопка
 * «Назад» зафиксирована вверху и не уходит при прокрутке; аппаратный Back тоже закрывает
 * этот экран первым.
 */
@Composable
private fun ShiftEditorScreen(
  draft: AlarmEntity,
  onChange: (AlarmEntity) -> Unit,
  periods: List<AlarmPeriod>,
  onPeriodsChange: (List<AlarmPeriod>) -> Unit,
  overrides: List<AlarmOverride>,
  onOverridesChange: (List<AlarmOverride>) -> Unit,
  onBack: () -> Unit,
) {
  BackHandler { onBack() }
  Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
    Column(Modifier.fillMaxSize()) {
      Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
      ) {
        Text("График смен", style = MaterialTheme.typography.headlineSmall)
        TextButton(onClick = onBack) { Text("Назад") }
      }
      Column(
        modifier = Modifier
          .fillMaxSize()
          .verticalScroll(rememberScrollState())
          .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
      ) {
        SectionCard("График") {
          ShiftCycleEditor(draft = draft, onChange = onChange)
        }
        SectionCard("Привязка цикла к дате") {
          CycleAnchorQuestion(draft) { onChange(it) }
        }
        SectionCard("Календарь смен и правки") {
          ShiftCalendarAndOverrides(
            draft = draft,
            periods = periods,
            overrides = overrides,
            onPeriodsChange = onPeriodsChange,
            onOverridesChange = onOverridesChange
          )
        }
      }
    }
  }
}

/**
 * Производственный календарь.
 *
 * Для сменного графика календарь только глушит звонки в официальные
 * нерабочие дни. Отдельная полярность «будить по выходным» после TD03 живёт в режиме
 * [AlarmEntity.MODE_CALENDAR] (чип «По выходным и праздникам»), поэтому переключателя
 * полярности здесь нет: `polarity` — legacy-колонка (инвариант D-5).
 */
@Composable
private fun HolidaySection(
  draft: AlarmEntity,
  onChange: (AlarmEntity) -> Unit
) {
  // Способ различаем по режиму черновика: чипы способа всегда синхронизируют draft.mode.
  val isShift = draft.mode == AlarmEntity.MODE_SHIFT
  Column(
    Modifier.fillMaxWidth()
  ) {
    Row(
      verticalAlignment =
        Alignment.CenterVertically
    ) {
      Switch(
        checked = draft.honorHolidays,
        onCheckedChange = { enabled ->
          val changed = draft.copy(
            honorHolidays = enabled
          )

          onChange(
            if (isShift) {
              HolidayModePolicy.normalize(
                changed.copy(
                  mode =
                    AlarmEntity.MODE_SHIFT
                )
              )
            } else {
              changed
            }
          )
        }
      )

      Spacer(Modifier.width(8.dp))

      Column {
        Text(
          if (isShift) {
            "Не звонить в официальные выходные"
          } else {
            "Учитывать праздники"
          },
          style =
            MaterialTheme.typography.bodyMedium
        )

        Text(
          "Производственный календарь: " +
                  "праздники и переносы выходных.",
          style =
            MaterialTheme.typography.bodySmall
        )
      }
    }

    if (!draft.honorHolidays) {
      return
    }

    Spacer(Modifier.height(8.dp))

    Text(
      if (isShift) {
        "Времена остаются из графика смен. " +
                "Звонок пропускается, если день смены " +
                "официально нерабочий."
      } else {
        "Звонит по выбранному расписанию, " +
                "но глушится в праздники и выходные."
      },
      style =
        MaterialTheme.typography.bodySmall
    )
  }
}
