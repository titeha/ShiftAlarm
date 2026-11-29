package ru.titeha.shiftalarm.alarm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A3.4 (R-C4-1/R-C4-2): подтверждённое состояние DE-prefs против «грязной» памяти после commit=false.
 *
 * Модель SharedPreferences: изменение сначала попадает в память, и только успешный `commit()`
 * доносит его до диска. Тесты ниже моделируют ровно эти три состояния — память изменена, диск
 * старый, commit=false — и проверяют, что решения (план для уборки, отметка для throttle) опираются
 * только на подтверждённое значение, в том числе после перезапуска (новый экземпляр = чтение диска).
 */
class ConfirmedDeStateTest {

  private val day = 24L * 60L * 60L * 1000L
  private val now = 1_800_000_000_000L

  // --- PlanWriteState: R-C4-1 ---

  @Test
  fun `план не писали в этом процессе - памяти можно доверять`() {
    // После старта процесса prefs загружены с диска, значит память = диск.
    assertTrue(PlanWriteState().isConfirmed)
  }

  @Test
  fun `подтверждённая запись плана - доверяем`() {
    val state = PlanWriteState()
    state.onWrite(saved = true)
    assertTrue(state.isConfirmed)
  }

  @Test
  fun `неуспешная запись плана - не доверяем до следующей успешной`() {
    val state = PlanWriteState()
    state.onWrite(saved = false)
    assertFalse(state.isConfirmed)
    // Память могла содержать новый план (без T), а на диске остался прежний (с T) — уборка запрещена.
    state.onWrite(saved = true)
    assertTrue(state.isConfirmed)
  }

  @Test
  fun `перезапуск процесса снова даёт доверие к плану с диска`() {
    val before = PlanWriteState()
    before.onWrite(saved = false)
    assertFalse(before.isConfirmed)

    // Новый процесс: состояние не наследуется, prefs загружаются с диска.
    assertTrue(PlanWriteState().isConfirmed)
  }

  // --- ConfirmedStamp: R-C4-2 ---

  @Test
  fun `отметка до первой загрузки берётся с диска`() {
    val stamp = ConfirmedStamp()
    assertNull(stamp.read { null })
    assertEquals(now - day, ConfirmedStamp().read { now - day })
  }

  @Test
  fun `неуспешная запись отметки не двигает подтверждённое значение`() {
    // Диск и память prefs до записи.
    var disk = now - 2 * day
    val memoryDirty = now // память «загрязнена» новым значением при commit=false
    val stamp = ConfirmedStamp()

    assertEquals(disk, stamp.read { disk })
    stamp.onWrite(saved = false, atMillis = memoryDirty)
    assertEquals("подтверждённая отметка не должна стать «грязной»", disk, stamp.read { disk })

    // Составное следствие: следующий запуск остаётся due, повтор уборки случится.
    assertTrue(SkipMaintenance.isDue(stamp.read { disk }, nowMillis = now, intervalMs = day))
  }

  @Test
  fun `успешная запись отметки двигает подтверждённое значение`() {
    var disk = now - 2 * day
    val stamp = ConfirmedStamp()
    assertEquals(disk, stamp.read { disk })

    disk = now
    stamp.onWrite(saved = true, atMillis = now)
    assertEquals(now, stamp.read { disk })
    assertFalse(SkipMaintenance.isDue(stamp.read { disk }, nowMillis = now, intervalMs = day))
  }

  @Test
  fun `после перезапуска отметка читается с диска, а не из грязной памяти`() {
    val before = ConfirmedStamp()
    val disk = now - 2 * day
    before.read { disk }
    before.onWrite(saved = false, atMillis = now)

    // Новый процесс: памяти prefs уже нет, на диске прежнее значение → уборка снова due.
    val after = ConfirmedStamp()
    assertEquals(disk, after.read { disk })
    assertTrue(SkipMaintenance.isDue(after.read { disk }, nowMillis = now, intervalMs = day))
  }

  @Test
  fun `сохранённое значение загружается один раз`() {
    val stamp = ConfirmedStamp()
    var loads = 0
    stamp.read { loads += 1; now }
    stamp.read { loads += 1; now }
    assertEquals(1, loads)
  }
}
