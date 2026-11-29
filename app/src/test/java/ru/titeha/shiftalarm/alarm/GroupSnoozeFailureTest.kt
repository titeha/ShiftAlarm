package ru.titeha.shiftalarm.alarm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A5: групповая попытка снуза — «всё или ничего» для группы звонка.
 *
 * Проверяется чистая оркестрация ([attemptGroupSnooze]) и решение ([groupSnoozeDecision]):
 * попытка идёт КАЖДОМУ участнику (прежнее `group.all { … }` останавливалось на первом отказе),
 * а частичный отказ возвращает список участников для отката. Сам откат (отмена системного снуза
 * и восстановление сессии) — Android-слой, здесь только его вход.
 */
class GroupSnoozeFailureTest {

  private fun decision(vararg results: Boolean): GroupSnoozeDecision =
    groupSnoozeDecision(
      memberIds = results.indices.map { it.toLong() + 1 },
      attemptResults = results.toList(),
    )

  @Test
  fun `все участники отложены - сигнал можно глушить`() {
    assertEquals(GroupSnoozeDecision.StopRinging, decision(true, true, true))
  }

  @Test
  fun `отказ у второго участника - откат всей группы`() {
    val result = decision(true, false, true)

    assertTrue(result is GroupSnoozeDecision.RollBack)
    assertEquals(listOf(2L), (result as GroupSnoozeDecision.RollBack).failedIds)
  }

  @Test
  fun `полный отказ тоже откатывает группу согласованно`() {
    val result = decision(false, false)

    assertEquals(
      GroupSnoozeDecision.RollBack(listOf(1L, 2L)),
      result
    )
  }

  @Test
  fun `попытка идёт каждому участнику даже после отказа`() {
    val members = listOf(10L, 20L, 30L)
    val attempted = mutableListOf<Long>()

    val result = attemptGroupSnooze(
      members = members,
      alarmIdOf = { it },
      attempt = { id ->
        attempted += id
        id != 20L
      },
    )

    // Прежний `all { … }` остановился бы на 20 и не тронул 30.
    assertEquals(listOf(10L, 20L, 30L), attempted)
    assertEquals(GroupSnoozeDecision.RollBack(listOf(20L)), result)
  }

  @Test
  fun `успешная группа опрашивается целиком и останавливает сигнал`() {
    val attempted = mutableListOf<Long>()

    val result = attemptGroupSnooze(
      members = listOf(1L, 2L),
      alarmIdOf = { it },
      attempt = { id -> attempted += id; true },
    )

    assertEquals(listOf(1L, 2L), attempted)
    assertEquals(GroupSnoozeDecision.StopRinging, result)
  }

  @Test
  fun `пустая группа не глушит сигнал`() {
    assertEquals(GroupSnoozeDecision.RollBack(emptyList()), decision())
    assertEquals(
      GroupSnoozeDecision.RollBack(emptyList()),
      attemptGroupSnooze(emptyList<Long>(), { it }, { true })
    )
  }

  @Test
  fun `отличающиеся размеры списков - ошибка вызывающего кода`() {
    try {
      groupSnoozeDecision(memberIds = listOf(1L, 2L), attemptResults = listOf(true))
      throw AssertionError("Ожидалось исключение о несовпадении размеров")
    } catch (_: IllegalArgumentException) {
      // Ожидаемо: параллельные списки обязаны совпадать.
    }
  }
}
