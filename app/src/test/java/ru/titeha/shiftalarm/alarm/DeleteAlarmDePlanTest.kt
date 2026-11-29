package ru.titeha.shiftalarm.alarm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * D5.3: удаление будильника не должно оставлять его запись в DE recovery-плане.
 *
 * Проверяется чистый порядок удаления ([deleteAlarmOutcome]) и трансформации DE-плана
 * ([withoutBase] / [rearmCandidate]): после снятия записи locked re-arm нечего восстанавливать,
 * а записи остальных будильников сохраняются; повтор идемпотентен.
 *
 * Android-часть (`AlarmManager.cancel`, `DirectBootAlarmStore.removeAll`) этими тестами не
 * покрывается — она проверяется код-ревью; device-проверка в этом шаге не выполнялась.
 */
class DeleteAlarmDePlanTest {

  private val ringAt = 1_000_000L
  private val dayMillis = 24 * 60 * 60_000L
  private val graceMs = 30 * 60_000L

  private fun entry(id: Long, at: Long, oneShot: Boolean = false) =
    CachedAlarm(alarmId = id, triggerAtMillis = at, label = "alarm$id", oneShot = oneShot)

  /** План: удаляемый id=2 с двумя записями, соседние id=1 и id=3. */
  private fun plan() = listOf(
    entry(1, ringAt),
    entry(2, ringAt),
    entry(2, ringAt + dayMillis),
    entry(3, ringAt + dayMillis, oneShot = true),
  )

  @Test
  fun `удаление снимает DE-запись, затем системные сигналы`() {
    val calls = mutableListOf<String>()

    val outcome = deleteAlarmOutcome(
      removeFromDePlan = { calls += "de"; true },
      cancelSignals = { calls += "cancel" },
    )

    assertEquals(DeleteAlarmOutcome.Released, outcome)
    assertEquals(listOf("de", "cancel"), calls)
  }

  @Test
  fun `отказ DE-записи оставляет сигналы и не выдаёт удаление за успех`() {
    val calls = mutableListOf<String>()

    val outcome = deleteAlarmOutcome(
      removeFromDePlan = { calls += "de"; false },
      cancelSignals = { calls += "cancel" },
    )

    assertEquals(DeleteAlarmOutcome.DePlanRejected, outcome)
    // Сигналы не сняты: будильник остаётся рабочим, повторная попытка возможна.
    assertEquals(listOf("de"), calls)
  }

  @Test
  fun `из DE-плана уходит только удаляемый id`() {
    val released = withoutBase(plan(), alarmId = 2L)

    assertEquals(listOf(1L, 3L), released.map { it.alarmId }.distinct())
    assertTrue(released.none { it.alarmId == 2L })
    assertEquals(listOf(entry(1, ringAt), entry(3, ringAt + dayMillis, oneShot = true)), released)
  }

  @Test
  fun `после снятия locked re-arm не восстанавливает удалённый звонок`() {
    val released = withoutBase(plan(), alarmId = 2L)

    assertNull(
      rearmCandidate(
        entries = released.filter { it.alarmId == 2L },
        skippedMillis = emptySet(),
        nowMillis = ringAt - 10 * 60_000L,
        graceMs = graceMs,
      )
    )
    // Сосед при этом по-прежнему перевыставляется — удаление не задевает чужие записи.
    assertEquals(
      entry(1, ringAt),
      rearmCandidate(
        entries = released.filter { it.alarmId == 1L },
        skippedMillis = emptySet(),
        nowMillis = ringAt - 10 * 60_000L,
        graceMs = graceMs,
      )
    )
  }

  @Test
  fun `повторное удаление идемпотентно`() {
    val once = withoutBase(plan(), alarmId = 2L)
    val twice = withoutBase(once, alarmId = 2L)

    assertEquals(once, twice)
    assertEquals(plan(), withoutBase(plan(), alarmId = 99L))
  }
}
