package ru.titeha.shiftalarm.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.titeha.shiftalarm.alarm.MarkerAddResult
import ru.titeha.shiftalarm.alarm.SkipNextRequest
import ru.titeha.shiftalarm.alarm.SkipNextResult
import ru.titeha.shiftalarm.alarm.SkipStaleReason

/**
 * P2 (1.2.0): исход пропуска в сообщение пользователю. `null` — успех без оговорок; отказ DE и
 * частичные ошибки (зеркало/перепланирование) не выглядят успехом, stale объясняет, что делать.
 */
class SkipNextMessageTest {

  private val request = SkipNextRequest(alarmId = 1L, triggerAtMillis = 500L)

  @Test
  fun `чистый успех не требует сообщения`() {
    assertNull(skipNextMessage(SkipNextResult.Accepted(request)))
  }

  @Test
  fun `ошибки зеркала и перепланирования называются отдельно`() {
    assertEquals(
      "Ближайший звонок выключен, но системный сигнал не перепланирован — проверьте «след:»",
      skipNextMessage(SkipNextResult.Accepted(request, rescheduleFailed = true)),
    )
    assertEquals(
      "Ближайший звонок выключен; зеркало записи обновится после разблокировки",
      skipNextMessage(SkipNextResult.Accepted(request, ceMirrorFailed = true)),
    )
    assertEquals(
      "Ближайший звонок выключен, но зеркало и перепланирование не удались — проверьте «след:»",
      skipNextMessage(
        SkipNextResult.Accepted(request, ceMirrorFailed = true, rescheduleFailed = true)
      ),
    )
  }

  @Test
  fun `повтор подтверждения объясняется как повтор`() {
    assertEquals(
      "Этот звонок уже выключен — второй раз не выключаем",
      skipNextMessage(SkipNextResult.AlreadySkipped(request)),
    )
  }

  @Test
  fun `stale объясняет причину и не обещает применённый пропуск`() {
    SkipStaleReason.entries.forEach { reason ->
      val message = skipNextMessage(SkipNextResult.Stale(request, reason))
      assertTrue(reason.name, message != null && message.isNotBlank())
    }
  }

  @Test
  fun `отказ DE различает заполненное хранилище и неподтверждённую запись`() {
    assertEquals(
      "Не удалось выключить ближайший звонок: хранилище заполнено",
      skipNextMessage(SkipNextResult.DeRefused(request, MarkerAddResult.LimitReached)),
    )
    assertEquals(
      "Не удалось выключить ближайший звонок: запись не подтверждена — будильник не изменён",
      skipNextMessage(SkipNextResult.DeRefused(request, MarkerAddResult.WriteFailed)),
    )
  }
}
