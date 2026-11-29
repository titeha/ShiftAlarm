package ru.titeha.shiftalarm.alarm

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.titeha.shiftalarm.data.AlarmEntity

/**
 * P2 (1.2.0): граница операции «пропустить следующий звонок» — [runSkipNext].
 *
 * Тест подменяет все эффекты и проверяет то, что нельзя увидеть по тексту диалога: порядок
 * DE → CE → перепланирование, отказ DE без CE и без изменения `enabled`, видимость ошибок зеркала
 * и перепланирования, идемпотентность повторного подтверждения и отсутствие мутаций на stale.
 */
class SkipNextActionTest {

  private val confirmedAt = 1_000L
  private val request = SkipNextRequest(alarmId = 7L, triggerAtMillis = confirmedAt)

  private fun recurring(enabled: Boolean = true) = AlarmEntity(
    id = 7L,
    enabled = enabled,
    hour = 7,
    minute = 0,
    mode = AlarmEntity.MODE_WEEKLY,
    daysMask = 0x7F,
  )

  /**
   * Фейковые зависимости операции. [markers] — «подтверждённые» пары: как настоящий DE-store,
   * маркер попадает в набор только при `Added`.
   */
  private class Harness(
    val alarm: AlarmEntity? = AlarmEntity(id = 7L, hour = 7, minute = 0, daysMask = 0x7F),
    var nextMillis: Long? = 1_000L,
    var markerResult: MarkerAddResult = MarkerAddResult.Added,
    var ceWriteOk: Boolean = true,
    var rescheduleOk: Boolean = true,
  ) {
    val markers = mutableSetOf<Pair<Long, Long>>()
    val effects = mutableListOf<String>()
    var nextRequested = false

    fun run(confirm: SkipNextRequest): SkipNextResult = runBlocking {
      runSkipNext(
        request = confirm,
        loadAlarm = { alarm },
        loadNextMillis = { nextRequested = true; nextMillis },
        markerCommitted = { r -> markers.contains(r.alarmId to r.triggerAtMillis) },
        commitMarker = { r ->
          effects += "de"
          markerResult.also {
            if (it == MarkerAddResult.Added) markers += r.alarmId to r.triggerAtMillis
          }
        },
        writeCeMirror = { r ->
          effects += "ce"
          if (ceWriteOk) markers += r.alarmId to r.triggerAtMillis
          ceWriteOk
        },
        reschedule = {
          effects += "reschedule"
          rescheduleOk
        },
      )
    }
  }

  @Test
  fun `порядок DE, CE и перепланирование - DE первым`() {
    val harness = Harness()

    val result = harness.run(request)

    assertEquals(SkipNextResult.Accepted(request), result)
    assertEquals(listOf("de", "ce", "reschedule"), harness.effects)
    assertTrue(harness.markers.contains(request.alarmId to request.triggerAtMillis))
  }

  @Test
  fun `отказ DE не пишет CE, не перепланирует и не меняет enabled`() {
    val alarm = recurring()
    val harness = Harness(alarm = alarm, markerResult = MarkerAddResult.WriteFailed)

    val result = harness.run(request)

    assertEquals(SkipNextResult.DeRefused(request, MarkerAddResult.WriteFailed), result)
    assertEquals(listOf("de"), harness.effects)
    assertTrue(harness.markers.isEmpty())
    // Операция не мутирует запись: enabled остаётся включённым (объект не тронут).
    assertTrue(harness.alarm!!.enabled)
  }

  @Test
  fun `заполненная ёмкость DE тоже отказ и не считается успехом`() {
    val harness = Harness(markerResult = MarkerAddResult.LimitReached)

    val result = harness.run(request)

    assertEquals(SkipNextResult.DeRefused(request, MarkerAddResult.LimitReached), result)
    assertEquals(listOf("de"), harness.effects)
  }

  @Test
  fun `DE принят, ошибка CE-зеркала видна и не откатывает пропуск`() {
    val harness = Harness(ceWriteOk = false)

    val result = harness.run(request)

    assertEquals(
      SkipNextResult.Accepted(request, ceMirrorFailed = true, rescheduleFailed = false),
      result,
    )
    // Перепланирование всё равно выполняется: DE-маркер уже авторитетен.
    assertEquals(listOf("de", "ce", "reschedule"), harness.effects)
  }

  @Test
  fun `DE принят, ошибка перепланирования видна`() {
    val harness = Harness(rescheduleOk = false)

    val result = harness.run(request)

    assertEquals(
      SkipNextResult.Accepted(request, ceMirrorFailed = false, rescheduleFailed = true),
      result,
    )
    assertEquals(listOf("de", "ce", "reschedule"), harness.effects)
  }

  @Test
  fun `повтор того же подтверждения не пропускает второе событие`() {
    val harness = Harness(nextMillis = 2_000L)
    harness.markers += request.alarmId to request.triggerAtMillis

    val result = harness.run(request)

    // Маркер проверен ДО устаревания: это повтор, а не «расписание изменилось».
    assertEquals(SkipNextResult.AlreadySkipped(request), result)
    assertTrue(harness.effects.isEmpty())
  }

  @Test
  fun `двойное нажатие даёт один маркер и не сдвигает пропуск на следующий день`() {
    val harness = Harness()

    val first = harness.run(request)
    // Второй вызов приходит уже с другим актуальным «следующим» — как после настоящего пропуска.
    harness.nextMillis = 2_000L
    val second = harness.run(request)

    assertEquals(SkipNextResult.Accepted(request), first)
    assertEquals(SkipNextResult.AlreadySkipped(request), second)
    assertEquals(
      setOf(request.alarmId to request.triggerAtMillis),
      harness.markers,
    )
    // Второго перепланирования и второй DE-записи нет.
    assertEquals(listOf("de", "ce", "reschedule"), harness.effects)
  }

  @Test
  fun `устаревшее подтверждение ничего не меняет`() {
    val harness = Harness(nextMillis = 2_000L)

    val result = harness.run(request)

    assertEquals(SkipNextResult.Stale(request, SkipStaleReason.NextMoved), result)
    assertTrue(harness.effects.isEmpty())
    assertTrue(harness.markers.isEmpty())
  }

  @Test
  fun `выключенный будильник не пропускается`() {
    val harness = Harness(alarm = recurring(enabled = false), nextMillis = null)

    assertEquals(
      SkipNextResult.Stale(request, SkipStaleReason.AlarmDisabled),
      harness.run(request),
    )
    // Для выключенного расписание не пересчитывается вовсе.
    assertFalse(harness.nextRequested)
    assertTrue(harness.effects.isEmpty())
  }

  @Test
  fun `удалённый будильник не пропускается`() {
    val harness = Harness(alarm = null, nextMillis = null)

    assertEquals(
      SkipNextResult.Stale(request, SkipStaleReason.AlarmMissing),
      harness.run(request),
    )
    assertTrue(harness.effects.isEmpty())
  }

  @Test
  fun `разовый будильник не пропускается и расписание не считается`() {
    val harness = Harness(
      alarm = AlarmEntity(id = 7L, hour = 7, minute = 0, daysMask = 0),
    )

    assertEquals(
      SkipNextResult.Stale(request, SkipStaleReason.OneShot),
      harness.run(request),
    )
    assertFalse(harness.nextRequested)
    assertTrue(harness.effects.isEmpty())
  }

  @Test
  fun `неизвестное следующее событие - пропуск недоступен`() {
    val harness = Harness(nextMillis = null)

    assertEquals(
      SkipNextResult.Stale(request, SkipStaleReason.NextUnavailable),
      harness.run(request),
    )
    assertTrue(harness.effects.isEmpty())
  }
}
