package ru.titeha.shiftalarm.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * P3 (1.2.0): поле даты датированного разового будильника.
 *
 * Миграция 8→9 добавляет nullable-колонку. Все существующие записи (legacy-разовые и
 * повторяющиеся) остаются с `targetEpochDay = null` — их поведение не меняется.
 */
class AlarmEntityTargetDateTest {

    @Test
    fun `по умолчанию дата не задана — прежнее поведение`() {
        assertNull(AlarmEntity().targetEpochDay)
    }

    @Test
    fun `дата переживает copy и round-trip значений`() {
        val dated = AlarmEntity(mode = AlarmEntity.MODE_WEEKLY, daysMask = 0).copy(
            targetEpochDay = 20_700L
        )

        assertEquals(20_700L, dated.targetEpochDay)
        assertEquals(20_700L, dated.copy(label = "Тест").targetEpochDay)
        assertNull(dated.copy(targetEpochDay = null).targetEpochDay)
    }
}
