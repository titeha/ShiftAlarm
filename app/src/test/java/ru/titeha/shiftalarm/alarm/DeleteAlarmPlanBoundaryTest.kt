package ru.titeha.shiftalarm.alarm

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * D5.3/F2: удаление не должно проигрывать гонку конкурентной пересборке DE-плана.
 *
 * `refreshDirectBootCache` держит границу (`PLAN_MUTEX`) от чтения CE до записи `cache_v1`.
 * Тест детерминированно проигрывает interleaving «снимок refresh → пауза → запись плана»
 * вместе с удалением:
 *
 * - с координацией ([deleteAlarmCoordinated] под тем же `Mutex`) удаление ждёт запись устаревшего
 *   плана и затем вычищает id — конечный план без удалённого id, соседи целы;
 * - контрольный прогон без координации воспроизводит дефект: устаревшая пересборка возвращает
 *   удалённый id в план (именно этого не хватало в 787260b).
 *
 * Это тест seam-контракта на реальном `kotlinx.coroutines.sync.Mutex`, а **не** Android-тест:
 * `PLAN_MUTEX`/`refreshDirectBootCache`/`AlarmManager` на JVM не исполняются.
 */
class DeleteAlarmPlanBoundaryTest {

  private data class PlanState(
    val ceAlarms: MutableSet<Long>,
    var plan: List<Long>,
  )

  /**
   * «Пересборка»: снимок CE под границей, пауза на [releaseWrite], запись устаревшего снимка.
   */
  private fun CoroutineScope.startRefresh(
    mutex: Mutex,
    state: PlanState,
    snapshotTaken: CompletableDeferred<Unit>,
    releaseWrite: CompletableDeferred<Unit>,
  ) = launch {
    mutex.withLock {
      val snapshot = state.ceAlarms.toList()
      snapshotTaken.complete(Unit)
      releaseWrite.await()
      state.plan = snapshot
    }
  }

  @Test
  fun `удаление ждёт границу плана и вычищает id после устаревшей записи`() = runBlocking {
    val mutex = Mutex()
    val state = PlanState(ceAlarms = mutableSetOf(1L, 2L), plan = listOf(1L, 2L))
    val snapshotTaken = CompletableDeferred<Unit>()
    val releaseWrite = CompletableDeferred<Unit>()

    val refresh = startRefresh(mutex, state, snapshotTaken, releaseWrite)
    snapshotTaken.await()

    var signalsCancelled = false
    val deleteStarted = CompletableDeferred<Unit>()
    val delete = launch {
      deleteStarted.complete(Unit)
      deleteAlarmCoordinated(
        planMutex = mutex,
        removeFromDePlan = {
          state.plan = state.plan.filterNot { it == 2L }
          true
        },
        cancelSignals = { signalsCancelled = true },
        deleteRecord = { state.ceAlarms.remove(2L) },
      )
    }
    deleteStarted.await()
    repeat(10) { yield() }

    // Удаление не может войти в границу, пока пересборка держит замок.
    assertFalse(delete.isCompleted)
    assertTrue(state.plan.contains(2L))     // устаревший снимок ещё не записан
    assertFalse(signalsCancelled)

    releaseWrite.complete(Unit)
    delete.join()
    refresh.join()

    // Устаревшая запись плана произошла ДО удаления, поэтому id вычищен из конечного плана.
    assertEquals(listOf(1L), state.plan)
    assertEquals(setOf(1L), state.ceAlarms)
    assertTrue(signalsCancelled)
  }

  @Test
  fun `контроль без границы плана - удалённый id возвращается пересборкой`() = runBlocking {
    val state = PlanState(ceAlarms = mutableSetOf(1L, 2L), plan = listOf(1L, 2L))
    val snapshotTaken = CompletableDeferred<Unit>()
    val releaseWrite = CompletableDeferred<Unit>()

    // «Refresh» без общей границы: снимок, затем пауза, затем запись.
    val refresh = launch {
      val snapshot = state.ceAlarms.toList()
      snapshotTaken.complete(Unit)
      releaseWrite.await()
      state.plan = snapshot
    }
    snapshotTaken.await()

    // Удаление без координации успевает выполниться внутри окна пересборки.
    val released = deleteAlarmOutcome(
      removeFromDePlan = {
        state.plan = state.plan.filterNot { it == 2L }
        true
      },
      cancelSignals = {},
    )
    state.ceAlarms.remove(2L)
    assertEquals(DeleteAlarmOutcome.Released, released)
    assertEquals(listOf(1L), state.plan)

    releaseWrite.complete(Unit)
    refresh.join()

    // Дефект F2: устаревшая пересборка вернула удалённый id в план.
    assertEquals(listOf(1L, 2L), state.plan)
    assertEquals(setOf(1L), state.ceAlarms)
  }

  @Test
  fun `отказ DE-записи под границей не снимает сигналы и не удаляет CE`() = runBlocking {
    val mutex = Mutex()
    val state = PlanState(ceAlarms = mutableSetOf(1L, 2L), plan = listOf(1L, 2L))
    var signalsCancelled = false

    val released = deleteAlarmCoordinated(
      planMutex = mutex,
      removeFromDePlan = { false },
      cancelSignals = { signalsCancelled = true },
      deleteRecord = { state.ceAlarms.remove(2L) },
    )

    assertFalse(released)
    assertFalse(signalsCancelled)
    assertEquals(setOf(1L, 2L), state.ceAlarms)
    assertEquals(listOf(1L, 2L), state.plan)
  }
}
