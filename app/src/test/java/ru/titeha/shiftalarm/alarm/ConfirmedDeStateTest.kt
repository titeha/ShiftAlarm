package ru.titeha.shiftalarm.alarm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A3.4 (R-C4-1): подтверждённое состояние DE-prefs против «грязной» памяти после commit=false.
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
}
