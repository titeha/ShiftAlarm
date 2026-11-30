package ru.titeha.shiftalarm.ui

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.titeha.shiftalarm.data.AlarmEntity

/**
 * D5/P3.5: удаление выбранных датированных будильников перед сохранением периода.
 * Отказ удаления = период не сохраняется; частичный успех не выдаётся за успех.
 */
class DatedPeriodRemovalTest {

    private fun dated(id: Long) = AlarmEntity(
        id = id,
        mode = AlarmEntity.MODE_WEEKLY,
        daysMask = 0,
        targetEpochDay = 20_700L + id
    )

    @Test
    fun `все записи удаляются по одной`() = runBlocking {
        val alarms = listOf(dated(2L), dated(3L), dated(4L))
        val deleted = mutableListOf<Long>()

        val result = removeDatedAlarms(alarms) { alarm ->
            deleted += alarm.id
            true
        }

        assertEquals(DatedRemovalResult.AllRemoved, result)
        assertEquals(listOf(2L, 3L, 4L), deleted)
    }

    @Test
    fun `отказ удаления останавливает проход и возвращает запись`() = runBlocking {
        val first = dated(2L)
        val failing = dated(3L)
        val notReached = dated(4L)
        val deleted = mutableListOf<Long>()

        val result = removeDatedAlarms(listOf(first, failing, notReached)) { alarm ->
            if (alarm.id == failing.id) {
                false
            } else {
                deleted += alarm.id
                true
            }
        }

        assertEquals(DatedRemovalResult.Rejected(failing), result)
        assertEquals(listOf(2L), deleted)
    }

    @Test
    fun `пустой список считается успешным удалением`() = runBlocking {
        var calls = 0

        val result = removeDatedAlarms(emptyList()) { calls++; true }

        assertEquals(DatedRemovalResult.AllRemoved, result)
        assertEquals(0, calls)
    }

    @Test
    fun `результат отказа содержит именно ту запись`() = runBlocking {
        val target = dated(7L)

        val result = removeDatedAlarms(listOf(target)) { false }

        assertTrue(result is DatedRemovalResult.Rejected)
        assertEquals(target, (result as DatedRemovalResult.Rejected).alarm)
    }
}
