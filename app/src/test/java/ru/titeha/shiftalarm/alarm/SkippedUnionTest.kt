package ru.titeha.shiftalarm.alarm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.titeha.shiftalarm.data.SkippedAlarmOccurrence

/**
 * A4: объединение CE+DE пропусков — общий владелец для планировщика и превью списка.
 * Проверяется точная идентичность пары `(alarmId, triggerAtMillis)`: один и тот же момент
 * у разных будильников не смешивается, а повтор CE+DE не дублируется.
 */
class SkippedUnionTest {

  private fun ce(alarmId: Long, at: Long) = SkippedAlarmOccurrence(alarmId, at)

  private fun de(alarmId: Long, at: Long) = SkippedMarker(alarmId, at)

  @Test
  fun `только CE marker попадает в union своего будильника`() {
    val millis = SkippedUnion.millis(
      ceMillis = listOf(100L, 200L),
      deMarkers = emptyList(),
      alarmId = 1L,
    )
    assertEquals(setOf(100L, 200L), millis)
  }

  @Test
  fun `только DE marker попадает в union без CE-зеркала`() {
    val millis = SkippedUnion.millis(
      ceMillis = emptyList(),
      deMarkers = listOf(de(1L, 300L)),
      alarmId = 1L,
    )
    assertEquals(setOf(300L), millis)
  }

  @Test
  fun `CE и DE с одинаковой парой не дублируются`() {
    val millis = SkippedUnion.millis(
      ceMillis = listOf(300L),
      deMarkers = listOf(de(1L, 300L)),
      alarmId = 1L,
    )
    assertEquals(setOf(300L), millis)
  }

  @Test
  fun `маркер другого будильника не влияет`() {
    val millis = SkippedUnion.millis(
      ceMillis = listOf(100L),
      deMarkers = listOf(de(2L, 300L)),
      alarmId = 1L,
    )
    assertEquals(setOf(100L), millis)
  }

  @Test
  fun `byAlarm разносит пары по будильникам и не смешивает одинаковое время`() {
    val byAlarm = SkippedUnion.byAlarm(
      ce = listOf(ce(1L, 500L)),
      de = listOf(de(1L, 500L), de(2L, 500L), de(2L, 700L)),
    )

    assertEquals(mapOf(1L to setOf(500L), 2L to setOf(500L, 700L)), byAlarm)
  }

  @Test
  fun `byAlarm без пропусков пуст`() {
    assertTrue(SkippedUnion.byAlarm(emptyList(), emptyList()).isEmpty())
  }
}
