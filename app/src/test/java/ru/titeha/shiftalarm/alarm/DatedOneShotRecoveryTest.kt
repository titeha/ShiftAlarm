package ru.titeha.shiftalarm.alarm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P3 (1.2.0): recovery датированного разового из device-protected плана и детект пропуска.
 *
 * Датированный имеет ровно один момент: после T в плане нет «завтра то же время», locked-rearm не
 * переставляет давно просроченную запись, а пропуск сверх грейса честно виден как missed.
 */
class DatedOneShotRecoveryTest {

  private val alarmId = 7L
  private val target = 1_800_000_000_000L

  private val plan = planEntries(
    alarmId = alarmId,
    label = "Дата",
    nextMillis = listOf(target),
    oneShot = true,
  )

  @Test
  fun `до звонка план подтверждает единственную запись`() {
    val next = nextCachedUnskipped(
      cache = plan,
      alarmId = alarmId,
      nowMillis = target - 60_000L,
      skippedMillis = emptySet(),
    )
    assertEquals(target, next?.triggerAtMillis)
    assertTrue(plan.single().oneShot)
  }

  @Test
  fun `после звонка следующего момента нет — назад на завтра не переносится`() {
    assertNull(
      nextCachedUnskipped(
        cache = plan,
        alarmId = alarmId,
        nowMillis = target + 1L,
        skippedMillis = emptySet(),
      )
    )
  }

  @Test
  fun `rearm переставляет запись до окна и не переставляет после`() {
    assertEquals(
      target,
      rearmCandidate(
        entries = plan,
        skippedMillis = emptySet(),
        nowMillis = target - 10_000L,
        graceMs = FiringPolicy.FRESHNESS_WINDOW_MS,
      )?.triggerAtMillis
    )
    assertNull(
      rearmCandidate(
        entries = plan,
        skippedMillis = emptySet(),
        nowMillis = target + FiringPolicy.FRESHNESS_WINDOW_MS + 1,
        graceMs = FiringPolicy.FRESHNESS_WINDOW_MS,
      )
    )
  }

  @Test
  fun `пропущенная запись после грейса видна как missed`() {
    val missed = missedExcludingSkipped(
      cache = plan,
      skipped = emptySet(),
      nowMillis = target + 120_000L,
      graceMs = 90_000L,
    )
    assertEquals(listOf(target), missed.map { it.triggerAtMillis })
  }

  @Test
  fun `пропущенная пользователем запись не превращается в missed`() {
    val missed = missedExcludingSkipped(
      cache = plan,
      skipped = setOf(alarmId to target),
      nowMillis = target + 120_000L,
      graceMs = 90_000L,
    )
    assertTrue(missed.isEmpty())
  }
}
