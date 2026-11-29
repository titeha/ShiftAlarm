package ru.titeha.shiftalarm.alarm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A3.4 (C1/C2): единое правило актуальности срабатывания.
 *
 * Проверяются три вещи, на которых держится контракт:
 *  1. окно [FiringPolicy.FRESHNESS_WINDOW_MS] — граница включительна в сторону «истекло» (D3);
 *  2. [FiringPolicy.planAdmits] — членство срабатывания в актуальном DE-плане с fail-open для
 *     пустого/нечитаемого плана (D2);
 *  3. [FiringPolicy.rearmDeliveryMillis] — доставка может быть «на сейчас», но идентичность T
 *     сохраняется отдельно (C1 §3.2), иначе маркер на T не совпадёт с доставкой.
 */
class FiringPolicyTest {

  private val window = FiringPolicy.FRESHNESS_WINDOW_MS
  private val triggerAt = 1_000_000_000_000L

  private fun cached(id: Long, at: Long) =
    CachedAlarm(alarmId = id, triggerAtMillis = at, label = "L$id")

  // --- isExpired ---

  @Test
  fun `срабатывание в пределах окна не истекло`() {
    assertFalse(FiringPolicy.isExpired(triggerAt, nowMillis = triggerAt))
    assertFalse(FiringPolicy.isExpired(triggerAt, nowMillis = triggerAt + window - 1))
  }

  @Test
  fun `граница окна уже истекла`() {
    // D3: T + W == now — истекло; это же сравнение разрешает удаление маркера (C3).
    assertTrue(FiringPolicy.isExpired(triggerAt, nowMillis = triggerAt + window))
    assertTrue(FiringPolicy.isExpired(triggerAt, nowMillis = triggerAt + window + 1))
  }

  @Test
  fun `одинаковое окно применяется в обеих ветках доставки`() {
    // Явная фиксация: окно одно (30 минут), не два разных «допуска».
    assertEquals(30L * 60_000L, window)
    assertFalse(FiringPolicy.isExpired(triggerAt, nowMillis = triggerAt + 30L * 60_000L - 1))
    assertTrue(FiringPolicy.isExpired(triggerAt, nowMillis = triggerAt + 30L * 60_000L))
  }

  @Test
  fun `legacy и неизвестная идентичность не считаются истекшими`() {
    assertFalse(FiringPolicy.isExpired(AlarmFireValidator.MISSING_TRIGGER_AT_MILLIS, nowMillis = 2_000_000_000_000L))
    assertFalse(FiringPolicy.isExpired(0L, nowMillis = 2_000_000_000_000L))
  }

  @Test
  fun `окно можно переопределить для тестов и будущих решений`() {
    assertFalse(FiringPolicy.isExpired(triggerAt, nowMillis = triggerAt + 500L, windowMs = 1_000L))
    assertTrue(FiringPolicy.isExpired(triggerAt, nowMillis = triggerAt + 1_000L, windowMs = 1_000L))
  }

  // --- planAdmits ---

  @Test
  fun `пустой или нечитаемый план - fail-open`() {
    // Сбой/отсутствие device-protected кэша не должен глушить настоящий звонок.
    assertTrue(FiringPolicy.planAdmits(emptyList(), alarmId = 1L, identityMillis = triggerAt))
  }

  @Test
  fun `срабатывание есть в плане - принимаем`() {
    val plan = listOf(cached(1, triggerAt), cached(1, triggerAt + 60_000L), cached(2, triggerAt))
    assertTrue(FiringPolicy.planAdmits(plan, alarmId = 1L, identityMillis = triggerAt))
  }

  @Test
  fun `чужое время у того же будильника - срабатывание отменено`() {
    val plan = listOf(cached(1, triggerAt + 60_000L))
    assertFalse(FiringPolicy.planAdmits(plan, alarmId = 1L, identityMillis = triggerAt))
  }

  @Test
  fun `будильника нет в непустом плане - срабатывание отменено`() {
    val plan = listOf(cached(2, triggerAt))
    assertFalse(FiringPolicy.planAdmits(plan, alarmId = 1L, identityMillis = triggerAt))
  }

  @Test
  fun `сверка идёт по точной паре`() {
    val plan = listOf(cached(1, triggerAt + 1L))
    assertFalse(FiringPolicy.planAdmits(plan, alarmId = 1L, identityMillis = triggerAt))
  }

  // --- R-C2-1: recovery после отклонённой просроченной доставки ---

  @Test
  fun `после отклонённой просроченной доставки ставится следующее срабатывание`() {
    // armed сигнал уже потреблён доставкой: без перевыставления из плана повторяющийся будильник
    // замолчал бы до следующего boot/unlock/перепланирования. Просроченная запись не выбирается.
    val next = cached(1, triggerAt + 86_400_000L)
    val plan = listOf(cached(1, triggerAt), next)

    assertEquals(
      next,
      nextCachedUnskipped(
        plan,
        alarmId = 1L,
        nowMillis = triggerAt + window + 1,
        skippedMillis = emptySet(),
      ),
    )
  }

  @Test
  fun `разовый не получает повтора после отклонённой просроченной доставки`() {
    // У разового в плане ровно одна запись — перевыставлять нечего, повтор не создаётся.
    val plan = listOf(cached(1, triggerAt))
    assertNull(
      nextCachedUnskipped(
        plan,
        alarmId = 1L,
        nowMillis = triggerAt + window + 1,
        skippedMillis = emptySet(),
      )
    )
  }

  // --- rearmDeliveryMillis ---

  @Test
  fun `просроченная запись доставляется сразу, идентичность остаётся исходной`() {
    // Доставка «на сейчас», но в extra идёт T — маркер на T продолжает совпадать (C4).
    val now = triggerAt + 10 * 60_000L
    assertEquals(now, FiringPolicy.rearmDeliveryMillis(triggerAt, now))
  }

  @Test
  fun `будущая запись доставляется в своё время`() {
    val now = triggerAt - 10 * 60_000L
    assertEquals(triggerAt, FiringPolicy.rearmDeliveryMillis(triggerAt, now))
  }
}
