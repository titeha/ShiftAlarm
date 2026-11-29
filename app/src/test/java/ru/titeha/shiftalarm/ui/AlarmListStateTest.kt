package ru.titeha.shiftalarm.ui

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.titeha.shiftalarm.alarm.SkippedMarker
import ru.titeha.shiftalarm.alarm.SkippedMarkersSnapshot
import ru.titeha.shiftalarm.data.AlarmEntity
import ru.titeha.shiftalarm.data.AlarmOverride
import ru.titeha.shiftalarm.data.AlarmPeriod
import ru.titeha.shiftalarm.data.SkippedAlarmOccurrence

/**
 * A4: реактивная сборка состояния списка — CE-поток Room и снимок DE-маркеров сходятся в один
 * [AlarmListUiState] без запроса на карточку. Тест работает с настоящими Flow (без Android), поэтому
 * доказывает именно проводку объединения и порядок источников, а не только чистый расчёт.
 */
class AlarmListStateTest {

  private val alarm = AlarmEntity(id = 1L, hour = 7, minute = 0, daysMask = 0x7F)

  private fun states(
    alarms: Flow<List<AlarmEntity>> = flowOf(listOf(alarm)),
    periods: Flow<List<AlarmPeriod>> = flowOf(emptyList()),
    overrides: Flow<List<AlarmOverride>> = flowOf(emptyList()),
    ce: Flow<List<SkippedAlarmOccurrence>> = flowOf(emptyList()),
    de: Flow<SkippedMarkersSnapshot> = flowOf(SkippedMarkersSnapshot.Loaded(emptyList())),
  ): Flow<AlarmListUiState> = alarmListUiStates(alarms, periods, overrides, ce, de)

  @Test
  fun `пока снимок DE не загружен пропуски пусты и состояние Loading`() = runBlocking {
    val state = states(de = flowOf(SkippedMarkersSnapshot.Loading)).first()

    assertEquals(SkippedMarkersSnapshot.Loading, state.skippedMarkers)
    assertTrue(state.skippedMillisByAlarm.isEmpty())
    assertEquals(listOf(alarm), state.alarms)
  }

  @Test
  fun `недоступный снимок DE не подменяется пустыми пропусками как достоверными`() = runBlocking {
    val state = states(
      ce = flowOf(listOf(SkippedAlarmOccurrence(1L, 500L))),
      de = flowOf(SkippedMarkersSnapshot.Unavailable),
    ).first()

    assertEquals(SkippedMarkersSnapshot.Unavailable, state.skippedMarkers)
    assertTrue(state.skippedMillisByAlarm.isEmpty())
  }

  @Test
  fun `загруженный снимок объединяет CE и DE без дублей`() = runBlocking {
    val state = states(
      ce = flowOf(listOf(SkippedAlarmOccurrence(1L, 500L), SkippedAlarmOccurrence(2L, 900L))),
      de = flowOf(
        SkippedMarkersSnapshot.Loaded(
          listOf(SkippedMarker(1L, 500L), SkippedMarker(1L, 700L))
        )
      ),
    ).first()

    assertEquals(mapOf(1L to setOf(500L, 700L), 2L to setOf(900L)), state.skippedMillisByAlarm)
  }

  @Test
  fun `новый CE-пропуск обновляет состояние открытого списка без пересоздания`() = runBlocking {
    val ce = MutableStateFlow<List<SkippedAlarmOccurrence>>(emptyList())
    val uiStates = states(
      ce = ce,
      de = flowOf(SkippedMarkersSnapshot.Loaded(emptyList())),
    )

    val job = launch {
      withTimeout(5_000) {
        val updated = uiStates.first { it.skippedMillisByAlarm[1L] == setOf(600L) }
        assertEquals(setOf(600L), updated.skippedMillisByAlarm[1L])
      }
    }

    ce.value = listOf(SkippedAlarmOccurrence(1L, 600L))
    job.join()
  }

  @Test
  fun `новый DE-маркер из store обновляет состояние`() = runBlocking {
    val de = MutableStateFlow<SkippedMarkersSnapshot>(SkippedMarkersSnapshot.Loaded(emptyList()))
    val uiStates = states(
      ce = flowOf(emptyList()),
      de = de,
    )

    val job = launch {
      withTimeout(5_000) {
        val updated = uiStates.first { it.skippedMillisByAlarm[1L] == setOf(800L) }
        assertEquals(SkippedMarkersSnapshot.Loaded(listOf(SkippedMarker(1L, 800L))), updated.skippedMarkers)
      }
    }

    de.value = SkippedMarkersSnapshot.Loaded(listOf(SkippedMarker(1L, 800L)))
    job.join()
  }

  @Test
  fun `изменение периодов и правок обновляет состояние`() = runBlocking {
    val periods = MutableStateFlow<List<AlarmPeriod>>(emptyList())
    val overrides = MutableStateFlow<List<AlarmOverride>>(emptyList())
    val uiStates = states(periods = periods, overrides = overrides)

    val job = launch {
      withTimeout(5_000) {
        val updated = uiStates.first {
          it.periodsByAlarm.isNotEmpty() && it.overridesByAlarm.isNotEmpty()
        }
        assertEquals(1, updated.periodsByAlarm[1L]?.size)
        assertEquals(1, updated.overridesByAlarm[1L]?.size)
      }
    }

    periods.value = listOf(AlarmPeriod(alarmId = 1L, fromEpochDay = 0L, toEpochDay = 1L))
    overrides.value = listOf(
      AlarmOverride(
        alarmId = 1L,
        fromEpochDay = 2L,
        toEpochDay = 2L,
        category = "DAY",
        wakeMinutes = 7 * 60,
        name = "День"
      )
    )
    job.join()
  }
}
