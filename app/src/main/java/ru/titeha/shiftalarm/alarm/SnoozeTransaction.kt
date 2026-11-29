package ru.titeha.shiftalarm.alarm

/** Local compensation, not an atomic transaction across Android and storage. */
internal fun confirmedSnooze(
    schedule: () -> Boolean,
    persist: () -> Boolean,
    cleanup: () -> Boolean,
    cleanupFailed: () -> Unit,
): Boolean {
    val accepted = try { schedule() && persist() } catch (_: Exception) { false }
    if (accepted) return true
    val cleaned = try { cleanup() } catch (_: Exception) { false }
    if (!cleaned) cleanupFailed()
    return false
}

internal data class GroupRingResult(
    val accepted: Boolean,
    val failedIds: List<Long> = emptyList(),
    val rollbackFailedIds: List<Long> = emptyList(),
)

/** Prepare reducers first. Publish missed notifications/journal only after all writes succeed.
 * An unsuccessful compensation is explicitly reported; the caller must keep ringing.
 * Process death between writes is not an atomic group commit.
 */
internal fun executeGroupRing(
    plans: List<RingReduceResult>,
    schedule: (RingReduceResult) -> Boolean,
    cancel: (Long) -> Boolean,
    save: (RingSessionState) -> Boolean,
    remove: (Long) -> Boolean,
    restore: (Long) -> Boolean,
    publish: (RingReduceResult) -> Unit,
): GroupRingResult {
    if (plans.isEmpty()) return GroupRingResult(false)
    val scheduled = plans.map { plan ->
        try { schedule(plan) } catch (_: Exception) { false }
    }
    val failed = plans.indices.filter { !scheduled[it] }.map { plans[it].state.alarmId }.toMutableList()
    if (failed.isEmpty()) {
        plans.forEach { plan ->
            val ok = try {
                if (plan.state.phase == RingPhase.CLOSED) {
                    val cancelled = cancel(plan.state.alarmId)
                    cancelled && remove(plan.state.alarmId)
                } else save(plan.state)
            } catch (_: Exception) { false }
            if (!ok) failed += plan.state.alarmId
        }
    }
    if (failed.isEmpty()) {
        plans.forEach(publish)
        return GroupRingResult(true)
    }
    val rollbackFailed = plans.mapNotNull { plan ->
        val id = plan.state.alarmId
        val cancelled = try { cancel(id) } catch (_: Exception) { false }
        val restored = try { restore(id) } catch (_: Exception) { false }
        id.takeUnless { cancelled && restored }
    }
    return GroupRingResult(false, failed, rollbackFailed)
}
