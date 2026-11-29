package ru.titeha.shiftalarm.alarm

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * A3 (R3): reconcile отвечает только за CE-зеркало. Удаление маркеров здесь не решается —
 * единственный владелец правила — [markerRetention] (A3.4 C3) и
 * [DirectBootAlarmStore.pruneSkipped] после подтверждённой записи плана.
 */
class ReconcileSkipDecisionTest {

  @Test
  fun `будущий маркер живого будильника - добавить в CE`() {
    assertEquals(
      ReconcileSkipAction.AddToCe,
      reconcileSkipDecision(
        SkippedMarker(alarmId = 1L, triggerAtMillis = 2_000L),
        alarmExists = true,
        nowMillis = 1_000L,
      ),
    )
  }

  @Test
  fun `маркер ровно на текущий миг - ещё будущий`() {
    assertEquals(
      ReconcileSkipAction.AddToCe,
      reconcileSkipDecision(
        SkippedMarker(alarmId = 1L, triggerAtMillis = 1_000L),
        alarmExists = true,
        nowMillis = 1_000L,
      ),
    )
  }

  @Test
  fun `прошедший маркер не реплицируем`() {
    assertEquals(
      ReconcileSkipAction.Skip,
      reconcileSkipDecision(
        SkippedMarker(alarmId = 1L, triggerAtMillis = 999L),
        alarmExists = true,
        nowMillis = 1_000L,
      ),
    )
  }

  @Test
  fun `маркер удалённого будильника не реплицируем и не восстанавливаем`() {
    assertEquals(
      ReconcileSkipAction.Skip,
      reconcileSkipDecision(
        SkippedMarker(alarmId = 1L, triggerAtMillis = 2_000L),
        alarmExists = false,
        nowMillis = 1_000L,
      ),
    )
  }
}
