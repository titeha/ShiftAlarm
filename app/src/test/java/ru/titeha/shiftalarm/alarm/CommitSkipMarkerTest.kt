package ru.titeha.shiftalarm.alarm

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P2 (1.2.0): общее правило «записать DE-маркер, при заполненной ёмкости сделать одну внеплановую
 * уборку и один повтор». Одно правило для действия из плашки (PreRing) и из списка: отказ диска не
 * превращается в цикл «уборка → повтор», а успех после уборки не теряется.
 */
class CommitSkipMarkerTest {

  private class Fake(
    var results: MutableList<MarkerAddResult> = mutableListOf(),
  ) {
    val adds = mutableListOf<MarkerAddResult>()
    var maintenanceCalls = 0
    var lastOutcome: MaintenanceOutcome? = null

    fun add(): MarkerAddResult {
      val result = if (results.isNotEmpty()) results.removeAt(0) else MarkerAddResult.Added
      adds += result
      return result
    }

    suspend fun maintenance(): MaintenanceOutcome {
      maintenanceCalls += 1
      return MaintenanceOutcome.Cleaned
    }
  }

  @Test
  fun `принятый маркер не запускает уборку`() = runBlocking {
    val fake = Fake(mutableListOf(MarkerAddResult.Added))

    val result = commitSkipMarker(
      add = fake::add,
      maintenance = fake::maintenance,
      onMaintenance = { fake.lastOutcome = it },
    )

    assertEquals(MarkerAddResult.Added, result)
    assertEquals(1, fake.adds.size)
    assertEquals(0, fake.maintenanceCalls)
  }

  @Test
  fun `заполненная ёмкость лечится одной уборкой и одним повтором`() = runBlocking {
    val fake = Fake(
      mutableListOf(MarkerAddResult.LimitReached, MarkerAddResult.Added),
    )

    val result = commitSkipMarker(
      add = fake::add,
      maintenance = fake::maintenance,
      onMaintenance = { fake.lastOutcome = it },
    )

    assertEquals(MarkerAddResult.Added, result)
    assertEquals(
      listOf(MarkerAddResult.LimitReached, MarkerAddResult.Added),
      fake.adds,
    )
    assertEquals(1, fake.maintenanceCalls)
    assertEquals(MaintenanceOutcome.Cleaned, fake.lastOutcome)
  }

  @Test
  fun `после уборки отказ возвращается как отказ без второй уборки`() = runBlocking {
    val fake = Fake(
      mutableListOf(MarkerAddResult.LimitReached, MarkerAddResult.LimitReached),
    )

    val result = commitSkipMarker(
      add = fake::add,
      maintenance = fake::maintenance,
      onMaintenance = { fake.lastOutcome = it },
    )

    assertEquals(MarkerAddResult.LimitReached, result)
    assertEquals(2, fake.adds.size)
    assertEquals(1, fake.maintenanceCalls)
  }

  @Test
  fun `ошибка записи не лечится уборкой`() = runBlocking {
    val fake = Fake(mutableListOf(MarkerAddResult.WriteFailed))

    val result = commitSkipMarker(
      add = fake::add,
      maintenance = fake::maintenance,
      onMaintenance = { fake.lastOutcome = it },
    )

    assertEquals(MarkerAddResult.WriteFailed, result)
    assertEquals(1, fake.adds.size)
    assertEquals(0, fake.maintenanceCalls)
    assertTrue(fake.lastOutcome == null)
  }
}
