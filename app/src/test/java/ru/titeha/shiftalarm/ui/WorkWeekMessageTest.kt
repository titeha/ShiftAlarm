package ru.titeha.shiftalarm.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A5: сообщения о результате настройки, влияющей на расписание.
 *
 * Проверяется чистая политика текста: ложного «успеха» нет, отказ перепланирования и отказ
 * сохранения настроек видны пользователю и различимы. Реальная доставка Snackbar и вызовы
 * `AlarmScheduler.rescheduleAll` — Android/ViewModel слой, здесь не проверяются.
 */
class WorkWeekMessageTest {

  @Test
  fun `полное перепланирование - сообщение об успехе с названием недели`() {
    assertEquals("Рабочая неделя: 5/2, Пн–Пт", workWeekMessage("5/2, Пн–Пт", rescheduleFailures = 0))
  }

  @Test
  fun `частичный отказ перепланирования не выдаётся за успех`() {
    val message = workWeekMessage("6-дневка, Пн–Сб", rescheduleFailures = 2)

    assertFalse(message.contains("Рабочая неделя: 6-дневка"))
    assertTrue(message.contains("сохранена"))
    assertTrue(message.contains("2"))
  }

  @Test
  fun `исключение при перепланировании не выдаётся за успех`() {
    val message = workWeekMessage("5/2, Пн–Пт", rescheduleFailures = null)

    assertEquals(WORK_WEEK_RESCHEDULE_INCOMPLETE, message)
    assertFalse(message.contains("Рабочая неделя: 5/2"))
  }

  @Test
  fun `ошибка сохранения настроек сообщается отдельно`() {
    assertEquals("Рабочая неделя: не удалось сохранить настройку", WORK_WEEK_NOT_SAVED)
  }

  @Test
  fun `ошибка массового перепланирования называет число будильников`() {
    assertEquals("Не удалось перепланировать будильники: 3", rescheduleFailureMessage(3))
  }

  @Test
  fun `исключение массового перепланирования видно пользователю`() {
    assertEquals(RESCHEDULE_INCOMPLETE, rescheduleFailureMessage(null))
  }
}
