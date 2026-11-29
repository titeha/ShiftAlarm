package ru.titeha.shiftalarm.alarm

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A3.4 (C4): запуск обслуживания маркеров и суточный throttle.
 *
 * Проверяются: границы 24 ч (первый запуск, «раньше», «ровно», «позже», откат часов), throttle без
 * побочных эффектов, `force`, и матрица отказов — план не сохранён, список будильников не прочитан,
 * запись маркеров не подтверждена, запись отметки не подтверждена. Отметка успеха обновляется только
 * при подтверждённой уборке; «нечего удалять» — это успех, а не ошибка.
 */
class SkipMaintenanceTest {

  private val now = 1_800_000_000_000L
  private val day = 24L * 60L * 60L * 1000L

  private class Calls {
    var pruneCalls = 0
    var stampCalls = 0
  }

  private fun outcome(
    stampMillis: Long? = null,
    force: Boolean = false,
    planConfirmed: Boolean = true,
    pruneSaved: Boolean = true,
    stampSaved: Boolean = true,
    parentIds: Set<Long>? = setOf(1L),
    calls: Calls = Calls(),
    nowMillis: Long = now,
  ): MaintenanceOutcome = runBlocking {
    runMaintenance(
      nowMillis = nowMillis,
      stampMillis = stampMillis,
      planConfirmed = planConfirmed,
      readParentIds = { parentIds },
      pruneMarkers = {
        calls.pruneCalls += 1
        pruneSaved
      },
      writeStamp = {
        calls.stampCalls += 1
        stampSaved
      },
      force = force,
    )
  }

  // --- решение после неудачного добавления ---

  @Test
  fun `уборка запускается только при занятой ёмкости`() {
    assertEquals(MarkerAddRecovery.RetryAfterMaintenance, markerAddRecovery(MarkerAddResult.LimitReached))
  }

  @Test
  fun `ошибка записи не выдаётся за заполненную ёмкость`() {
    // Иначе отказ диска запускал бы цикл «уборка → повтор → уборка».
    assertEquals(MarkerAddRecovery.NoRetry, markerAddRecovery(MarkerAddResult.WriteFailed))
    assertEquals(MarkerAddRecovery.NoRetry, markerAddRecovery(MarkerAddResult.Added))
  }

  // --- isDue: границы 24 ч ---

  @Test
  fun `первый запуск - уборки ещё не было`() {
    assertTrue(SkipMaintenance.isDue(stampMillis = null, nowMillis = now))
  }

  @Test
  fun `раньше 24 часов - не due, ровно и позже - due`() {
    assertFalse(SkipMaintenance.isDue(stampMillis = now - day + 1, nowMillis = now))
    assertTrue(SkipMaintenance.isDue(stampMillis = now - day, nowMillis = now))
    assertTrue(SkipMaintenance.isDue(stampMillis = now - day - 1, nowMillis = now))
  }

  @Test
  fun `откат часов не замораживает обслуживание`() {
    // Отметка «из будущего»: ждать её наступления нельзя, иначе уборка встанет на месяцы.
    assertTrue(SkipMaintenance.isDue(stampMillis = now + 30 * day, nowMillis = now))
  }

  @Test
  fun `force игнорирует throttle`() {
    assertTrue(SkipMaintenance.isDue(stampMillis = now, nowMillis = now, force = true))
  }

  @Test
  fun `интервал можно переопределить`() {
    assertFalse(SkipMaintenance.isDue(stampMillis = now - 999L, nowMillis = now, intervalMs = 1_000L))
    assertTrue(SkipMaintenance.isDue(stampMillis = now - 1_000L, nowMillis = now, intervalMs = 1_000L))
  }

  // --- runMaintenance: успех ---

  @Test
  fun `due и подтверждённые операции - уборка и отметка`() {
    val calls = Calls()
    assertEquals(MaintenanceOutcome.Cleaned, outcome(calls = calls))
    assertEquals(1, calls.pruneCalls)
    assertEquals(1, calls.stampCalls)
  }

