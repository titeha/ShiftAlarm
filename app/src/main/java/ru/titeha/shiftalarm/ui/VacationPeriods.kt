package ru.titeha.shiftalarm.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import ru.titeha.shiftalarm.data.AlarmPeriod
import ru.titeha.shiftalarm.schedule.PeriodKind
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset

/**
 * Секция периодов без будильника (отпуск/больничный/отгул) для режима смен:
 * список периодов с удалением + кнопка добавления (открывает [AddPeriodDialog]).
 */
@Composable
fun VacationSection(
  alarmId: Long,
  periods: List<AlarmPeriod>,
  periodKinds: List<PeriodKind>,
  onAdd: (AlarmPeriod) -> Unit,
  onRemove: (AlarmPeriod) -> Unit
) {
  var showAdd by remember { mutableStateOf(false) }

  Column(Modifier.fillMaxWidth()) {
    Text("Периоды без будильника:", style = MaterialTheme.typography.titleMedium)
    Spacer(Modifier.height(8.dp))

    if (periods.isEmpty()) {
      Text(
        "Периодов нет. В отпуск/больничный будильник не звонит.",
        style = MaterialTheme.typography.bodySmall
      )
    } else {
      periods.forEach { p ->
        val from = LocalDate.ofEpochDay(p.fromEpochDay)
        val to = LocalDate.ofEpochDay(p.toEpochDay)
        Row(
          modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
          verticalAlignment = Alignment.CenterVertically
        ) {
          Text(
            "${from.localized()} – ${to.localized()} · ${p.reason}",
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.weight(1f)
          )
          TextButton(onClick = { onRemove(p) }) { Text("Удалить") }
        }
      }
    }

    Spacer(Modifier.height(8.dp))
    OutlinedButton(onClick = { showAdd = true }) { Text("+ Период") }
  }

  if (showAdd) {
    AddPeriodDialog(
      alarmId = alarmId,
      periodKinds = periodKinds,
      onConfirm = { onAdd(it); showAdd = false },
      onDismiss = { showAdd = false }
    )
  }
}

