package ru.titeha.shiftalarm.alarm

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.titeha.shiftalarm.data.AlarmEntity
import ru.titeha.shiftalarm.schedule.AlarmTimes
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId

/**
 * A1: стоп-условие гонки pre-ring.
 *
 * Сценарий: пользователь нажал «Выключить будильник» в плашке pre-ring → [PreRingReceiver]
 * пометил ТЕКУЩЕЕ срабатывание пропущенным (`repo.addSkipped(id, ringAt)`), но системный
 * `AlarmManager` уже успел доставить PendingIntent этого срабатывания в [AlarmReceiver] до того,
 * как [AlarmScheduler] переставил следующее срабатывание и отменил старый PendingIntent.
 *
 * Валидатор должен отклонить такое «просочившееся» срабатывание, если его время запомнено в
 * skip-store, НЕЗАВИСИМО от пересчёта [AlarmTimes.next] (который всё ещё считает это время
 * ближайшим). См. план application-audit-ui-solid.md, A1.
 */
class AlarmFireValidatorSkipTest {
  private val zoneId: ZoneId = ZoneId.of("UTC")

  // 2026-06-29 — понедельник, опора для расчёта времени (UTC).
  private val monday = LocalDate.of(2026, 6, 29)
  private fun at(h: Int, m: Int): LocalDateTime = monday.atTime(h, m)
  private fun millis(dateTime: LocalDateTime): Long = dateTime.atZone(zoneId).toInstant().toEpochMilli()

  private val everyMonday = AlarmTimes.maskOf(DayOfWeek.MONDAY)

  private fun mondayAlarm(enabled: Boolean = true) = AlarmEntity(
    id = 1L,
    enabled = enabled,
    hour = 7,
    minute = 0,
    mode = AlarmEntity.MODE_WEEKLY,
    daysMask = everyMonday
  )

  @Test
  fun `просочившееся срабатывание пропущенного дня не должно звонить`() {
    // Непосредственно перед гонкой: PreRing записал skip для текущего срабатывания 07:00.
    val skipped = setOf(millis(at(7, 0)))

    // Firing именно этого срабатывания (scheduledTriggerAtMillis = 07:00) пришёл в AlarmReceiver.
    val result = AlarmFireValidator.shouldStartRinging(
      alarm = mondayAlarm(),
      periods = emptyList(),
      overrides = emptyList(),
      scheduledTriggerAtMillis = millis(at(7, 0)),
      nowMillis = millis(at(7, 0)),
      zoneId = zoneId,
      skippedMillis = skipped
    )

    assertFalse(result)
  }

  @Test
  fun `несколько пропущенных дней - гонка по каждому отклоняется`() {
    val skipped = setOf(
      millis(at(7, 0)),
      millis(monday.plusDays(7).atTime(7, 0))
    )

    // Firing первого пропущенного дня.
    assertFalse(
      AlarmFireValidator.shouldStartRinging(
        alarm = mondayAlarm(),
        periods = emptyList(),
        overrides = emptyList(),
        scheduledTriggerAtMillis = millis(at(7, 0)),
        nowMillis = millis(at(7, 0)),
        zoneId = zoneId,
        skippedMillis = skipped
      )
    )
  }

  @Test
  fun `пропущенное время, не совпадающее со срабатыванием, не влияет на звонок`() {
    // Skip для 08:00, но firing срабатывания 07:00 — это другой, актуальный звонок.
    val skipped = setOf(millis(at(8, 0)))

    val result = AlarmFireValidator.shouldStartRinging(
      alarm = mondayAlarm(),
      periods = emptyList(),
      overrides = emptyList(),
      scheduledTriggerAtMillis = millis(at(7, 0)),
      nowMillis = millis(at(7, 0)),
      zoneId = zoneId,
      skippedMillis = skipped
    )

    assertTrue(result)
  }

  @Test
  fun `без skip обычное срабатывание звонит как раньше`() {
    val result = AlarmFireValidator.shouldStartRinging(
      alarm = mondayAlarm(),
      periods = emptyList(),
      overrides = emptyList(),
      scheduledTriggerAtMillis = millis(at(7, 0)),
      nowMillis = millis(at(7, 0)),
      zoneId = zoneId,
      skippedMillis = emptySet()
    )

    assertTrue(result)
  }

  @Test
  fun `выключенный будильник отклоняет звонок даже при пропуске`() {
    val skipped = setOf(millis(at(7, 0)))

    val result = AlarmFireValidator.shouldStartRinging(
      alarm = mondayAlarm(enabled = false),
      periods = emptyList(),
      overrides = emptyList(),
      scheduledTriggerAtMillis = millis(at(7, 0)),
      nowMillis = millis(at(7, 0)),
      zoneId = zoneId,
      skippedMillis = skipped
    )

    assertFalse(result)
  }
}
