package ru.titeha.shiftalarm.alarm

import ru.titeha.shiftalarm.data.AlarmEntity
import ru.titeha.shiftalarm.data.AlarmPeriod
import ru.titeha.shiftalarm.schedule.AlarmInstant
import ru.titeha.shiftalarm.schedule.AlarmTimes
import ru.titeha.shiftalarm.schedule.CountryProfile
import ru.titeha.shiftalarm.schedule.ScheduleOverrides
import ru.titeha.shiftalarm.schedule.WorkWeek
import java.time.Duration
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import kotlin.math.abs

/**
 * Проверяет, можно ли запускать звонок по пришедшему alarm-intent.
 *
 * AlarmManager может доставить устаревший PendingIntent: например, если пользователь
 * изменил время будильника, выключил будильник или запись уже была удалена.
 *
 * Валидатор не запускает сервис и не обращается к Android API. Это чистая логика,
 * которую можно покрывать обычными unit-тестами.
 */
object AlarmFireValidator {
  const val MISSING_TRIGGER_AT_MILLIS: Long = -1L

  /**
   * Допуск актуальности срабатывания. AUD-17 (BKL1): это же значение — окно объединения
   * совпадающих звонков в группу ([ringGroupCanJoin]), чтобы не вводить третью константу.
   */
  internal val DefaultTolerance: Duration = Duration.ofMinutes(1)

  /**
   * true — звонок соответствует текущему состоянию будильника и его можно запускать.
   *
   * [scheduledTriggerAtMillis] — время срабатывания, которое было записано в PendingIntent
   * в момент планирования. Если его нет, считаем intent старым форматом и разрешаем звонок
   * только для включённого будильника.
   *
   * [globalWeek] — глобальная рабочая неделя пользователя (TC03): та же, с которой будильник
   * планировался. По умолчанию — стандартная неделя страны (сохраняет прежнее поведение).
   *
   * [skippedMillis] — срабатывания (epoch millis), помеченные пропущенными через PreRing
   * (`repo.addSkipped`). Если пришедшее срабатывание [scheduledTriggerAtMillis] совпадает с
   * запомненным пропуском — звонок отклоняем НЕЗАВИСИМО от пересчёта [AlarmTimes.next] (иначе
   * гонка «skip записан, firing доставлен до cancel» всё ещё прозвонит). Сверка точная: и
   * запись skip, и firing несут одно и то же время звонка, посчитанное одним движком. По
   * умолчанию пусто (сохраняет прежнее поведение).
   *
   * A3.4 (C2): [nowMillis] — текущее время; срабатывание старше окна
   * [FiringPolicy.FRESHNESS_WINDOW_MS] от своей идентичности отклоняется как истекшее. Это же
   * окно действует в locked-пути и служит границей безопасной очистки маркеров, поэтому здесь
   * нельзя заменять его на «время доставки» или на «прошло 30 минут от now».
   */
  fun shouldStartRinging(
    alarm: AlarmEntity,
    periods: List<AlarmPeriod>,
    overrides: List<ScheduleOverrides.DayOverride>,
    scheduledTriggerAtMillis: Long,
    nowMillis: Long,
    zoneId: ZoneId = ZoneId.systemDefault(),
    tolerance: Duration = DefaultTolerance,
    globalWeek: WorkWeek = CountryProfile.RU.standardWeek,
    skippedMillis: Set<Long> = emptySet()
  ): Boolean {
    if (!alarm.enabled) {
      return false
    }

    if (scheduledTriggerAtMillis == MISSING_TRIGGER_AT_MILLIS) {
      return true
    }

    if (scheduledTriggerAtMillis <= 0L) {
      return false
    }

    // A2: явный барьер на пути звонка — пропущенное из плашки срабатывание не звонит, даже если
    // AlarmTimes.next всё ещё считает его ближайшим (skip уже записан, а системный firing ещё не
    // отменён). Сверка идёт по точному epoch-времени звонка — так же, как в skip-store и DE-плане.
    if (scheduledTriggerAtMillis in skippedMillis) {
      return false
    }

    // A3.4 (C2): единое окно актуальности — то же, что в locked-пути и в очистке маркеров.
    // Без него поздняя доставка старого срабатывания проходит identity-проверку ниже: расписание
    // всё ещё считает своё прошлое T своим срабатыванием (`next(from = T − tolerance) == T`)
    // — это identity, а не свежесть.
    if (FiringPolicy.isExpired(scheduledTriggerAtMillis, nowMillis)) {
      return false
    }

    val scheduledAt = LocalDateTime.ofInstant(
      Instant.ofEpochMilli(scheduledTriggerAtMillis),
      zoneId
    )

    /*
     * AlarmTimes.next ищет ближайшее срабатывание строго после from.
     * Поэтому считаем ожидаемое срабатывание от точки чуть раньше планового времени.
     */
    val expected = AlarmTimes.next(
      alarm = alarm,
      periods = periods,
      overrides = overrides,
      from = scheduledAt.minus(tolerance),
      globalWeek = globalWeek,
      zone = zoneId
    ) ?: return false

    val differenceMillis = abs(
      AlarmInstant.epochMilli(expected, zoneId) - scheduledTriggerAtMillis
    )

    return differenceMillis <= tolerance.toMillis()
  }
}