/**
 * Диалог добавления периода. Два способа ввода:
 *  - «По дату» — две даты (начальная/конечная) стопкой, каждая через [DatePicker];
 *  - «На N дней» — дата начала + число дней.
 * Результат в обоих случаях — период [from]..[to] включительно.
 *
 * Собственные поля вместо Material3 DateRangePicker: его заголовок «Начальная дата/Конечная дата»
 * при крупном шрифте рисуется вертикально и скрывает сетку дней; два поля на всю ширину
 * используют место и не ломаются (проверено на устройстве при font_scale 1.25).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AddPeriodDialog(
  alarmId: Long,
  periodKinds: List<PeriodKind>,
  onConfirm: (AlarmPeriod) -> Unit,
  onDismiss: () -> Unit
) {
  var byRange by remember { mutableStateOf(true) }
  var from by remember { mutableStateOf<LocalDate?>(null) }
  var to by remember { mutableStateOf<LocalDate?>(null) }
  var days by remember { mutableStateOf("7") }
  var kind by remember { mutableStateOf(periodKinds.first()) }
  var showFromPicker by remember { mutableStateOf(false) }
  var showToPicker by remember { mutableStateOf(false) }
  var showStartPicker by remember { mutableStateOf(false) }

  // Итоговая дата конца: для режима «по дату» — to; для «на N дней» — from + (N-1).
  val computedTo: LocalDate? = if (byRange) to
  else from?.let { f -> days.toIntOrNull()?.takeIf { it >= 1 }?.let { f.plusDays((it - 1).toLong()) } }
  val valid = from != null && computedTo != null && !computedTo.isBefore(from)

  DatePickerDialog(
    onDismissRequest = onDismiss,
    properties = DialogProperties(usePlatformDefaultWidth = false),
    confirmButton = {
      TextButton(
        enabled = valid,
        onClick = {
          onConfirm(
            AlarmPeriod(
              alarmId = alarmId,
              fromEpochDay = from!!.toEpochDay(),
              toEpochDay = computedTo!!.toEpochDay(),
              reason = kind.label
            )
          )
        }
      ) { Text("Добавить") }
    },
    dismissButton = { TextButton(onClick = onDismiss) { Text("Отмена") } }
  ) {
    Column(Modifier.padding(horizontal = 24.dp, vertical = 8.dp)) {
      Text("Период без будильника", style = MaterialTheme.typography.titleLarge)
      Spacer(Modifier.height(16.dp))

      Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        FilterChip(selected = byRange, onClick = { byRange = true }, shape = PillShape, modifier = Modifier.weight(1f), label = { Text("По дату", maxLines = 1) })
        FilterChip(selected = !byRange, onClick = { byRange = false }, shape = PillShape, modifier = Modifier.weight(1f), label = { Text("На N дней", maxLines = 1) })
      }
      Spacer(Modifier.height(16.dp))

      if (byRange) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
          OutlinedButton(onClick = { showFromPicker = true }, modifier = Modifier.weight(1f)) {
            Text(
              text = from?.let { "Начальная дата\n${it.localized()}" } ?: "Начальная дата",
              maxLines = 2, softWrap = true, textAlign = TextAlign.Center,
              style = MaterialTheme.typography.bodyMedium
            )
          }
          OutlinedButton(onClick = { showToPicker = true }, modifier = Modifier.weight(1f)) {
            Text(
              text = to?.let { "Конечная дата\n${it.localized()}" } ?: "Конечная дата",
              maxLines = 2, softWrap = true, textAlign = TextAlign.Center,
              style = MaterialTheme.typography.bodyMedium
            )
          }
        }
      } else {
        OutlinedButton(onClick = { showStartPicker = true }) {
          Text(from?.let { "С ${it.localized()}" } ?: "Дата начала")
        }
        Spacer(Modifier.height(8.dp))
        OutlinedTextField(
          value = days,
          onValueChange = { v -> days = v.filter(Char::isDigit).take(3) },
          label = { Text("Дней") },
          singleLine = true,
          keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number)
        )
        if (from != null && computedTo != null) {
          Spacer(Modifier.height(4.dp))
          Text("По ${computedTo.localized()}", style = MaterialTheme.typography.bodySmall)
        }
      }

      Spacer(Modifier.height(16.dp))
      Text("Тип:", style = MaterialTheme.typography.bodyMedium)
      Spacer(Modifier.height(4.dp))
      Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        periodKinds.chunked(2).forEach { rowKinds ->
          Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            rowKinds.forEach { k ->
              FilterChip(selected = kind == k, onClick = { kind = k }, shape = PillShape, modifier = Modifier.weight(1f), label = { Text(k.label, maxLines = 1) })
            }
            if (rowKinds.size == 1) Spacer(Modifier.weight(1f))
          }
        }
      }
      Spacer(Modifier.height(8.dp))
    }
  }

  if (showFromPicker) {
    val state = rememberDatePickerState(
      initialSelectedDateMillis = from?.toEpochDay()?.times(86_400_000L)
    )
    DatePickerDialog(
      onDismissRequest = { showFromPicker = false },
      confirmButton = {
        TextButton(onClick = {
          state.selectedDateMillis?.let { from = it.utcMillisToDate() }
          showFromPicker = false
        }) { Text("OK") }
      },
      dismissButton = { TextButton(onClick = { showFromPicker = false }) { Text("Отмена") } }
    ) { DatePicker(state = state) }
  }

  if (showToPicker) {
    val state = rememberDatePickerState(
      initialSelectedDateMillis = to?.toEpochDay()?.times(86_400_000L)
    )
    DatePickerDialog(
      onDismissRequest = { showToPicker = false },
      confirmButton = {
        TextButton(onClick = {
          state.selectedDateMillis?.let { to = it.utcMillisToDate() }
          showToPicker = false
        }) { Text("OK") }
      },
      dismissButton = { TextButton(onClick = { showToPicker = false }) { Text("Отмена") } }
    ) { DatePicker(state = state) }
  }

  if (showStartPicker) {
    val state = rememberDatePickerState()
    DatePickerDialog(
      onDismissRequest = { showStartPicker = false },
      confirmButton = {
        TextButton(onClick = {
          state.selectedDateMillis?.let { from = it.utcMillisToDate() }
          showStartPicker = false
        }) { Text("OK") }
      },
      dismissButton = { TextButton(onClick = { showStartPicker = false }) { Text("Отмена") } }
    ) {
      DatePicker(state = state)
    }
  }
}

/** Material DatePicker отдаёт UTC-полночь в миллисекундах — конвертируем в дату без сдвигов. */
private fun Long.utcMillisToDate(): LocalDate =
  Instant.ofEpochMilli(this).atZone(ZoneOffset.UTC).toLocalDate()
