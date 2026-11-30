package ru.titeha.shiftalarm.alarm

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.titeha.shiftalarm.data.AlarmEntity
import ru.titeha.shiftalarm.schedule.AlarmInstant
import ru.titeha.shiftalarm.schedule.AlarmTimes
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset

/**
 * P3 (1.2.0): идентичность срабатывания датированного будильника.
 *
 * Проверка идёт по абсолютному моменту, а не по разнице LocalDateTime: при DST-пробеле
 * локальное 02:30 превращается в 03:30, и локальное сравнение ложно отклонило бы звонок.
 * Поздняя доставка сверх общего окна актуальности не звонит (D2/P4).
 */
class DatedOneShotValidatorTest {

  private val ny = ZoneId.of("America/New_York")

  private fun dated(
    date: LocalDate,
    hour: Int,
    minute: Int,
  ) = AlarmEntity(
    enabled = true,
    hour = hour,
    minute = minute,
    mode = AlarmEntity.MODE_WEEKLY,
    daysMask = 0,
    targetEpochDay = date.toEpochDay(),
  )

  private fun ringing(
    alarm: AlarmEntity,
    scheduledAt: LocalDateTime,
    now: LocalDateTime,
    zone: ZoneId,
  ): Boolean = AlarmFireValidator.shouldStartRinging(
    alarm = alarm,
    periods = emptyList(),
    overrides = emptyList(),
    scheduledTriggerAtMillis = AlarmInstant.epochMilli(scheduledAt, zone),
    nowMillis = AlarmInstant.epochMilli(now, zone),
    zoneId = zone,
  )

  @Test
  fun `совпавшее выбранное время звонит`() {
    val day = LocalDate.of(2026, 6, 25)
    val alarm = dated(day, 7, 0)

    assertTrue(ringing(alarm, day.atTime(7, 0), day.atTime(7, 0), ZoneId.of("Europe/Moscow")))
  }

  @Test
  fun `чужое время и другая дата отклоняются`() {
    val day = LocalDate.of(2026, 6, 25)
    val alarm = dated(day, 7, 0)
    val zone = ZoneId.of("Europe/Moscow")

    assertFalse(ringing(alarm, day.atTime(8, 0), day.atTime(8, 0), zone))
    assertFalse(ringing(alarm, day.plusDays(1).atTime(7, 0), day.plusDays(1).atTime(7, 0), zone))
  }

  @Test
  fun `поздняя доставка в пределах окна звонит, сверх окна — нет`() {
    val day = LocalDate.of(2026, 6, 25)
    val alarm = dated(day, 7, 0)
    val zone = ZoneId.of("Europe/Moscow")
    val trigger = day.atTime(7, 0)

    assertTrue(
      ringing(alarm, trigger, trigger.plusMinutes(5), zone)
    )
    assertFalse(
      ringing(
        alarm,
        trigger,
        trigger.plusMinutes(FiringPolicy.FRESHNESS_WINDOW_MS / 60_000),
        zone,
      )
    )
  }

  @Test
  fun `DST пробел — срабатывание по абсолютному моменту`() {
    // 2026-03-08 02:30 не существует; момент = 03:30 EDT.
    val day = LocalDate.of(2026, 3, 8)
    val alarm = dated(day, 2, 30)
    val trigger = day.atTime(2, 30)

    val resolved = AlarmInstant.of(trigger, ny).atZone(ny)
    assertTrue(ringing(alarm, trigger, resolved.toLocalDateTime(), ny))
  }

  @Test
  fun `DST наложение — звонит только первое вхождение`() {
    val day = LocalDate.of(2026, 11, 1)
    val alarm = dated(day, 1, 30)
    val local = day.atTime(1, 30)
    val first = local.atZone(ny).withEarlierOffsetAtOverlap()
    val later = local.atZone(ny).withLaterOffsetAtOverlap()

    assertEqualsOffset(ZoneOffset.ofHours(-4), first.offset)
    assertTrue(ringing(alarm, local, first.toLocalDateTime(), ny))
    // Второе вхождение — другой абсолютный момент, identity не совпадает.
    val laterMillis = later.toInstant().toEpochMilli()
    assertFalse(
      AlarmFireValidator.shouldStartRinging(
        alarm = alarm,
        periods = emptyList(),
        overrides = emptyList(),
        scheduledTriggerAtMillis = laterMillis,
        nowMillis = laterMillis,
        zoneId = ny,
      )
    )
  }

  @Test
  fun `смена пояса пересчитывает абсолютный момент`() {
    val day = LocalDate.of(2026, 6, 25)
    val alarm = dated(day, 7, 0)
    val moscow = ZoneId.of("Europe/Moscow")
    val berlin = ZoneId.of("Europe/Berlin")

    // LocalDateTime в валидаторе строится из переданного момента в его зоне: 07:00 Берлина — не 07:00 Москвы.
    val moscowTrigger = AlarmInstant.epochMilli(day.atTime(7, 0), moscow)
    assertTrue(
      AlarmFireValidator.shouldStartRinging(
        alarm = alarm,
        periods = emptyList(),
        overrides = emptyList(),
        scheduledTriggerAtMillis = moscowTrigger,
        nowMillis = moscowTrigger,
        zoneId = moscow,
      )
    )
    assertFalse(
      AlarmFireValidator.shouldStartRinging(
        alarm = alarm,
        periods = emptyList(),
        overrides = emptyList(),
        scheduledTriggerAtMillis = moscowTrigger,
        nowMillis = moscowTrigger,
        zoneId = berlin,
      )
    )
  }

  @Test
  fun `isOneShot и isDated согласованы`() {
    val alarm = dated(LocalDate.of(2026, 6, 25), 7, 0)
    assertTrue(AlarmTimes.isDated(alarm))
    assertTrue(AlarmTimes.isOneShot(alarm))
  }

  private fun assertEqualsOffset(expected: ZoneOffset, actual: ZoneOffset) {
    org.junit.Assert.assertEquals(expected, actual)
  }
}
