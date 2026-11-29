package ru.titeha.shiftalarm.alarm

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.titeha.shiftalarm.data.AlarmEntity
import java.time.LocalDateTime
import java.time.ZoneId

class AlarmFireValidatorTest {
  private val zoneId: ZoneId = ZoneId.of("UTC")

  @Test
  fun `включённый разовый будильник с актуальным временем можно запускать`() {
    val triggerAt = LocalDateTime.of(2026, 6, 24, 7, 0)
    val alarm = weeklyAlarm(hour = 7, minute = 0, enabled = true)

    val result = AlarmFireValidator.shouldStartRinging(
      alarm = alarm,
      periods = emptyList(),
      overrides = emptyList(),
      scheduledTriggerAtMillis = millis(triggerAt),
      nowMillis = millis(triggerAt),
      zoneId = zoneId
    )

    assertTrue(result)
  }

  @Test
  fun `выключенный будильник нельзя запускать`() {
    val triggerAt = LocalDateTime.of(2026, 6, 24, 7, 0)
    val alarm = weeklyAlarm(hour = 7, minute = 0, enabled = false)

    val result = AlarmFireValidator.shouldStartRinging(
      alarm = alarm,
      periods = emptyList(),
      overrides = emptyList(),
      scheduledTriggerAtMillis = millis(triggerAt),
      nowMillis = millis(triggerAt),
      zoneId = zoneId
    )

    assertFalse(result)
  }

  @Test
  fun `устаревшее время срабатывания нельзя запускать`() {
    val oldTriggerAt = LocalDateTime.of(2026, 6, 24, 7, 0)

    /*
     * Будильник уже изменён на 08:00, но в старом PendingIntent осталось 07:00.
     * Такой intent не должен запускать звонок.
     */
    val alarm = weeklyAlarm(hour = 8, minute = 0, enabled = true)

    val result = AlarmFireValidator.shouldStartRinging(
      alarm = alarm,
      periods = emptyList(),
      overrides = emptyList(),
      scheduledTriggerAtMillis = millis(oldTriggerAt),
      nowMillis = millis(oldTriggerAt),
      zoneId = zoneId
    )

    assertFalse(result)
  }

  @Test
  fun `intent старого формата без времени разрешён для включённого будильника`() {
    val alarm = weeklyAlarm(hour = 7, minute = 0, enabled = true)

    val result = AlarmFireValidator.shouldStartRinging(
      alarm = alarm,
      periods = emptyList(),
      overrides = emptyList(),
      scheduledTriggerAtMillis = AlarmFireValidator.MISSING_TRIGGER_AT_MILLIS,
      nowMillis = millis(LocalDateTime.of(2026, 6, 24, 7, 0)),
      zoneId = zoneId
    )

    assertTrue(result)
  }

  @Test
  fun `intent старого формата без времени запрещён для выключенного будильника`() {
    val alarm = weeklyAlarm(hour = 7, minute = 0, enabled = false)

    val result = AlarmFireValidator.shouldStartRinging(
      alarm = alarm,
      periods = emptyList(),
      overrides = emptyList(),
      scheduledTriggerAtMillis = AlarmFireValidator.MISSING_TRIGGER_AT_MILLIS,
      nowMillis = millis(LocalDateTime.of(2026, 6, 24, 7, 0)),
      zoneId = zoneId
    )

    assertFalse(result)
  }

  // --- A3.4 (C2): единое окно актуальности ---

  private fun ringing(
    scheduledTriggerAtMillis: Long,
    nowMillis: Long,
    enabled: Boolean = true,
  ): Boolean = AlarmFireValidator.shouldStartRinging(
    alarm = weeklyAlarm(hour = 7, minute = 0, enabled = enabled),
    periods = emptyList(),
    overrides = emptyList(),
    scheduledTriggerAtMillis = scheduledTriggerAtMillis,
    nowMillis = nowMillis,
    zoneId = zoneId
  )

  @Test
  fun `A3-4 опоздание в пределах окна звонит`() {
    val triggerAt = millis(LocalDateTime.of(2026, 6, 24, 7, 0))
    assertTrue(ringing(triggerAt, nowMillis = triggerAt))
    assertTrue(ringing(triggerAt, nowMillis = triggerAt + 5 * 60_000L))
    assertTrue(ringing(triggerAt, nowMillis = triggerAt + FiringPolicy.FRESHNESS_WINDOW_MS - 1))
  }

  @Test
  fun `A3-4 граница окна и опоздание сверх окна отклоняются`() {
    val triggerAt = millis(LocalDateTime.of(2026, 6, 24, 7, 0))
    // D3: T + W == now — уже истекшее срабатывание (то же сравнение, что разрешает очистку маркера).
    assertFalse(ringing(triggerAt, nowMillis = triggerAt + FiringPolicy.FRESHNESS_WINDOW_MS))
    assertFalse(ringing(triggerAt, nowMillis = triggerAt + FiringPolicy.FRESHNESS_WINDOW_MS + 1))
  }

  @Test
  fun `A3-4 legacy intent не зависит от окна актуальности`() {
    // Идентичности нет — свежесть не к чему применить; решение остаётся за enabled (D6).
    assertTrue(
      ringing(
        AlarmFireValidator.MISSING_TRIGGER_AT_MILLIS,
        nowMillis = millis(LocalDateTime.of(2030, 1, 1, 0, 0)),
      )
    )
  }

  @Test
  fun `A3-4 будущее время срабатывания не считается просроченным`() {
    val triggerAt = millis(LocalDateTime.of(2026, 6, 24, 7, 0))
    assertFalse(FiringPolicy.isExpired(triggerAt, nowMillis = triggerAt - 60_000L))
    assertFalse(FiringPolicy.isExpired(triggerAt, nowMillis = triggerAt + 60_000L))
  }

  private fun weeklyAlarm(
    hour: Int,
    minute: Int,
    enabled: Boolean
  ): AlarmEntity {
    return AlarmEntity(
      id = 1L,
      enabled = enabled,
      hour = hour,
      minute = minute,
      mode = AlarmEntity.MODE_WEEKLY,
      daysMask = 0
    )
  }

  private fun millis(dateTime: LocalDateTime): Long {
    return dateTime
      .atZone(zoneId)
      .toInstant()
      .toEpochMilli()
  }
}