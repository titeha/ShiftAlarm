package ru.titeha.shiftalarm.alarm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A3.3: контракт снятия участника группы, который больше не должен звонить (принятый
 * `CompleteOneShot`), не дожидаясь общего reschedule группы.
 *
 * Проверяются чистые трансформации DE-плана ([withoutBase]) и выбор записи для locked re-arm
 * ([rearmCandidate]): именно они решают, восстановится ли старый one-shot trigger из DE-плана после
 * ребута в залоченном состоянии и останется ли retry-путь у неуспешного повторяющегося участника.
 * Сам вызов `AlarmScheduler.releaseFinishedAlarm` требует Android (`AlarmManager` +
 * SharedPreferences), Robolectric в проекте нет — эта часть проверяется только код-ревью и
 * помечается как непокрытая, а не выдаётся за проверенную unit-тестом.
 */
class OneShotGroupReleaseTest {

  private val ringAt = 1_000_000L
  private val dayMillis = 24 * 60 * 60_000L
  private val graceMs = 30 * 60_000L

  private fun oneShot(id: Long, at: Long) =
    CachedAlarm(alarmId = id, triggerAtMillis = at, label = "one$id", oneShot = true)

  private fun recurring(id: Long, at: Long) =
    CachedAlarm(alarmId = id, triggerAtMillis = at, label = "rec$id", oneShot = false)

  /** DE-план группы: разовый 1 и повторяющийся 2 на одно время + следующее срабатывание 2. */
  private fun groupPlan() = listOf(
    oneShot(1, ringAt),
    recurring(2, ringAt),
    recurring(2, ringAt + dayMillis),
  )

  private fun List<CachedAlarm>.of(alarmId: Long) = filter { it.alarmId == alarmId }

  @Test
  fun `A3-3 завершённый разовый уходит из DE-плана целиком`() {
    val released = withoutBase(groupPlan(), alarmId = 1L)

    assertTrue(released.of(1L).isEmpty())
    assertEquals(
      listOf(recurring(2, ringAt), recurring(2, ringAt + dayMillis)),
      released,
    )
    // Никакой записи разового не осталось — locked re-arm нечего восстанавливать.
    assertNull(rearmCandidate(released.of(1L), emptySet(), ringAt - 10 * 60_000L, graceMs))
  }

  @Test
  fun `A3-3 ребут до звонка не переставляет завершённый разовый и хранит retry-путь группы`() {
    val nowAfterReboot = ringAt - 5 * 60_000L
    val released = withoutBase(groupPlan(), alarmId = 1L)

    // Разовый завершён: locked-путь после ребута не выставляет его старое T.
    assertNull(rearmCandidate(released.of(1L), emptySet(), nowAfterReboot, graceMs))
    // Повторяющийся участник, чей skip НЕ принят (DE-маркера нет), остаётся путём повтора.
    assertEquals(
      recurring(2, ringAt),
      rearmCandidate(released.of(2L), emptySet(), nowAfterReboot, graceMs),
    )
  }

  @Test
  fun `A3-3 маркер завершения защищает T, даже если Room ещё не изменён`() {
    // CP1/CP2: DE-маркер записан, а Room и DE-план ещё старые (смерть процесса или отказ release).
    val plan = groupPlan()
    val markers = listOf(SkippedMarker(alarmId = 1L, triggerAtMillis = ringAt))
    val skipped = skippedPairs(markers)
    val skippedMillis = markers.map { it.triggerAtMillis }.toSet()
    val beforeRing = ringAt - 60_000L

    // Locked reboot: запись исключается из плана и не перевыставляется.
    assertTrue(excludingSkipped(plan, skipped).of(1L).isEmpty())
    assertNull(rearmCandidate(plan.of(1L), skippedMillis, beforeRing, graceMs))
    // Locked firing: маркер совпадает с extra по точной паре (это проверяет handleAlarmLocked).
    assertTrue(markers.any { it.alarmId == 1L && it.triggerAtMillis == ringAt })
    // Пересборка плана при Room ещё enabled не возвращает T.
    assertNull(nextCachedUnskipped(plan, 1L, beforeRing, skippedMillis))
    // И снятое срабатывание не становится ложной карточкой пропуска.
    assertTrue(missedExcludingSkipped(plan, skipped, ringAt + 10 * 60_000L, 90_000L).of(1L).isEmpty())
  }

