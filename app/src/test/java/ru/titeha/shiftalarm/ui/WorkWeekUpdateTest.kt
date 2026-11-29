package ru.titeha.shiftalarm.ui

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class WorkWeekUpdateTest {
    @Test fun falseCommitNeverReschedules() = runBlocking {
        assertEquals(WORK_WEEK_NOT_SAVED, updateWorkWeek("week", { false }, { fail(); 0 }, { fail() }))
    }
    @Test fun failedSaveNeverReschedules() = runBlocking {
        var logged = false
        assertEquals(WORK_WEEK_NOT_SAVED, updateWorkWeek("week", { throw IllegalStateException() }, { fail(); 0 }, { logged = true }))
        assertTrue(logged)
    }
    @Test fun successRequiresSaveThenReschedule() = runBlocking {
        val calls = mutableListOf<String>()
        assertEquals("Рабочая неделя: week", updateWorkWeek("week", { calls += "save"; true }, { calls += "reschedule"; 0 }, { fail() }))
        assertEquals(listOf("save", "reschedule"), calls)
    }
    @Test fun rescheduleExceptionIsNotSaveFailure() = runBlocking {
        assertEquals(WORK_WEEK_RESCHEDULE_INCOMPLETE, updateWorkWeek("week", { true }, { throw IllegalStateException() }, {}))
    }
    @Test fun partialResultIsVisible() = runBlocking {
        assertEquals(workWeekMessage("week", 2), updateWorkWeek("week", { true }, { 2 }, { fail() }))
    }
    @Test fun cancellationIsRethrownAtBothBoundaries() = runBlocking {
        for (duringSave in listOf(true, false)) {
            try {
                updateWorkWeek("week", { if (duringSave) throw CancellationException(); true },
                    { throw CancellationException() }, { fail() })
                fail("cancellation swallowed")
            } catch (_: CancellationException) { }
        }
    }
}
