package ru.titeha.shiftalarm.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.titeha.shiftalarm.data.AlarmEntity
import ru.titeha.shiftalarm.data.AlarmPeriod

/**
 * D5 (1.2.0): обнаружение пересечения датированного разового с периодами без будильника.
 * Периоды не глушат/не переносят дату — предупреждение показывается в обе стороны.
 */
class DatedPeriodWarningTest {

    private val day = 20_700L
    private val period = AlarmPeriod(
        alarmId = 1L,
        fromEpochDay = day - 2,
        toEpochDay = day + 2,
        reason = "Отпуск"
    )

    private fun dated(target: Long?) = AlarmEntity(
        mode = AlarmEntity.MODE_WEEKLY,
        daysMask = 0,
        targetEpochDay = target
    )

    private fun datedAlarm(
        target: Long?,
        id: Long,
        hour: Int = 7,
        minute: Int = 0
    ) = AlarmEntity(
        id = id,
        hour = hour,
        minute = minute,
        mode = AlarmEntity.MODE_WEEKLY,
        daysMask = 0,
        targetEpochDay = target
    )

    private fun ranges(vararg ranges: Pair<Long, Long>): List<AlarmPeriod> = ranges.map { (from, to) ->
        AlarmPeriod(alarmId = 1L, fromEpochDay = from, toEpochDay = to, reason = "Отпуск")
    }

    @Test
    fun `создание будильника внутри существующего периода обнаруживается`() {
        assertTrue(DatedPeriodWarning.alarmCoveredByPeriods(dated(day), listOf(period)))
        assertEquals(listOf(period), DatedPeriodWarning.periodsCovering(listOf(period), day))
    }

    @Test
    fun `создание периода поверх существующей даты обнаруживается`() {
        assertTrue(DatedPeriodWarning.periodCoversAlarm(period, dated(day)))
    }

    @Test
    fun `границы периода включительны, соседние дни — нет`() {
        assertTrue(DatedPeriodWarning.covers(period, day - 2))
        assertTrue(DatedPeriodWarning.covers(period, day + 2))
        assertFalse(DatedPeriodWarning.covers(period, day - 3))
        assertFalse(DatedPeriodWarning.covers(period, day + 3))
    }

    @Test
    fun `обычный будильник без даты не даёт предупреждения`() {
        assertFalse(DatedPeriodWarning.alarmCoveredByPeriods(dated(null), listOf(period)))
        assertFalse(DatedPeriodWarning.periodCoversAlarm(period, dated(null)))
    }

    @Test
    fun `дата вне периода не даёт предупреждения`() {
        val outside = period.copy(fromEpochDay = day + 10, toEpochDay = day + 20)
        assertFalse(DatedPeriodWarning.alarmCoveredByPeriods(dated(day), listOf(outside)))
        assertFalse(DatedPeriodWarning.periodCoversAlarm(outside, dated(day)))
        assertTrue(DatedPeriodWarning.periodsCovering(listOf(outside), day).isEmpty())
    }

    // ---- P3.5: cross-alarm проверка при сохранении периода (D5, вариант б) ----

    @Test
    fun `новый период поверх датированного другого будильника предупреждает`() {
        val target = datedAlarm(day, id = 2L)

        assertEquals(
            listOf(target),
            DatedPeriodWarning.crossAlarmConflicts(
                currentPeriods = ranges(period.fromEpochDay to period.toEpochDay),
                savedPeriods = emptyList(),
                alarms = listOf(target),
                editingAlarmId = 1L
            )
        )
    }

    @Test
    fun `период того же будильника не попадает в cross-alarm список`() {
        val editing = datedAlarm(day, id = 1L)

        assertTrue(
            DatedPeriodWarning.crossAlarmConflicts(
                currentPeriods = ranges(period.fromEpochDay to period.toEpochDay),
                savedPeriods = emptyList(),
                alarms = listOf(editing),
                editingAlarmId = 1L
            ).isEmpty()
        )
    }

    @Test
    fun `повторное сохранение уже известного пересечения не предупреждает`() {
        val target = datedAlarm(day, id = 2L)
        val saved = ranges(period.fromEpochDay to period.toEpochDay)

        assertTrue(
            DatedPeriodWarning.crossAlarmConflicts(
                currentPeriods = saved,
                savedPeriods = saved,
                alarms = listOf(target),
                editingAlarmId = 1L
            ).isEmpty()
        )
    }

    @Test
    fun `расширение сохранённого периода поверх даты предупреждает`() {
        val target = datedAlarm(day, id = 2L)

        assertEquals(
            listOf(target),
            DatedPeriodWarning.crossAlarmConflicts(
                currentPeriods = ranges(day - 30 to day),
                savedPeriods = ranges(day - 30 to day - 10),
                alarms = listOf(target),
                editingAlarmId = 1L
            )
        )
    }

    @Test
    fun `разрезание периода без изменения покрытия не предупреждает`() {
        val target = datedAlarm(day, id = 2L)

        assertTrue(
            DatedPeriodWarning.crossAlarmConflicts(
                currentPeriods = ranges(day - 10 to day - 6, day - 4 to day + 10),
                savedPeriods = ranges(day - 10 to day + 10),
                alarms = listOf(target),
                editingAlarmId = 1L
            ).isEmpty()
        )
    }

    @Test
    fun `удаление периода не предупреждает`() {
        val target = datedAlarm(day, id = 2L)

        assertTrue(
            DatedPeriodWarning.crossAlarmConflicts(
                currentPeriods = emptyList(),
                savedPeriods = ranges(day - 10 to day + 10),
                alarms = listOf(target),
                editingAlarmId = 1L
            ).isEmpty()
        )
    }

    @Test
    fun `границы нового периода включительны для даты`() {
        val onFrom = datedAlarm(day - 2, id = 2L)
        val onTo = datedAlarm(day + 2, id = 3L)

        assertEquals(
            listOf(onFrom, onTo),
            DatedPeriodWarning.crossAlarmConflicts(
                currentPeriods = ranges(period.fromEpochDay to period.toEpochDay),
                savedPeriods = emptyList(),
                alarms = listOf(onTo, onFrom),
                editingAlarmId = 1L
            )
        )
    }

    @Test
    fun `несколько датированных упорядочены по дате`() {
        val later = datedAlarm(day + 1, id = 5L)
        val earlier = datedAlarm(day - 1, id = 4L)

        assertEquals(
            listOf(earlier, later),
            DatedPeriodWarning.datedCoveredBy(
                periods = ranges(period.fromEpochDay to period.toEpochDay),
                alarms = listOf(later, earlier),
                editingAlarmId = 1L
            )
        )
    }

    @Test
    fun `legacy one-shot и повторяющиеся не считаются датированными`() {
        val legacy = datedAlarm(day, id = 2L).copy(targetEpochDay = null)
        val weekly = datedAlarm(day, id = 3L).copy(daysMask = 1)

        assertTrue(
            DatedPeriodWarning.datedCoveredBy(
                periods = ranges(period.fromEpochDay to period.toEpochDay),
                alarms = listOf(legacy, weekly),
                editingAlarmId = 1L
            ).isEmpty()
        )
    }
}
