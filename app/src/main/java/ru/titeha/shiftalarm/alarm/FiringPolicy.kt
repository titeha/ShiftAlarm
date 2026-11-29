package ru.titeha.shiftalarm.alarm

/**
 * A3.4 (C1/C2): единое правило актуальности срабатывания.
 *
 * Одно окно [FRESHNESS_WINDOW_MS] применяется **одинаково** к unlocked- и locked-путям доставки и
 * одновременно служит границей безопасной очистки DE-маркеров: маркер можно удалять только когда
 * `T + W <= now`, иначе снятое пользователем срабатывание могло бы прозвонить после удаления маркера
 * (контракт: `.agent/tasks/prering-skip-current-ring/A3.4-report.md`, §3–§4).
 *
 * Граница включительна в сторону «истекло»: `T + W == now` — уже истёкшее срабатывание (D3), и это
 * же значение разрешает очистку маркера (одно сравнение на обеих сторонах).
 *
 * Чистая логика без Android — покрыта unit-тестами.
 */
object FiringPolicy {
  /**
   * W — допустимое опоздание срабатывания (мс). 30 минут — существовавший грейс locked-пути
   * (`handleAlarmLocked`) и locked-rearm (`reArmFromCache`); с A3.4 то же окно действует для
   * unlocked-пути и для очистки маркеров.
   */
  const val FRESHNESS_WINDOW_MS = 30L * 60L * 1000L

  /**
   * Истекло ли срабатывание с идентичностью [identityMillis] в момент [nowMillis].
   *
   * К legacy-intent'ам (нет времени в extra: `-1`) и к «неизвестной» идентичности (`<= 0`) не
   * применяется: это «не знаем», а не «истекло» — решение по ним принимает вызывающий код.
   */
  fun isExpired(
    identityMillis: Long,
    nowMillis: Long,
    windowMs: Long = FRESHNESS_WINDOW_MS,
  ): Boolean = identityMillis > 0 && identityMillis + windowMs <= nowMillis

  /**
   * A3.4 (D2): подтверждает ли текущий DE-план, что срабатывание [identityMillis] ещё ожидается.
   *
   * Пустой (или нечитаемый/повреждённый — тоже пустой после декодирования) план означает «не знаем»
   * и трактуется fail-open: сбой device-protected кэша не должен глушить настоящий звонок.
   * Непустой план, в котором у будильника нет записи или запись с другим временем, означает
   * отменённое/снятое срабатывание (будильник удалён, выключен или расписание пересобрано).
   */
  fun planAdmits(plan: List<CachedAlarm>, alarmId: Long, identityMillis: Long): Boolean {
    if (plan.isEmpty()) return true
    return plan.any { it.alarmId == alarmId && it.triggerAtMillis == identityMillis }
  }

  /**
   * A3.4 (C1 §3.2): момент доставки для записи, перевыставляемой из кэша. Просроченная в пределах
   * окна запись ставится «на сейчас», но идентичность события не меняется — в extra по-прежнему
   * уходит исходный [entryMillis], иначе маркер на T не совпадёт и locked-ветка прозвонит.
   */
  fun rearmDeliveryMillis(entryMillis: Long, nowMillis: Long): Long =
    maxOf(entryMillis, nowMillis)
}
