package ru.titeha.shiftalarm.ui

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import ru.titeha.shiftalarm.alarm.SkippedMarker
import ru.titeha.shiftalarm.alarm.SkippedMarkersSnapshot
import ru.titeha.shiftalarm.alarm.SkippedUnion
import ru.titeha.shiftalarm.data.AlarmEntity
import ru.titeha.shiftalarm.schedule.AlarmInstant
import ru.titeha.shiftalarm.schedule.AlarmTimes
import ru.titeha.shiftalarm.schedule.ProductionCalendars
import ru.titeha.shiftalarm.schedule.ScheduleOverrides
import ru.titeha.shiftalarm.schedule.ShiftType
import ru.titeha.shiftalarm.schedule.WorkWeek
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalDateTime

/**
 * A4: превью «след:» в карточке списка.
 *
 * Проверяется именно тот расчёт, который использует UI ([previewNextOccurrence] → общий
 * [AlarmTimes.nextUnskipped]) и решение о тексте ([nextPreviewText]). Android/Compose-проводка
 * этими тестами не подтверждается.
 */
class AlarmPreviewTest {

  @Before fun setUp() { ProductionCalendars.source = null }

  @After fun tearDown() { ProductionCalendars.source = null }

  // 2026-06-24 — среда.
  private val wed = LocalDate.of(2026, 6, 24)
  private val everyDay = AlarmTimes.maskOf(*DayOfWeek.entries.toTypedArray())

  private fun at(date: LocalDate, h: Int, m: Int): LocalDateTime = date.atTime(h, m)

  private fun weekly(mask: Int = everyDay) =
    AlarmEntity(id = 1L, mode = AlarmEntity.MODE_WEEKLY, daysMask = mask, hour = 7, minute = 0)

  private fun millis(time: LocalDateTime): Long = AlarmInstant.epochMilli(time)

  private fun preview(
    alarm: AlarmEntity = weekly(),
    from: LocalDateTime = at(wed, 6, 0),
    skipped: Set<Long> = emptySet(),
    globalWeek: WorkWeek = WorkWeek(setOf(
      DayOfWeek.MONDAY, DayOfWeek.TUESDAY, DayOfWeek.WEDNESDAY,
      DayOfWeek.THURSDAY, DayOfWeek.FRIDAY,
    )),
    overrides: List<ScheduleOverrides.DayOverride> = emptyList(),
  ): LocalDateTime? = previewNextOccurrence(
    alarm = alarm,
    periods = emptyList(),
    overrides = overrides,
    now = from,
    globalWeek = globalWeek,
    skippedMillis = skipped,
  )

  @Test
  fun `без markers превью совпадает с обычным next`() {
    val alarm = weekly()
    assertEquals(
      AlarmTimes.next(alarm, emptyList(), emptyList(), at(wed, 6, 0)),
      preview(alarm = alarm)
    )
  }

  @Test
  fun `пропуск ближайшего T показывает следующее срабатывание`() {
    assertEquals(
      at(wed.plusDays(1), 7, 0),
      preview(skipped = setOf(millis(at(wed, 7, 0))))
    )
  }

  @Test
  fun `несколько пропусков подряд сдвигают превью дальше`() {
    assertEquals(
      at(wed.plusDays(2), 7, 0),
      preview(
        skipped = setOf(
          millis(at(wed, 7, 0)),
          millis(at(wed.plusDays(1), 7, 0)),
        )
      )
    )
  }

  @Test
  fun `пропуск другого будильника не сдвигает превью`() {
    // Тот же момент, но чужая пара (alarmId=2) не попадает в union этого будильника.
    val skipped = SkippedUnion.millis(
      ceMillis = emptyList(),
      deMarkers = listOf(SkippedMarker(2L, millis(at(wed, 7, 0)))),
      alarmId = 1L,
    )
    assertEquals(at(wed, 7, 0), preview(skipped = skipped))
  }

  @Test
  fun `только DE marker без CE-зеркала сдвигает превью`() {
    val skipped = SkippedUnion.millis(
      ceMillis = emptyList(),
      deMarkers = listOf(SkippedMarker(1L, millis(at(wed, 7, 0)))),
      alarmId = 1L,
    )
    assertEquals(at(wed.plusDays(1), 7, 0), preview(skipped = skipped))
  }

  @Test
  fun `CE и DE с одной парой не дублируют сдвиг`() {
    val skipped = SkippedUnion.millis(
      ceMillis = listOf(millis(at(wed, 7, 0))),
      deMarkers = listOf(SkippedMarker(1L, millis(at(wed, 7, 0)))),
      alarmId = 1L,
    )
    assertEquals(at(wed.plusDays(1), 7, 0), preview(skipped = skipped))
  }

  @Test
  fun `после уборки маркера превью снова показывает ближайшее T`() {
    val first = at(wed, 7, 0)
    assertEquals(at(wed.plusDays(1), 7, 0), preview(skipped = setOf(millis(first))))
    // prune удалил прошедший маркер — превью возвращается к обычному next.
    assertEquals(first, preview(skipped = emptySet()))
  }

