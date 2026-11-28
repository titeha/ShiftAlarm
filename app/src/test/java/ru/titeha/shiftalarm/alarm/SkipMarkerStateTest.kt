package ru.titeha.shiftalarm.alarm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A3 (R1/R2): подтверждённое состояние DE skip-маркеров.
 *
 * Проверяет контракт `commit=false`: неподтверждённая запись не становится «видимой» — чтение
 * возвращает последнее подтверждённое состояние; последующие read/write и «перезапуск» (новый
 * экземпляр от загруженного состояния) не видят неподтверждённый маркер. Также проверяет отказ
 * новой операции при занятом лимите без потери уже принятых маркеров.
 */
class SkipMarkerStateTest {

  private fun marker(alarmId: Long, at: Long) = SkippedMarker(alarmId, at)

  /** Диск-хранилище, которым управляет тест: хранит список и возвращает заданный результат записи. */
  private class FakeDisk(initialStored: List<SkippedMarker> = emptyList()) {
    var stored: List<SkippedMarker> = initialStored
    var persistResult: Boolean = true

    val persist: (List<SkippedMarker>) -> Boolean = { next ->
      if (persistResult) stored = next
      persistResult
    }
  }

  @Test
  fun `commit=false не делает неподтверждённый маркер видимым`() {
    val disk = FakeDisk()
    val state = SkipMarkerState(maxMarkers = 10, initial = listOf(marker(1, 100)))

    disk.persistResult = false
    val result = state.add(marker(2, 200), disk.persist)

    assertEquals(MarkerAddResult.WriteFailed, result)
    // Чтение возвращает ПРЕЖНЕЕ подтверждённое состояние, а не «проскользнувший» в память маркер.
    assertEquals(listOf(marker(1, 100)), state.read())
  }

  @Test
  fun `после commit=false последующая успешная запись идёт от подтверждённого состояния`() {
    val disk = FakeDisk()
    val state = SkipMarkerState(maxMarkers = 10, initial = listOf(marker(1, 100)))

    disk.persistResult = false
    state.add(marker(2, 200), disk.persist) // не подтверждено — 2 не появляется

    disk.persistResult = true
    val result = state.add(marker(3, 300), disk.persist)

    assertEquals(MarkerAddResult.Added, result)
    assertEquals(listOf(marker(1, 100), marker(3, 300)), state.read())
    // Диск записан ровно подтверждённым списком — без «застрявшего» неподтверждённого 2.
    assertEquals(listOf(marker(1, 100), marker(3, 300)), disk.stored)
  }

  @Test
  fun `новый экземпляр загружает подтверждённое состояние как перезапуск`() {
    val disk = FakeDisk(initialStored = listOf(marker(1, 100)))
    val first = SkipMarkerState(maxMarkers = 10, initial = disk.stored)
    disk.persistResult = false
    first.add(marker(2, 200), disk.persist)

    // «Перезапуск»: новое состояние строится от того, что реально на диске (без маркера 2).
    val second = SkipMarkerState(maxMarkers = 10, initial = disk.stored)
    assertEquals(listOf(marker(1, 100)), second.read())
  }

  @Test
  fun `повторное добавление существующего маркера идемпотентно`() {
    val disk = FakeDisk()
    val state = SkipMarkerState(maxMarkers = 10, initial = listOf(marker(1, 100)))
    assertEquals(MarkerAddResult.Added, state.add(marker(1, 100), disk.persist))
    assertEquals(listOf(marker(1, 100)), state.read())
  }

  @Test
  fun `при достижении лимита новая операция отклоняется без потери принятых`() {
    val disk = FakeDisk()
    val state = SkipMarkerState(maxMarkers = 3, initial = listOf(marker(1, 100), marker(2, 200)))
    assertEquals(MarkerAddResult.Added, state.add(marker(3, 300), disk.persist))

    // A3.4 (C4): занятый лимит отличается от ошибки записи — только он лечится уборкой.
    assertEquals(MarkerAddResult.LimitReached, state.add(marker(4, 400), disk.persist))
    assertEquals(listOf(marker(1, 100), marker(2, 200), marker(3, 300)), state.read())
  }

  @Test
  fun `remove удаляет ровно пару и подтверждается`() {
    val disk = FakeDisk()
    val state = SkipMarkerState(maxMarkers = 10, initial = listOf(marker(1, 100), marker(1, 200)))
    assertTrue(state.remove(1L, 100L, disk.persist))
    assertEquals(listOf(marker(1, 200)), state.read())
  }

  @Test
  fun `A3-4 неуспешная запись уборки оставляет подтверждённое состояние`() {
    // Вход для C3: pruneSkipped пишет сокращённый список через write; при commit=false
    // подтверждённый снимок не меняется, поэтому маркеры остаются на месте и повтор возможен.
    val confirmed = listOf(marker(1, 100), marker(2, 200))
    val disk = FakeDisk(initialStored = confirmed)
    val state = SkipMarkerState(maxMarkers = 10, initial = confirmed)

    disk.persistResult = false
    assertFalse(state.write(listOf(marker(2, 200)), disk.persist))
    assertEquals(confirmed, state.read())
    assertEquals(confirmed, disk.stored)

    // Повтор после восстановления записи проходит и уже удаляет ровно то, что решил retention.
    disk.persistResult = true
    assertTrue(state.write(listOf(marker(2, 200)), disk.persist))
    assertEquals(listOf(marker(2, 200)), state.read())
  }

  @Test
  fun `A3-4 write без изменений подтверждается`() {
    val disk = FakeDisk()
    val state = SkipMarkerState(maxMarkers = 10, initial = listOf(marker(1, 100)))
    assertTrue(state.write(listOf(marker(1, 100)), disk.persist))
    assertEquals(listOf(marker(1, 100)), state.read())
  }

  @Test
  fun `removeOlderThan удаляет прошедшие и хранит будущие`() {
    val disk = FakeDisk()
    val state = SkipMarkerState(
      maxMarkers = 10,
      initial = listOf(marker(1, 999), marker(1, 1_000), marker(2, 2_000)),
    )
    assertTrue(state.removeOlderThan(1_000L, disk.persist))
    assertEquals(listOf(marker(1, 1_000), marker(2, 2_000)), state.read())
  }
}
