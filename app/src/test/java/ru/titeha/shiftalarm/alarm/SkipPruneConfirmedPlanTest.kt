package ru.titeha.shiftalarm.alarm

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A3.4 (F-C5-1): регрессия на гонку «planConfirmed прочитан → suspend-чтение Room → prune».
 *
 * Проверяется тот же финальный гейт, который вызывает production `DirectBootAlarmStore.pruneSkipped`
 * — [pruneSkipMarkers]. Без проверки подтверждённости плана внутри этого гейта первый тест падает:
 * D2-guard удаляется по плану, изменённому в памяти после `commit=false` (на диске пара ещё есть).
 */
class SkipPruneConfirmedPlanTest {

    private val now = 1_800_000_000_000L
    private val window = FiringPolicy.FRESHNESS_WINDOW_MS
    private val expired = now - window - 60_000L
    private val alarmId = 1L
    private val guardMarker = SkippedMarker(alarmId, expired)

    /** Лямбда не должна вызываться: тип `Nothing` подходит для любого ожидаемого результата. */
    private fun shouldNotHappen(message: String): Nothing = throw AssertionError(message)

    // --- сквозной порядок maintenance: подтверждён → suspend → грязная запись → prune ---

    @Test
    fun `failed plan write during parent read cancels prune and keeps guard marker`() = runBlocking {
        val planState = PlanWriteState()
        var markers = listOf(guardMarker)
        // На диске пара ещё в плане (guard D2), после неудачной записи в памяти её уже нет.
        var planPairsInMemory: Set<Pair<Long, Long>> = setOf(alarmId to expired)
        var persistCalls = 0
        var stampCalls = 0

        val outcome = runMaintenance(
            nowMillis = now,
            stampMillis = null,
            // 1-2) первоначальная проверка: план подтверждён, уборка разрешена.
            planConfirmed = planState.isConfirmed,
            readParentIds = {
                // 3) конкурентный receiver пишет план без пары и получает commit=false:
                //    память без T, диск с T, planState=false.
                planPairsInMemory = emptySet()
                planState.onWrite(saved = false)
                setOf(alarmId)
            },
            pruneMarkers = { parentIds ->
                // 4) финальный гейт production prune — под store LOCK: подтверждённость читается заново.
                pruneSkipMarkers(
                    planConfirmed = planState.isConfirmed,
                    readMarkers = { markers },
                    readPlanPairs = { planPairsInMemory },
                    existingAlarmIds = parentIds,
                    nowMillis = now,
                    persist = { next ->
                        persistCalls += 1
                        markers = next
                        true
                    },
                ).status.isClean
            },
            writeStamp = {
                stampCalls += 1
                true
            },
        )

        assertEquals(MaintenanceOutcome.MarkerWriteFailed, outcome)
        assertEquals("guard-маркер должен остаться", listOf(guardMarker), markers)
        assertEquals("уборка не должна пытаться что-то записать", 0, persistCalls)
        assertEquals("отметка успешной уборки не пишется", 0, stampCalls)
    }

    // --- финальный гейт сам по себе ---

    @Test
    fun `unconfirmed plan neither reads plan and markers nor writes`() {
        val result = pruneSkipMarkers(
            planConfirmed = false,
            readMarkers = { shouldNotHappen("маркеры не должны читаться при неподтверждённом плане") },
            readPlanPairs = { shouldNotHappen("план не должен читаться при неподтверждённом плане") },
            existingAlarmIds = setOf(alarmId),
            nowMillis = now,
            persist = { shouldNotHappen("запись не должна выполняться при неподтверждённом плане") },
        )

        assertEquals(SkipPruneStatus.PlanNotConfirmed, result.status)
        assertFalse(result.status.isClean)
    }

    @Test
    fun `confirmed plan removes expired marker outside the plan`() {
        var persisted: List<SkippedMarker>? = null
        val result = pruneSkipMarkers(
            planConfirmed = true,
            readMarkers = { listOf(guardMarker) },
            readPlanPairs = { emptySet() },
            existingAlarmIds = setOf(alarmId),
            nowMillis = now,
            persist = { next ->
                persisted = next
                true
            },
        )

        assertEquals(SkipPruneStatus.Saved, result.status)
        assertEquals(1, result.removedCount)
        assertEquals(emptyList<SkippedMarker>(), persisted)
        assertTrue(result.status.isClean)
    }

    @Test
    fun `confirmed plan keeps marker whose pair is still in the plan`() {
        val result = pruneSkipMarkers(
            planConfirmed = true,
            readMarkers = { listOf(guardMarker) },
            readPlanPairs = { setOf(alarmId to expired) },
            existingAlarmIds = setOf(alarmId),
            nowMillis = now,
            persist = { shouldNotHappen("guard-маркер удалять нельзя") },
        )

        assertEquals(SkipPruneStatus.NothingToRemove, result.status)
        assertTrue(result.status.isClean)
    }

    @Test
    fun `pruning is allowed again after the next confirmed plan write`() {
        val planState = PlanWriteState()
        planState.onWrite(saved = false)
        assertFalse(
            pruneSkipMarkers(
                planConfirmed = planState.isConfirmed,
                readMarkers = { listOf(guardMarker) },
                readPlanPairs = { emptySet() },
                existingAlarmIds = setOf(alarmId),
                nowMillis = now,
                persist = { shouldNotHappen("уборка запрещена при неподтверждённом плане") },
            ).status.isClean,
        )

        planState.onWrite(saved = true)
        val after = pruneSkipMarkers(
            planConfirmed = planState.isConfirmed,
            readMarkers = { listOf(guardMarker) },
            readPlanPairs = { emptySet() },
            existingAlarmIds = setOf(alarmId),
            nowMillis = now,
            persist = { true },
        )
        assertEquals(SkipPruneStatus.Saved, after.status)
    }

    @Test
    fun `nothing to prune is a successful cleanup without plan read`() {
        val result = pruneSkipMarkers(
            planConfirmed = true,
            readMarkers = { emptyList() },
            readPlanPairs = { shouldNotHappen("план не нужен, если маркеров нет") },
            existingAlarmIds = emptySet(),
            nowMillis = now,
            persist = { shouldNotHappen("писать нечего") },
        )

        assertEquals(SkipPruneStatus.NothingToRemove, result.status)
        assertTrue(result.status.isClean)
    }

    @Test
    fun `unconfirmed marker write is not a success`() {
        val result = pruneSkipMarkers(
            planConfirmed = true,
            readMarkers = { listOf(guardMarker) },
            readPlanPairs = { emptySet() },
            existingAlarmIds = setOf(alarmId),
            nowMillis = now,
            persist = { false },
        )

        assertEquals(SkipPruneStatus.WriteFailed, result.status)
        assertFalse(result.status.isClean)
    }
}
