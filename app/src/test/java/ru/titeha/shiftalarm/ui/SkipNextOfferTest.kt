package ru.titeha.shiftalarm.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.titeha.shiftalarm.alarm.SkippedMarker
import ru.titeha.shiftalarm.alarm.SkippedMarkersSnapshot
import ru.titeha.shiftalarm.data.AlarmEntity
import ru.titeha.shiftalarm.schedule.AlarmInstant
import java.time.LocalDate
import java.time.LocalDateTime

/**
 * P2 (1.2.0): что диалог выключения предлагает как «пропустить следующий звонок».
 *
 * Проверяется не текст ради текста: доступность выбирается по достоверности снимка пропусков и по
 * будущему T, а подтверждение несёт ровно то T, которое пользователь видит (snapshot диалога).
 */
class SkipNextOfferTest {

  private val today: LocalDate = LocalDate.of(2026, 6, 24)
  private val now: LocalDateTime = today.atTime(6, 0)
  private val nowMillis: Long = AlarmInstant.epochMilli(now)
  private val loaded = SkippedMarkersSnapshot.Loaded(emptyList())

  private fun recurring() = AlarmEntity(
    id = 1L,
    mode = AlarmEntity.MODE_WEEKLY,
    daysMask = 0x7F,
    hour = 7,
    minute = 0,
  )

  @Test
  fun `доступный пропуск несёт точное T и дату`() {
    val next = today.atTime(7, 0)

    val offer = skipNextOffer(recurring(), next, loaded, today, nowMillis)

    assertTrue(offer.available)
    assertEquals(AlarmInstant.epochMilli(next), offer.triggerAtMillis)
    assertEquals("сегодня в 07:00", offer.timeText)
    assertNull(offer.unavailableReason)
  }

  @Test
  fun `дата не завтрашнего звонка показывается с числом`() {
    val next = today.plusDays(3).atTime(7, 0)

    val offer = skipNextOffer(recurring(), next, loaded, today, nowMillis)

    assertEquals("27.06 в 07:00", offer.timeText)
  }

  @Test
  fun `прошедшее по настенным часам событие не предлагается`() {
    val next = today.atTime(7, 0)
    val laterMillis = AlarmInstant.epochMilli(today.atTime(9, 0))

    val offer = skipNextOffer(recurring(), next, loaded, today, laterMillis)

    assertFalse(offer.available)
    assertEquals("Ближайший звонок неизвестен — выключить его нельзя.", offer.unavailableReason)
    assertNull(offer.timeText)
  }

  @Test
  fun `нет ближайшего звонка - пропуск недоступен с причиной`() {
    val offer = skipNextOffer(recurring(), null, loaded, today, nowMillis)

    assertFalse(offer.available)
    assertEquals("Ближайший звонок неизвестен — выключить его нельзя.", offer.unavailableReason)
  }

  @Test
  fun `пока снимок маркеров не загружен пропуск не предлагается`() {
    val next = today.atTime(7, 0)

    val offer = skipNextOffer(recurring(), next, SkippedMarkersSnapshot.Loading, today, nowMillis)

    assertFalse(offer.available)
    assertEquals("Данные о звонках ещё загружаются — попробуйте через секунду.", offer.unavailableReason)
  }

  @Test
  fun `повреждённый снимок маркеров не подменяется догадкой`() {
    val next = today.atTime(7, 0)

    val offer =
      skipNextOffer(recurring(), next, SkippedMarkersSnapshot.Unavailable, today, nowMillis)

    assertFalse(offer.available)
    assertEquals("Не удалось прочитать данные о звонках — выключить ближайший нельзя.", offer.unavailableReason)
  }

  @Test
  fun `существующий пропуск не влияет на выбор - T уже рассчитан как непропущенный`() {
    val next = today.plusDays(1).atTime(7, 0)
    val markers = SkippedMarkersSnapshot.Loaded(
      listOf(SkippedMarker(1L, AlarmInstant.epochMilli(today.atTime(7, 0)))),
    )

    val offer = skipNextOffer(recurring(), next, markers, today, nowMillis)

    assertTrue(offer.available)
    assertEquals(AlarmInstant.epochMilli(next), offer.triggerAtMillis)
  }

  @Test
  fun `для разового будильника пропуск не предлагается`() {
    val oneShot = recurring().copy(daysMask = 0)
    val next = today.atTime(7, 0)

    val offer = skipNextOffer(oneShot, next, loaded, today, nowMillis)

    assertFalse(offer.available)
    assertEquals(
      "Разовый будильник выключается только целиком.",
      offer.unavailableReason,
    )
  }
}
