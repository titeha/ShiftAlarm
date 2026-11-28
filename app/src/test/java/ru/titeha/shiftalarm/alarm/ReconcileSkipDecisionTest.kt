package ru.titeha.shiftalarm.alarm

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * A3 (R3): решение reconcile'а для одного DE skip-маркера. Удалённый будильник не должен ломать
 * пересборку recovery-плана (FK violation на child без parent) и не должен воскрешаться.
 */
class ReconcileSkipDecisionTest {

  @Test
  fun `будущий маркер живого будильника - добавить в CE`() {
    val marker = SkippedMarker(alarmId = 1L, triggerAtMillis = 2_000L)
    assertEquals(
      ReconcileSkipAction.AddToCe,
      reconcileSkipDecision(marker, alarmExists = true, nowMillis = 1_000L),
    )
  }

  @Test
  fun `прошедший маркер - не реплицируем и не удаляем`() {
    val marker = SkippedMarker(alarmId = 1L, triggerAtMillis = 999L)
    assertEquals(
      ReconcileSkipAction.Skip,
      reconcileSkipDecision(marker, alarmExists = true, nowMillis = 1_000L),
    )
  }

  @Test
  fun `будущий маркер удалённого будильника - удалить осиротевший DE маркер`() {
    val marker = SkippedMarker(alarmId = 1L, triggerAtMillis = 2_000L)
    assertEquals(
      ReconcileSkipAction.RemoveDeOrphan,
      reconcileSkipDecision(marker, alarmExists = false, nowMillis = 1_000L),
    )
  }

  @Test
  fun `прошедший маркер удалённого будильника - тоже не воскрешаем`() {
    val marker = SkippedMarker(alarmId = 1L, triggerAtMillis = 999L)
    // Прошедший обрабатывается раньше удаления: его не реплицируем (защищает сам DE).
    assertEquals(
      ReconcileSkipAction.Skip,
      reconcileSkipDecision(marker, alarmExists = false, nowMillis = 1_000L),
    )
  }
}
