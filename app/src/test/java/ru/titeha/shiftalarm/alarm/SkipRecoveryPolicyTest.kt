package ru.titeha.shiftalarm.alarm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * A3: чистые политики recovery-путей по DE skip-маркерам.
 *
 * Покрывают: выбор следующего срабатывания после skip (locked/unlocked next), re-arm из кэша,
 * исключение skip-маркеров из DE-плана и фильтрацию ложных missed (D2).
 */
class SkipRecoveryPolicyTest {

  private fun cached(id: Long, at: Long, oneShot: Boolean = false) =
    CachedAlarm(alarmId = id, triggerAtMillis = at, label = "L$id", oneShot = oneShot)

  private fun marker(id: Long, at: Long) = SkippedMarker(id, at)

  // --- nextCachedUnskipped ---

  @Test
  fun `nextCachedUnskipped пропускает помеченное срабатывание и берёт следующее`() {
    val cache = listOf(cached(1, 1000), cached(1, 2000), cached(1, 3000))
    val next = nextCachedUnskipped(cache, alarmId = 1L, nowMillis = 900, skippedMillis = setOf(1000L))
    assertEquals(2000L, next?.triggerAtMillis)
  }

  @Test
  fun `nextCachedUnskipped без будущих непропущенных записей - null`() {
    val cache = listOf(cached(1, 1000), cached(1, 2000))
    assertNull(
      nextCachedUnskipped(cache, alarmId = 1L, nowMillis = 900, skippedMillis = setOf(1000L, 2000L)),
    )
    assertNull(nextCachedUnskipped(cache, alarmId = 1L, nowMillis = 2500, skippedMillis = emptySet()))
  }

  @Test
  fun `nextCachedUnskipped не трогает чужие будильники и прошлое`() {
    val cache = listOf(cached(1, 1000), cached(2, 1500))
    assertEquals(
      1500L,
      nextCachedUnskipped(cache, alarmId = 2L, nowMillis = 900, skippedMillis = setOf(1000L))
        ?.triggerAtMillis,
    )
  }

  // --- rearmCandidate ---

  @Test
  fun `rearmCandidate выбирает ближайшую допустимую запись без skipped`() {
    val entries = listOf(cached(1, 1000), cached(1, 2000))
    val candidate = rearmCandidate(entries, skippedMillis = setOf(1000L), nowMillis = 900, graceMs = 90_000L)
    assertEquals(2000L, candidate?.triggerAtMillis)
  }

  @Test
  fun `rearmCandidate отбрасывает просроченные сверх грейса`() {
    val entries = listOf(cached(1, 1000), cached(1, 2000))
    // now - grace = 1500: 1000 просрочено сверх грейса, 2000 — ещё допустима.
    val candidate = rearmCandidate(entries, skippedMillis = emptySet(), nowMillis = 91_500L, graceMs = 90_000L)
    assertEquals(2000L, candidate?.triggerAtMillis)
  }

  @Test
  fun `rearmCandidate без допустимых записей - null`() {
    val entries = listOf(cached(1, 1000))
    assertNull(rearmCandidate(entries, skippedMillis = emptySet(), nowMillis = 100_000L, graceMs = 90_000L))
    assertNull(rearmCandidate(entries, skippedMillis = setOf(1000L), nowMillis = 900, graceMs = 90_000L))
  }

  // --- excludingSkipped ---

  @Test
  fun `excludingSkipped убирает только помеченные пары`() {
    val cache = listOf(cached(1, 1000), cached(1, 2000), cached(2, 1000))
    val skipped = skippedPairs(listOf(marker(1, 1000)))
    assertEquals(
      listOf(cached(1, 2000), cached(2, 1000)),
      excludingSkipped(cache, skipped),
    )
  }

  @Test
  fun `excludingSkipped с пустыми маркерами не меняет план`() {
    val cache = listOf(cached(1, 1000))
    assertEquals(cache, excludingSkipped(cache, emptySet()))
  }

  // --- missedExcludingSkipped (D2) ---

  @Test
  fun `missedExcludingSkipped не выдаёт пользовательский skip за missed`() {
    val now = 1_000_000L
    val grace = 90_000L
    val cache = listOf(cached(1, now - grace - 1), cached(2, now - grace - 1))
    val skipped = skippedPairs(listOf(marker(1, now - grace - 1)))
    assertEquals(
      listOf(cached(2, now - grace - 1)),
      missedExcludingSkipped(cache, skipped, now, grace),
    )
  }

  @Test
  fun `missedExcludingSkipped сохраняет свежие и будущие записи`() {
    val now = 1_000_000L
    val grace = 90_000L
    val cache = listOf(cached(1, now - grace + 1), cached(2, now + 60_000))
    assertEquals(
      emptyList<CachedAlarm>(),
      missedExcludingSkipped(cache, emptySet(), now, grace),
    )
  }
}