  @Test
  fun `смена глобальной рабочей недели меняет превью`() {
    val mon = LocalDate.of(2026, 6, 22) // понедельник
    val alarm = AlarmEntity(
      id = 1L,
      mode = AlarmEntity.MODE_CALENDAR,
      hour = 7,
      minute = 0,
    )
    val fiveDay = WorkWeek(
      setOf(DayOfWeek.MONDAY, DayOfWeek.TUESDAY, DayOfWeek.WEDNESDAY, DayOfWeek.THURSDAY, DayOfWeek.FRIDAY)
    )
    val sixDay = WorkWeek(
      setOf(
        DayOfWeek.MONDAY, DayOfWeek.TUESDAY, DayOfWeek.WEDNESDAY,
        DayOfWeek.THURSDAY, DayOfWeek.FRIDAY, DayOfWeek.SATURDAY,
      )
    )
    // «По выходным»: при 5-дневке ближайший отдых — сб 27.06, при 6-дневке — вс 28.06.
    assertEquals(at(LocalDate.of(2026, 6, 27), 7, 0), preview(alarm, mon.atTime(14, 0), globalWeek = fiveDay))
    assertEquals(at(LocalDate.of(2026, 6, 28), 7, 0), preview(alarm, mon.atTime(14, 0), globalWeek = sixDay))
  }

  @Test
  fun `правка календаря меняет превью`() {
    // Сменный пресет 2x2 в 7:00: среда — рабочая, точечная правка «выходной» переносит звонок.
    val alarm = AlarmEntity(
      id = 1L,
      mode = AlarmEntity.MODE_SHIFT,
      presetId = "2x2",
      anchorEpochDay = wed.toEpochDay(),
      hour = 7,
      minute = 0,
    )
    val dayOff = ScheduleOverrides.DayOverride(wed, wed, ShiftType.off())
    assertEquals(at(wed, 7, 0), preview(alarm))
    assertEquals(at(wed.plusDays(1), 7, 0), preview(alarm, overrides = listOf(dayOff)))
  }

  @Test
  fun `разовый будильник после пропуска не имеет следующего`() {
    val oneShot = AlarmEntity(
      id = 1L,
      mode = AlarmEntity.MODE_WEEKLY,
      daysMask = 0,
      hour = 7,
      minute = 0,
    )
    assertNull(preview(oneShot, skipped = setOf(millis(at(wed, 7, 0)))))
  }

  @Test
  fun `загруженный снимок показывает рассчитанное время`() {
    val next = at(wed, 7, 0)
    assertEquals(
      "след: сегодня 07:00",
      nextPreviewText(
        next = next,
        markers = SkippedMarkersSnapshot.Loaded(emptyList()),
        today = wed,
        wallNowMillis = millis(at(wed, 6, 0)),
      )
    )
  }

  @Test
  fun `незагруженный снимок не выдаёт старое T за достоверный план`() {
    assertEquals(
      PREVIEW_PENDING,
      nextPreviewText(at(wed, 7, 0), SkippedMarkersSnapshot.Loading, wed, millis(at(wed, 6, 0)))
    )
  }

  @Test
  fun `повреждённый снимок показывает неизвестность вместо старого T`() {
    assertEquals(
      PREVIEW_UNKNOWN,
      nextPreviewText(at(wed, 7, 0), SkippedMarkersSnapshot.Unavailable, wed, millis(at(wed, 6, 0)))
    )
  }

  @Test
  fun `время внутри текущей минуты не показывается как будущее`() {
    val next = at(wed, 7, 0)
    // Настенное время уже прошло рассчитанное T (устаревший тик/перевод часов).
    assertNull(
      nextPreviewText(
        next = next,
        markers = SkippedMarkersSnapshot.Loaded(emptyList()),
        today = wed,
        wallNowMillis = millis(at(wed, 7, 0)) + 1,
      )
    )
  }

  @Test
  fun `будущее время той же минуты остаётся в превью`() {
    val next = at(wed, 7, 1)
    assertEquals(
      "след: сегодня 07:01",
      nextPreviewText(
        next = next,
        markers = SkippedMarkersSnapshot.Loaded(emptyList()),
        today = wed,
        wallNowMillis = millis(at(wed, 7, 0)) + 30_000,
      )
    )
  }

  @Test
  fun `без следующего срабатывания строка не показывается`() {
    assertNull(
      nextPreviewText(
        next = null,
        markers = SkippedMarkersSnapshot.Loaded(emptyList()),
        today = wed,
        wallNowMillis = millis(at(wed, 6, 0)),
      )
    )
  }

  @Test
  fun `дата другого дня форматируется как dd MM`() {
    assertEquals("01.07 07:00", formatPreviewNext(at(LocalDate.of(2026, 7, 1), 7, 0), wed))
  }
}
