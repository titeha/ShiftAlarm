package ru.titeha.shiftalarm.alarm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * D5.3/F1: «в памяти ничего не изменилось» не означает «на диске записи нет».
 *
 * `SharedPreferences.commit() == false` уже меняет память: чтение возвращает план без записи, хотя
 * на диске она осталась. Тест моделирует **грязную память после failed write** и вызывает реальный
 * seam политики [removeAllOutcome] (тот, который использует `DirectBootAlarmStore.removeAll`),
 * а не только чистую трансформацию `withoutBase`.
 *
 * Android-часть (сам `SharedPreferences`/`commit`) этими тестами не покрывается — модель ниже
 * воспроизводит его документированную семантику «память меняется до диска».
 */
class DePlanRemovalTest {

  private fun entry(id: Long, at: Long) =
    CachedAlarm(alarmId = id, triggerAtMillis = at, label = "alarm$id")

  /**
   * Модель device-protected prefs: память/диск и подтверждённость последней записи
   * (как `PlanWriteState`): при отказе `commit` память уже новая, диск — прежний.
   */
  private class PrefsModel(
    memory: List<CachedAlarm>,
    disk: List<CachedAlarm>,
  ) {
    var memory: List<CachedAlarm> = memory
    var disk: List<CachedAlarm> = disk
    var confirmed: Boolean = true
    var failWrite: Boolean = false
    var persistCalls = 0

    fun persist(next: List<CachedAlarm>): Boolean {
      persistCalls++
      memory = next
      if (failWrite) {
        confirmed = false
        return false
      }
      disk = next
      confirmed = true
      return true
    }

    fun removeAll(alarmId: Long): Boolean =
      removeAllOutcome(
        before = memory,
        planConfirmed = confirmed,
        persist = ::persist,
        alarmId = alarmId,
      )
  }

  @Test
  fun `грязная память после commit=false не даёт ложного успеха на повторе`() {
    val prefs = PrefsModel(
      memory = listOf(entry(1, 100), entry(2, 200)),
      disk = listOf(entry(1, 100), entry(2, 200)),
    )
    prefs.failWrite = true

    // Первая попытка: запись не подтверждена, диск не изменился.
    assertFalse(prefs.removeAll(alarmId = 2L))
    assertTrue(prefs.memory.none { it.alarmId == 2L })   // «грязная» память
    assertTrue(prefs.disk.any { it.alarmId == 2L })      // на диске запись осталась
    assertFalse(prefs.confirmed)

    // Повтор при всё ещё неподтверждённом плане: изменений в памяти нет, но успех выдавать нельзя.
    prefs.failWrite = false
    assertFalse(prefs.removeAll(alarmId = 2L))
    assertTrue(prefs.disk.any { it.alarmId == 2L })

    // Контроль: политика 787260b («нет изменений в памяти → true») на этом же входе даёт ложный
    // успех — значит тест различает дефект F1 и исправление, а не просто повторяет реализацию.
    val legacyPolicy = { before: List<CachedAlarm>, persist: (List<CachedAlarm>) -> Boolean ->
      val after = before.filterNot { it.alarmId == 2L }
      if (after == before) true else persist(after)
    }
    assertTrue(legacyPolicy(prefs.memory, prefs::persist))
  }

  @Test
  fun `после подтверждённой пересборки плана повтор удаляет запись`() {
    val prefs = PrefsModel(
      memory = listOf(entry(1, 100), entry(2, 200)),
      disk = listOf(entry(1, 100), entry(2, 200)),
    )
    prefs.failWrite = true
    assertFalse(prefs.removeAll(alarmId = 2L))

    // Пересборка плана (refreshDirectBootCache) подтвердилась: память = диск.
    prefs.failWrite = false
    assertTrue(prefs.persist(prefs.memory))
    assertTrue(prefs.confirmed)

    assertTrue(prefs.removeAll(alarmId = 2L))
    assertTrue(prefs.disk.none { it.alarmId == 2L })
    assertEquals(listOf(entry(1, 100)), prefs.disk)
  }

  @Test
  fun `обычное удаление пишет план без id и сохраняет соседей`() {
    val prefs = PrefsModel(
      memory = listOf(entry(1, 100), entry(2, 200), entry(2, 300), entry(3, 400)),
      disk = listOf(entry(1, 100), entry(2, 200), entry(2, 300), entry(3, 400)),
    )

    assertTrue(prefs.removeAll(alarmId = 2L))

    assertEquals(listOf(entry(1, 100), entry(3, 400)), prefs.disk)
    assertEquals(1, prefs.persistCalls)
  }

  @Test
  fun `отказ записи при реальном изменении возвращает false`() {
    val prefs = PrefsModel(
      memory = listOf(entry(1, 100), entry(2, 200)),
      disk = listOf(entry(1, 100), entry(2, 200)),
    )
    prefs.failWrite = true

    assertFalse(prefs.removeAll(alarmId = 2L))
    assertEquals(listOf(entry(1, 100), entry(2, 200)), prefs.disk)
  }

  @Test
  fun `подтверждённый план без записи - успех без лишней записи`() {
    var persistCalls = 0

    val removed = removeAllOutcome(
      before = listOf(entry(1, 100)),
      planConfirmed = true,
      persist = { persistCalls++; true },
      alarmId = 2L,
    )

    assertTrue(removed)
    assertEquals(0, persistCalls)
  }

  @Test
  fun `неподтверждённый план без записи в памяти - отказ`() {
    var persistCalls = 0

    val removed = removeAllOutcome(
      before = listOf(entry(1, 100)),
      planConfirmed = false,
      persist = { persistCalls++; true },
      alarmId = 2L,
    )

    assertFalse(removed)
    assertEquals(0, persistCalls)
  }
}
