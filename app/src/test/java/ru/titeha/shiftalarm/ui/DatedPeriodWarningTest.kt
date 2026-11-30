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
}
