package ru.titeha.shiftalarm.alarm

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * A3 (R3): решение reconcile'а для одного DE skip-маркера. Удалённый будильник не должен ломать
 * пересборку recovery-плана (FK violation на child без parent) и не должен воскрешаться.
 * A3.3 (Q4): маркер не удаляется, пока его пара ещё есть в DE-плане — иначе locked reboot
 * перевыставил бы снятое срабатывание.
 * A3.3 (приёмка): сиротство проверяется раньше «прошедшего» — иначе прошедший orphan-маркер вне
 * плана не удалялся никогда и расходовал лимит маркеров.
 */
class ReconcileSkipDecisionTest {

  @Test
  fun `будущий маркер живого будильника - добавить в CE`() {
    val marker = SkippedMarker(alarmId = 1L, triggerAtMillis = 2_000L)
    assertEquals(
      ReconcileSkipAction.AddToCe,
      reconcileSkipDecision(marker, alarmExists = true, nowMillis = 1_000L, inDePlan = true),
    )
  }

  @Test
  fun `прошедший маркер - не реплицируем и не удаляем`() {
    val marker = SkippedMarker(alarmId = 1L, triggerAtMillis = 999L)
    assertEquals(
      ReconcileSkipAction.Skip,
      reconcileSkipDecision(marker, alarmExists = true, nowMillis = 1_000L, inDePlan = false),
    )
  }

  @Test
  fun `будущий маркер удалённого будильника вне DE-плана - удалить осиротевший маркер`() {
    val marker = SkippedMarker(alarmId = 1L, triggerAtMillis = 2_000L)
    assertEquals(
      ReconcileSkipAction.RemoveDeOrphan,
      reconcileSkipDecision(marker, alarmExists = false, nowMillis = 1_000L, inDePlan = false),
    )
  }

  @Test
  fun `будущий маркер удалённого будильника, чей T ещё в DE-плане - хранить до пересборки плана`() {
    val marker = SkippedMarker(alarmId = 1L, triggerAtMillis = 2_000L)
    // План ещё содержит T: удаление маркера сейчас открыло бы locked-звонок после ребута.
    assertEquals(
      ReconcileSkipAction.Skip,
      reconcileSkipDecision(marker, alarmExists = false, nowMillis = 1_000L, inDePlan = true),
    )
  }

  @Test
  fun `прошедший orphan-маркер вне DE-плана удаляется - регрессия порядка условий`() {
    // До правки порядка первая ветка («triggerAtMillis < now») возвращала Skip, и маркер
    // удалённого будильника с прошедшим T и отсутствующей записью в плане оставался навсегда:
    // защищать нечего (Room-путь не звонит, перевыставить пару нечем), а лимит 200 расходуется.
    assertEquals(
      ReconcileSkipAction.RemoveDeOrphan,
      reconcileSkipDecision(
        SkippedMarker(alarmId = 1L, triggerAtMillis = 999L),
        alarmExists = false,
        nowMillis = 1_000L,
        inDePlan = false,
      ),
    )
  }

  @Test
  fun `прошедший маркер удалённого будильника, чей T ещё в DE-плане - хранится`() {
    val marker = SkippedMarker(alarmId = 1L, triggerAtMillis = 999L)
    // Плану ещё можно восстановить T при locked reboot — маркер пока остаётся защитой.
    assertEquals(
      ReconcileSkipAction.Skip,
      reconcileSkipDecision(marker, alarmExists = false, nowMillis = 1_000L, inDePlan = true),
    )
  }
}