  @Test
  fun `A3-3 reconcile сверяет с DE-планом по точной паре`() {
    val plan = groupPlan()

    assertTrue((1L to ringAt) in planPairs(plan))
    assertFalse((1L to (ringAt + 60_000L)) in planPairs(plan))
    // Пока пара завершённого разового ещё в плане, осиротевший маркер не удаляется.
    assertEquals(
      ReconcileSkipAction.Skip,
      reconcileSkipDecision(
        marker = SkippedMarker(alarmId = 1L, triggerAtMillis = ringAt),
        alarmExists = false,
        nowMillis = ringAt - 60_000L,
        inDePlan = (1L to ringAt) in planPairs(plan),
      ),
    )
    // После снятия записи из плана маркер уже не нужен.
    assertEquals(
      ReconcileSkipAction.RemoveDeOrphan,
      reconcileSkipDecision(
        marker = SkippedMarker(alarmId = 1L, triggerAtMillis = ringAt),
        alarmExists = false,
        nowMillis = ringAt - 60_000L,
        inDePlan = (1L to ringAt) in planPairs(withoutBase(plan, 1L)),
      ),
    )
  }

  @Test
  fun `A3-3 результат не зависит от порядка участников в группе`() {
    val forward = withoutBase(listOf(oneShot(1, ringAt), recurring(2, ringAt)), alarmId = 1L)
    val reverse = withoutBase(listOf(recurring(2, ringAt), oneShot(1, ringAt)), alarmId = 1L)

    assertEquals(forward, reverse)
    assertEquals(listOf(recurring(2, ringAt)), forward)
  }

  @Test
  fun `A3-3 принятый skip повторяющегося снимает только свой T`() {
    val entries = groupPlan().of(2L)

    assertEquals(
      recurring(2, ringAt + dayMillis),
      rearmCandidate(entries, skippedMillis = setOf(ringAt), nowMillis = ringAt - 60_000L, graceMs = graceMs),
    )
  }

  @Test
  fun `A3-3 снятая запись разового не превращается в ложную карточку пропуска`() {
    val released = withoutBase(groupPlan(), alarmId = 1L)

    val missed = missedExcludingSkipped(
      cache = released,
      skipped = emptySet(),
      nowMillis = ringAt + 10 * 60_000L,
      graceMs = 90_000L,
    )
    assertTrue(missed.of(1L).isEmpty())
  }

  @Test
  fun `A3-3 перевод часов назад не удаляет skip-маркер`() {
    val markers = listOf(SkippedMarker(alarmId = 2L, triggerAtMillis = ringAt))

    // Часы переведены назад: cutoff оказывается РАНЬШЕ маркера — удалять нечего.
    assertEquals(markers, withoutSkippedOlderThan(markers, cutoffMillis = ringAt - 3 * 60 * 60_000L))
    // Контроль: cleanup всё-таки удаляет строго прошедшее (функция не «ничего не делает»).
    assertTrue(withoutSkippedOlderThan(markers, cutoffMillis = ringAt + 1).isEmpty())
    // Пока маркер жив, а T выглядит будущим из-за отката часов, T всё равно пропускается.
    assertEquals(
      recurring(2, ringAt + dayMillis),
      rearmCandidate(
        entries = groupPlan().of(2L),
        skippedMillis = setOf(ringAt),
        nowMillis = ringAt - 2 * 60 * 60_000L,
        graceMs = graceMs,
      ),
    )
  }
}
