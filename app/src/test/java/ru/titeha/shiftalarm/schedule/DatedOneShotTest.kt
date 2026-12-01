package ru.titeha.shiftalarm.schedule

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.titeha.shiftalarm.data.AlarmEntity
import ru.titeha.shiftalarm.data.AlarmPeriod
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset

/**
 * P3 (1.2.0): датированный разовый будильник — единственный момент, без автопереноса, с D1/D5.
 *
 * Датированный подтип: weekly + daysMask=0 + targetEpochDay. Legacy-разовый (без даты) обязан
 * сохранить прежнее поведение: ближайшее время сегодня/завтра.
 */
class DatedOneShotTest {

  private val zone: ZoneId = ZoneId.of("Europe/Moscow")
  private val day = LocalDate.of(2026, 6, 25)

  private fun dated(
    date: LocalDate = day,
    hour: Int = 7,
    minute: Int = 0,
    deleteAfterFiring: Boolean = false,
  ) = AlarmEntity(
    hour = hour,
    minute = minute,
    mode = AlarmEntity.MODE_WEEKLY,
    daysMask = 0,
    deleteAfterFiring = deleteAfterFiring,
    targetEpochDay = date.toEpochDay(),
  )

  private fun legacy(hour: Int = 7, minute: Int = 0) = AlarmEntity(
    hour = hour,
    minute = minute,
    mode = AlarmEntity.MODE_WEEKLY,
    daysMask = 0,
  )

  @Test
  fun `будущая дата дает ровно выбранный момент`() {
    val alarm = dated()
    val from = day.minusDays(2).atTime(12, 0)

    assertEquals(day.atTime(7, 0), AlarmTimes.next(alarm, emptyList(), emptyList(), from, zone = zone))
    assertTrue(AlarmTimes.isDated(alarm))
    assertTrue(AlarmTimes.isOneShot(alarm))
  }

  @Test
  fun `прошедшая дата не переносится на завтра и не планируется`() {
    val alarm = dated()
    assertNull(AlarmTimes.next(alarm, emptyList(), emptyList(), day.atTime(7, 1), zone = zone))
    assertNull(AlarmTimes.next(alarm, emptyList(), emptyList(), day.plusDays(1).atTime(0, 0), zone = zone))
  }

  @Test
  fun `сегодняшнее будущее время звонит, прошедшее — нет`() {
    val alarm = dated()
    assertEquals(day.atTime(7, 0), AlarmTimes.next(alarm, emptyList(), emptyList(), day.atTime(6, 59), zone = zone))
    assertNull(AlarmTimes.next(alarm, emptyList(), emptyList(), day.atTime(7, 0), zone = zone))
  }

  @Test
  fun `после выбранного момента второго срабатывания нет`() {
    val alarm = dated()
    val first = AlarmTimes.next(alarm, emptyList(), emptyList(), day.minusDays(1).atTime(0, 0), zone = zone)
    assertEquals(day.atTime(7, 0), first)
    assertNull(AlarmTimes.next(alarm, emptyList(), emptyList(), first!!, zone = zone))
  }

  @Test
  fun `пропущенная дата не даёт следующего срабатывания`() {
    val alarm = dated()
    val targetMillis = AlarmInstant.epochMilli(day.atTime(7, 0))

    assertNull(
      AlarmTimes.nextUnskipped(
        alarm = alarm,
        periods = emptyList(),
        overrides = emptyList(),
        from = day.minusDays(1).atTime(0, 0),
        skippedMillis = setOf(targetMillis),
      )
    )
  }

  @Test
  fun `период без будильника не глушит датированный звонок`() {
    // D5: отпуск/больничный и производственный календарь не переносят и не глушат дату.
    val alarm = dated()
    val periods = listOf(
      AlarmPeriod(
        alarmId = 1L,
        fromEpochDay = day.minusDays(3).toEpochDay(),
        toEpochDay = day.plusDays(3).toEpochDay(),
        reason = "Отпуск",
      )
    )

    assertEquals(day.atTime(7, 0), AlarmTimes.next(alarm, periods, emptyList(), day.minusDays(1).atTime(0, 0), zone = zone))
    assertFalse(AlarmTimes.usesProductionCalendar(alarm))
    assertFalse(AlarmTimes.firesOn(alarm, day, calendar = null, periods = periods))
  }