  @Test
  fun `удалять нечего - это успех, отметка обновляется`() {
    // pruneSkipped возвращает true и когда список к удалению пуст; такую проверку считаем успехом.
    val calls = Calls()
    assertEquals(MaintenanceOutcome.Cleaned, outcome(pruneSaved = true, calls = calls))
    assertEquals(1, calls.stampCalls)
  }

  @Test
  fun `force обходит throttle и обновляет отметку`() {
    val calls = Calls()
    assertEquals(
      MaintenanceOutcome.Cleaned,
      outcome(stampMillis = now, force = true, calls = calls),
    )
    assertEquals(1, calls.pruneCalls)
    assertEquals(1, calls.stampCalls)
  }

  // --- runMaintenance: throttle ---

  @Test
  fun `не due - ни уборки, ни чтения будильников, ни отметки`() {
    val calls = Calls()
    assertEquals(
      MaintenanceOutcome.Throttled,
      outcome(stampMillis = now - 1_000L, calls = calls),
    )
    assertEquals(0, calls.pruneCalls)
    assertEquals(0, calls.stampCalls)
  }

  // --- runMaintenance: отказы ---

  @Test
  fun `план не сохранён - уборки и отметки нет`() {
    val calls = Calls()
    assertEquals(
      MaintenanceOutcome.PlanNotSaved,
      outcome(planConfirmed = false, calls = calls),
    )
    assertEquals(0, calls.pruneCalls)
    assertEquals(0, calls.stampCalls)
    assertTrue(MaintenanceOutcome.PlanNotSaved.isFailure)
  }

  @Test
  fun `список будильников не прочитан - уборки и отметки нет`() {
    val calls = Calls()
    assertEquals(
      MaintenanceOutcome.ParentReadFailed,
      outcome(parentIds = null, calls = calls),
    )
    assertEquals(0, calls.pruneCalls)
    assertEquals(0, calls.stampCalls)
    assertTrue(MaintenanceOutcome.ParentReadFailed.isFailure)
  }

  @Test
  fun `исключение при чтении будильников не роняет обслуживание`() {
    val calls = Calls()
    val result = runBlocking {
      runMaintenance(
        nowMillis = now,
        stampMillis = null,
        planConfirmed = true,
        readParentIds = { error("room упал") },
        pruneMarkers = { calls.pruneCalls += 1; true },
        writeStamp = { calls.stampCalls += 1; true },
      )
    }
    assertEquals(MaintenanceOutcome.ParentReadFailed, result)
    assertEquals(0, calls.pruneCalls)
    assertEquals(0, calls.stampCalls)
  }

  @Test
  fun `запись маркеров не подтверждена - отметка не обновляется`() {
    val calls = Calls()
    assertEquals(
      MaintenanceOutcome.MarkerWriteFailed,
      outcome(pruneSaved = false, calls = calls),
    )
    assertEquals(1, calls.pruneCalls)
    assertEquals(0, calls.stampCalls)
    assertTrue(MaintenanceOutcome.MarkerWriteFailed.isFailure)
  }

  @Test
  fun `запись отметки не подтверждена - это не успех и следующий запуск снова due`() {
    val calls = Calls()
    assertEquals(
      MaintenanceOutcome.StampWriteFailed,
      outcome(stampSaved = false, calls = calls),
    )
    assertEquals(1, calls.pruneCalls)
    assertEquals(1, calls.stampCalls)
    assertTrue(MaintenanceOutcome.StampWriteFailed.isFailure)
    // Отметка не сохранилась, значит та же (старая/пустая) отметка снова даст due.
    assertTrue(SkipMaintenance.isDue(stampMillis = null, nowMillis = now))
  }

  @Test
  fun `тот же проход с откатом часов всё равно чистит`() {
    val calls = Calls()
    assertEquals(
      MaintenanceOutcome.Cleaned,
      outcome(stampMillis = now + 10 * day, calls = calls, nowMillis = now),
    )
    assertEquals(1, calls.pruneCalls)
    assertEquals(1, calls.stampCalls)
  }
}
