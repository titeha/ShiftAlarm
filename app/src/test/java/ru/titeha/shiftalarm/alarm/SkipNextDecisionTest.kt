package ru.titeha.shiftalarm.alarm

import org.junit.Assert.assertEquals
import org.junit.Test
import ru.titeha.shiftalarm.data.AlarmEntity
import ru.titeha.shiftalarm.schedule.AlarmInstant
import ru.titeha.shiftalarm.schedule.AlarmTimes
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalDateTime

/**
 * P2 (1.2.0): чистое решение «применять ли подтверждённое T» для пропуска следующего звонка.
 *
 * Проверяет главное свойство: действует РОВНО выбранное актуальное срабатывание. Подтверждение,
 * которое перестало соответствовать расписанию, не переносится на другое событие; повтор того же
 * `(id, T)` распознаётся как повтор ДО проверки устаревания.
 */
class SkipNextDecisionTest {

  // 2026-06-24 — среда; 2026-01-05 — понедельник (якорь сменных пресетов).
  private val wed: LocalDate = LocalDate.of(2026, 6, 24)
  private val everyDay: Int = AlarmTimes.maskOf(*DayOfWeek.entries.toTypedArray())

  private fun weekly(
    mask: Int = everyDay,
    enabled: Boolean = true,
  ) = AlarmEntity(id = 1L, mode = AlarmEntity.MODE_WEEKLY, daysMask = mask, enabled = enabled)

  private fun at(hour: Int, date: LocalDate = wed): LocalDateTime = date.atTime(hour, 0)

  private fun request(at: LocalDateTime) =
    SkipNextRequest(alarmId = 1L, triggerAtMillis = AlarmInstant.epochMilli(at))

  private fun facts(
    alarm: AlarmEntity?,
    next: LocalDateTime?,
    markerCommitted: Boolean = false,
    oneShot: Boolean = alarm?.let(AlarmTimes::isOneShot) == true,
  ) = SkipNextFacts(
    alarm = alarm,
    oneShot = oneShot,
    currentNextMillis = next?.let(AlarmInstant::epochMilli),
    markerCommitted = markerCommitted,
  )

  @Test
  fun `актуальное T применяется`() {
    val alarm = weekly()
    val next = at(7)

    assertEquals(
      SkipNextDecision.Proceed,
      skipNextDecision(request(next), facts(alarm, next)),
    )
  }

  @Test
  fun `повтор того же T распознаётся как повтор раньше проверки устаревания`() {
    val alarm = weekly()
    // Подтверждение пришло второй раз уже после того, как «следующее» сдвинулось на день вперёд.
    val confirmed = at(7)
    val moved = at(7, wed.plusDays(1))

    assertEquals(
      SkipNextDecision.AlreadySkipped,
      skipNextDecision(
        request(confirmed),
        facts(alarm = alarm, next = moved, markerCommitted = true),
      ),
    )
  }

  @Test
  fun `устаревшее T после сдвига расписания не применяется`() {
    val alarm = weekly()
    val confirmed = at(7)
    val moved = at(8)

    assertEquals(
      SkipNextDecision.Stale(SkipStaleReason.NextMoved),
      skipNextDecision(request(confirmed), facts(alarm, moved)),
    )
  }

  @Test
  fun `прошедшее T не применяется - следующее уже другое`() {
    val alarm = weekly()
    val past = at(7, wed.plusDays(-1))

    assertEquals(
      SkipNextDecision.Stale(SkipStaleReason.NextMoved),
      skipNextDecision(request(past), facts(alarm, at(7))),
    )
  }

  @Test
  fun `удалённый будильник - stale с причиной AlarmMissing`() {
    assertEquals(
      SkipNextDecision.Stale(SkipStaleReason.AlarmMissing),
      skipNextDecision(request(at(7)), facts(alarm = null, next = null)),
    )
  }

  @Test
  fun `выключенный будильник - stale с причиной AlarmDisabled`() {
    assertEquals(
      SkipNextDecision.Stale(SkipStaleReason.AlarmDisabled),
      skipNextDecision(request(at(7)), facts(weekly(enabled = false), next = at(7))),
    )
  }

  @Test
  fun `разовый будильник не пропускается из списка`() {
    val oneShot = weekly(mask = 0)

    assertEquals(
      SkipNextDecision.Stale(SkipStaleReason.OneShot),
      skipNextDecision(request(at(7)), facts(oneShot, next = at(7))),
    )
  }

  @Test
  fun `неизвестное следующее событие - пропуск недоступен`() {
    assertEquals(
      SkipNextDecision.Stale(SkipStaleReason.NextUnavailable),
      skipNextDecision(request(at(7)), facts(weekly(), next = null)),
    )
  }

  /**
   * Проверка «ровно актуальное T» на настоящем движке расписания: подтверждение на его первое
   * событие принимается, а второе событие — уже другое T (и подтвердить его старым запросом нельзя).
   * Режимы: дни недели, смены, производственный календарь, учебный график.
   */
  @Test
  fun `пропускается ровно актуальное T во всех повторяющихся режимах`() {
    val from = at(6)
    val alarms = listOf(
      "weekly" to weekly(),
      "shift" to AlarmEntity(id = 1L, mode = AlarmEntity.MODE_SHIFT, daysMask = 0),
      "calendar" to AlarmEntity(id = 1L, mode = AlarmEntity.MODE_CALENDAR, daysMask = 0),
      "study" to AlarmEntity(
        id = 1L,
        mode = AlarmEntity.MODE_SHIFT,
        daysMask = 0,
        isStudy = true,
      ),
    )

    alarms.forEach { (mode, alarm) ->
      val first = AlarmTimes.nextUnskipped(alarm, emptyList(), emptyList(), from)
        ?: error("$mode: нет ближайшего срабатывания — тест не имеет смысла")
      val second = AlarmTimes.nextUnskipped(
        alarm = alarm,
        periods = emptyList(),
        overrides = emptyList(),
        from = from,
        skippedMillis = setOf(AlarmInstant.epochMilli(first)),
      ) ?: error("$mode: нет второго срабатывания — тест не имеет смысла")

      val firstRequest = request(first)
      assertEquals(
        mode,
        SkipNextDecision.Proceed,
        skipNextDecision(firstRequest, facts(alarm, next = first)),
      )
      assertEquals(
        mode,
        SkipNextDecision.Stale(SkipStaleReason.NextMoved),
        skipNextDecision(firstRequest, facts(alarm, next = second)),
      )
      assertEquals(
        mode,
        SkipNextDecision.Proceed,
        skipNextDecision(request(second), facts(alarm, next = second)),
      )
    }
  }
}
