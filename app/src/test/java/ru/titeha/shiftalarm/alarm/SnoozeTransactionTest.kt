package ru.titeha.shiftalarm.alarm

import org.junit.Assert.*
import org.junit.Test

class SnoozeTransactionTest {
    @Test fun failedPersistenceCancelsAndRejects() {
        var cancelled = false
        assertFalse(confirmedSnooze({ true }, { false }, { cancelled = true; true }, { fail() }))
        assertTrue(cancelled)
    }
    @Test fun failedCleanupIsReported() {
        var reported = false
        assertFalse(confirmedSnooze({ true }, { throw IllegalStateException() }, { false }, { reported = true }))
        assertTrue(reported)
    }
    @Test fun acceptedSnoozeDoesNotCancel() {
        assertTrue(confirmedSnooze({ true }, { true }, { fail(); false }, { fail() }))
    }
    @Test fun failedSchedulingSkipsPersistenceButCleansUp() {
        var cancelled = false
        assertFalse(confirmedSnooze({ throw IllegalStateException() }, { fail(); true }, { cancelled = true; true }, { fail() }))
        assertTrue(cancelled)
    }

    private fun plans() = listOf(
        RingSessionReducer.reduce(RingSessionState(1, 100, snoozeCount = 3), RingEvent.RingTimeout, RingConfig(), 200),
        RingSessionReducer.reduce(RingSessionState(2, 100), RingEvent.RingTimeout, RingConfig(), 200),
    )

    @Test fun mixedLimitFailureDoesNotPublishMissedOrCloseSessions() {
        val cancelled = mutableListOf<Long>()
        val restored = mutableListOf<Long>()
        val result = executeGroupRing(plans(), { it.state.alarmId != 2L },
            { cancelled += it; true }, { fail(); true }, { fail(); true },
            { restored += it; true }, { fail("must not publish missed") })
        assertFalse(result.accepted)
        assertEquals(listOf(2L), result.failedIds)
        assertEquals(listOf(1L, 2L), cancelled)
        assertEquals(cancelled, restored)
    }
    @Test fun failedSessionWriteRestoresEveryMemberAndReportsCleanupFailure() {
        val restored = mutableListOf<Long>()
        val result = executeGroupRing(plans(), { true }, { it != 2L }, { false }, { true },
            { restored += it; it != 1L }, { fail() })
        assertFalse(result.accepted)
        assertEquals(listOf(2L), result.failedIds)
        assertEquals(listOf(1L, 2L), result.rollbackFailedIds)
        assertEquals(listOf(1L, 2L), restored)
    }
    @Test fun allSuccessPublishesOnlyAfterEveryWrite() {
        val calls = mutableListOf<String>()
        val result = executeGroupRing(plans(), { calls += "schedule"; true },
            { calls += "cancel"; true }, { calls += "save"; true },
            { calls += "remove"; true }, { fail(); true }, { calls += "publish" })
        assertTrue(result.accepted)
        assertEquals(listOf("schedule", "schedule", "cancel", "remove", "save", "publish", "publish"), calls)
    }
    @Test fun throwingCancelStillAttemptsRestoreAndNextMember() {
        val restored = mutableListOf<Long>()
        val result = executeGroupRing(plans(), { false }, { throw IllegalStateException() },
            { true }, { true }, { restored += it; true }, { fail() })
        assertFalse(result.accepted)
        assertEquals(listOf(1L, 2L), restored)
        assertEquals(restored, result.rollbackFailedIds)
    }
    @Test fun emptyGroupIsRejected() {
        assertFalse(executeGroupRing(emptyList(), { true }, { true }, { true }, { true }, { true }, {}).accepted)
    }
}