  @Test
  fun `legacy разовый без даты сохраняет ближайшее время`() {
    val alarm = legacy()
    assertEquals(day.atTime(7, 0), AlarmTimes.next(alarm, emptyList(), emptyList(), day.atTime(6, 0), zone = zone))
    assertEquals(day.plusDays(1).atTime(7, 0), AlarmTimes.next(alarm, emptyList(), emptyList(), day.atTime(8, 0), zone = zone))
    assertFalse(AlarmTimes.isDated(alarm))
    assertTrue(AlarmTimes.isOneShot(alarm))
  }

  @Test
  fun `дата имеет смысл только у weekly с пустой маской`() {
    assertFalse(AlarmTimes.isDated(dated().copy(daysMask = 0b1)))
    assertFalse(AlarmTimes.isDated(dated().copy(mode = AlarmEntity.MODE_SHIFT)))
    assertFalse(AlarmTimes.isDated(dated().copy(mode = AlarmEntity.MODE_CALENDAR)))
    assertFalse(AlarmTimes.isDated(legacy()))
  }

  @Test
  fun `D2 датированный удаляется после срабатывания независимо от флага`() {
    assertTrue(AlarmTimes.autoDeletesAfterFiring(dated(deleteAfterFiring = false)))
    assertTrue(AlarmTimes.autoDeletesAfterFiring(dated(deleteAfterFiring = true)))
    assertFalse(AlarmTimes.autoDeletesAfterFiring(legacy().copy(deleteAfterFiring = false)))
    assertTrue(AlarmTimes.autoDeletesAfterFiring(legacy().copy(deleteAfterFiring = true)))
  }

  // В США переходы DST в 2026: вперёд 8 марта 02:00→03:00, назад 1 ноября 02:00→01:00.
  private val ny = ZoneId.of("America/New_York")

  @Test
  fun `D1 несуществующее время сдвигается вперёд в тот же день`() {
    val alarm = dated(date = LocalDate.of(2026, 3, 8), hour = 2, minute = 30)
    val from = LocalDateTime.of(2026, 3, 8, 1, 0)

    val next = AlarmTimes.next(alarm, emptyList(), emptyList(), from, zone = ny)

    assertEquals(LocalDateTime.of(2026, 3, 8, 2, 30), next)
    val resolved = AlarmInstant.of(next!!, ny).atZone(ny)
    assertEquals(3, resolved.hour) // сдвиг на длину пробела, дата не меняется
    assertEquals(30, resolved.minute)
    assertEquals(LocalDate.of(2026, 3, 8), resolved.toLocalDate())
  }

  @Test
  fun `D1 двойное время — первое вхождение`() {
    val alarm = dated(date = LocalDate.of(2026, 11, 1), hour = 1, minute = 30)
    val from = LocalDateTime.of(2026, 11, 1, 0, 0)

    val next = AlarmTimes.next(alarm, emptyList(), emptyList(), from, zone = ny)

    assertEquals(LocalDateTime.of(2026, 11, 1, 1, 30), next)
    val offset = AlarmInstant.of(next!!, ny).atZone(ny).offset
    assertEquals(ZoneOffset.ofHours(-4), offset) // EDT — первое вхождение
  }

  @Test
  fun `смена пояса сохраняет местные дату и время, пересчитывая момент`() {
    val alarm = dated()
    val from = day.minusDays(1).atTime(0, 0)

    val moscow = AlarmTimes.next(alarm, emptyList(), emptyList(), from, zone = ZoneId.of("Europe/Moscow"))
    val berlin = AlarmTimes.next(alarm, emptyList(), emptyList(), from, zone = ZoneId.of("Europe/Berlin"))

    assertEquals(day.atTime(7, 0), moscow)
    assertEquals(day.atTime(7, 0), berlin) // выбранные местные дата/время не меняются
    assertEquals(
      60 * 60 * 1000L,
      AlarmInstant.epochMilli(moscow!!, ZoneId.of("Europe/Berlin")) -
        AlarmInstant.epochMilli(moscow, ZoneId.of("Europe/Moscow")),
    )
  }
}
