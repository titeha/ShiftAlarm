package ru.titeha.shiftalarm.alarm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A3.4 (C3): retention DE skip-маркеров — единственное правило удаления.
 *
 * Проверяются четыре группы условий из контракта (`A3.4-report.md`, §4, решения D1–D9):
 *  1. граница `T + W`: удаление разрешено только когда срабатывание уже не примется (`isExpired`);
 *  2. защита пар, ещё присутствующих в DE-плане (гард D2 против ложной карточки «пропущен»);
 *  3. осиротевшие маркеры (D8) — любой давности, но только вне плана;
 *  4. согласованность CE/DE: CE-очистка не может опережать DE.
 */
class SkipRetentionTest {

  private val window = FiringPolicy.FRESHNESS_WINDOW_MS
  private val t = 1_800_000_000_000L

  private fun marker(id: Long = 1L, at: Long = t) = SkippedMarker(alarmId = id, triggerAtMillis = at)

  private fun retention(
    at: Long = t,
    now: Long,
    alarmExists: Boolean = true,
    inDePlan: Boolean = false,
  ): MarkerRetention = markerRetention(
    marker = marker(at = at),
    nowMillis = now,
    alarmExists = alarmExists,
    inDePlan = inDePlan,
  )

  // --- 1. Граница T + W ---

  @Test
  fun `опоздание в пределах окна не позволяет удалять маркер`() {
    assertEquals(MarkerRetention.KeepFuture, retention(now = t))
    assertEquals(MarkerRetention.KeepFuture, retention(now = t + window - 1))
  }

  @Test
  fun `граница T + W и всё старше разрешают удаление`() {
    // D3: то же сравнение, что в барьере приёма — на границе срабатывание уже истекло.
    assertEquals(MarkerRetention.RemoveExpired, retention(now = t + window))
    assertEquals(MarkerRetention.RemoveExpired, retention(now = t + window + 1))
  }

  @Test
  fun `будущее срабатывание всегда защищено`() {
    assertEquals(MarkerRetention.KeepFuture, retention(now = t - 60_000L))
    assertEquals(MarkerRetention.KeepFuture, retention(now = t - window * 10))
  }

  @Test
  fun `окно можно переопределить`() {
    val m = marker()
    assertEquals(
      MarkerRetention.KeepFuture,
      markerRetention(m, t + 999L, alarmExists = true, inDePlan = false, windowMs = 1_000L),
    )
    assertEquals(
      MarkerRetention.RemoveExpired,
      markerRetention(m, t + 1_000L, alarmExists = true, inDePlan = false, windowMs = 1_000L),
    )
  }

  // --- 2. Пары, ещё присутствующие в DE-плане ---

  @Test
  fun `пара в DE-плане защищает маркер любого возраста`() {
    // Истёкший маркер удерживается как гард детектора пропусков (D2), будущий — как защита.
    assertEquals(MarkerRetention.KeepPlanGuard, retention(now = t + window, inDePlan = true))
    assertEquals(MarkerRetention.KeepPlanGuard, retention(now = t + window * 100, inDePlan = true))
    assertEquals(MarkerRetention.KeepFuture, retention(now = t - 60_000L, inDePlan = true))
  }

  @Test
  fun `осиротевший маркер, чья пара ещё в плане, не удаляется`() {
    // Правило 59694e9: locked reboot мог бы перевыставить эту пару.
    assertEquals(MarkerRetention.KeepPlanGuard, retention(now = t + window, alarmExists = false, inDePlan = true))
    assertEquals(MarkerRetention.KeepFuture, retention(now = t - 60_000L, alarmExists = false, inDePlan = true))
  }

  @Test
  fun `защита плана сверяется по точной паре`() {
    val plan = setOf(1L to (t + 1L))
    val markers = listOf(marker(at = t))
    // План содержит запись того же будильника на другое время — это не защита для T.
    assertEquals(markers, markersToRemove(markers, plan, existingAlarmIds = setOf(1L), nowMillis = t + window))
  }

  // --- 3. Осиротевшие маркеры (D8) ---

  @Test
  fun `осиротевший маркер вне плана удаляется любой давности`() {
    assertEquals(MarkerRetention.RemoveOrphan, retention(now = t + window, alarmExists = false))
    assertEquals(MarkerRetention.RemoveOrphan, retention(now = t - 60_000L, alarmExists = false))
  }

  @Test
  fun `маркер живого будильника вне плана и до истечения окна остаётся`() {
    assertEquals(MarkerRetention.KeepFuture, retention(now = t, alarmExists = true))
  }

  // --- маркеры к удалению (вход для pruneSkipped) ---

  @Test
  fun `удаляются только истёкшие и осиротевшие вне плана`() {
    val expired = marker(1L, t)
    val future = marker(2L, t + 3_600_000L)
    val inPlan = marker(3L, t)
    val orphan = marker(4L, t + 3_600_000L)
    val markers = listOf(expired, future, inPlan, orphan)

    val removed = markersToRemove(
      markers = markers,
      planPairs = setOf(3L to t),
      existingAlarmIds = setOf(1L, 2L, 3L),
      nowMillis = t + window,
    )

    assertEquals(listOf(expired, orphan), removed)
  }

  @Test
  fun `без истёкших маркеров удалять нечего`() {
    assertTrue(
      markersToRemove(
        markers = listOf(marker(1L, t + 3_600_000L)),
        planPairs = emptySet(),
        existingAlarmIds = setOf(1L),
        nowMillis = t,
      ).isEmpty()
    )
  }

  // --- 4. Согласованность CE/DE ---

  @Test
  fun `CE-очистка не опережает DE-retention`() {
    val now = t + window * 5
    val cutoff = ceCleanupCutoff(now)

    // Всё, что DE ещё держит (T + W > now), CE тоже не должно удалять.
    for (delta in listOf(1L, 60_000L, window)) {
      val pairAt = now - window + delta // T + W > now
      assertTrue("маркер $pairAt должен выжить в CE", pairAt >= cutoff)
      assertEquals(MarkerRetention.KeepFuture, retention(at = pairAt, now = now))
    }
    // И наоборот: если DE уже разрешает удаление, CE не обязано держать дольше (расхождение
    // допустимо только в сторону защиты — ровно на границе).
    val boundary = now - window
    assertEquals(0L, boundary - cutoff)
    assertEquals(MarkerRetention.RemoveExpired, retention(at = boundary, now = now))
    assertTrue("CE может отстать на один миг", boundary < cutoff + 1)
  }
}
