package ru.titeha.shiftalarm.alarm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A3: чистые трансформации списка DE skip-маркеров. RMW-логика [DirectBootAlarmStore] вынесена в
 * чистые функции, чтобы идемпотентность, точечное удаление, bounded storage и правило очистки
 * проверялись без SharedPreferences (Robolectric в проекте нет).
 */
class SkipPolicyTest {

  private fun marker(alarmId: Long, at: Long) = SkippedMarker(alarmId, at)

  @Test
  fun `withSkipped идемпотентна для одной пары`() {
    val base = listOf(marker(1, 100), marker(2, 200))
    assertEquals(base + marker(3, 300), withSkipped(base, marker(3, 300)))
    assertEquals(base, withSkipped(base, marker(1, 100)))
    assertEquals(base, withSkipped(base, marker(2, 200)))
  }

  @Test
  fun `withSkipped различает пары по alarmId и triggerAtMillis`() {
    val base = listOf(marker(1, 100))
    // То же время, другой будильник — другая пара.
    assertEquals(listOf(marker(1, 100), marker(2, 100)), withSkipped(base, marker(2, 100)))
    // Тот же будильник, другое время — другая пара.
    assertEquals(listOf(marker(1, 100), marker(1, 200)), withSkipped(base, marker(1, 200)))
  }

  @Test
  fun `withoutSkipped удаляет ровно одну пару`() {
    val base = listOf(marker(1, 100), marker(1, 200), marker(2, 100))
    assertEquals(
      listOf(marker(1, 200), marker(2, 100)),
      withoutSkipped(base, alarmId = 1L, triggerAtMillis = 100L),
    )
    // Отсутствующая пара не меняет список (идемпотентно).
    assertEquals(base, withoutSkipped(base, alarmId = 9L, triggerAtMillis = 100L))
  }

  @Test
  fun `withoutSkippedOlderThan удаляет только строго более ранние`() {
    val base = listOf(marker(1, 999), marker(1, 1_000), marker(2, 2_000))
    // Граница: строго меньше cutoff (включительно не удаляется).
    assertEquals(
      listOf(marker(1, 1_000), marker(2, 2_000)),
      withoutSkippedOlderThan(base, cutoffMillis = 1_000L),
    )
  }

  @Test
  fun `boundedSkipped хранит последние max маркеров`() {
    val base = (1L..5L).map { marker(it, it * 100) }
    assertEquals(base.takeLast(3), boundedSkipped(base, max = 3))
    assertEquals(base, boundedSkipped(base, max = 10))
    assertEquals(emptyList<SkippedMarker>(), boundedSkipped(base, max = 0))
  }

  @Test
  fun `skippedPairs возвращает точные пары`() {
    val markers = listOf(marker(1, 100), marker(2, 200))
    val pairs = skippedPairs(markers)
    assertEquals(setOf(1L to 100L, 2L to 200L), pairs)
    assertTrue((1L to 100L) in pairs)
    assertTrue((1L to 200L) !in pairs)
  }
}
