package ru.titeha.shiftalarm.alarm

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.app.NotificationCompat
import ru.titeha.shiftalarm.MainActivity
import ru.titeha.shiftalarm.data.AlarmEventLog
import ru.titeha.shiftalarm.data.AlarmEventType
import ru.titeha.shiftalarm.data.SettingsStore
import ru.titeha.shiftalarm.greetings.DayGreetingNotifier
import java.time.Instant
import java.time.ZoneId

/**
 * Android-исполнитель «сессии звонка»: загружает состояние и настройки, применяет чистый
 * [RingSessionReducer] и выполняет его [RingAction] (поставить снуз, закрыть сессию, записать журнал).
 *
 * Импуритет (часы, prefs, планировщик) собран здесь; логика — в редьюсере (покрыт тестами).
 * Сессия и снуз-кэш — device-protected, поэтому ручной снуз работает и до разблокировки.
 */
object RingSessionController {

    /**
     * «Отложить» нажато. true — текущий сигнал можно глушить (снуз поставлен или глушить нечего);
     * false — снуз НЕ поставлен, сигнал продолжает звонить (S-01/AUD-12).
     */
    fun onSnoozePressed(context: Context, alarmId: Long, label: String): Boolean =
        applyEvent(context, alarmId, label, RingEvent.SnoozePressed)

    /** «Стоп» нажато — закрыть сессию. */
    fun onStopped(context: Context, alarmId: Long) {
        applyEvent(context, alarmId, "", RingEvent.StopPressed)
    }

    /** Внешняя отмена (выключение тумблером, удаление, сохранение правок) — закрыть сессию, если есть. */
    fun onCancelled(context: Context, alarmId: Long) {
        if (RingSessionStore(context).find(alarmId) != null) {
            applyEvent(context, alarmId, "", RingEvent.Cancelled)
        }
    }

    /**
     * Прошло T минут без взаимодействия — авто-перезвон или, если лимит исчерпан, пропущен.
     * true — сигнал можно глушить; false — авто-снуз НЕ поставлен, сигнал продолжает звонить (S-01/AUD-12).
     */
    fun onRingTimeout(context: Context, alarmId: Long, label: String): Boolean =
        applyEvent(context, alarmId, label, RingEvent.RingTimeout)

    /**
     * A5: «Отложить» по всей группе. Снуз ставится КАЖДОМУ участнику (без короткого замыкания),
     * сигнал глушится только если снуз поставлен/не нужен всем. При частичном отказе уже
     * поставленные снузы откатываются, сессии восстанавливаются — группа продолжает звонить целиком
     * и плашка остаётся путём повтора (вместо «половина отложена, половина звонит»).
     */
    fun onSnoozePressedGroup(context: Context, members: List<RingGroupMember>): Boolean =
        applyGroupEvent(context, members) { member ->
            onSnoozePressed(context, member.alarmId, member.label)
        }

    /** A5: авто-перезвон по всей группе — та же согласованность, что и у ручного снуза. */
    fun onRingTimeoutGroup(context: Context, members: List<RingGroupMember>): Boolean =
        applyGroupEvent(context, members) { member ->
            onRingTimeout(context, member.alarmId, member.label)
        }

    /** Сколько снузов ещё доступно для будильника (для подписи «осталось N» и показа кнопки). */
    fun remainingSnoozes(context: Context, alarmId: Long): Int {
        val config = SettingsStore(context).ringConfig()
        val state = RingSessionStore(context).find(alarmId) ?: RingSessionState(alarmId, 0L)
        return RingSessionReducer.remainingSnoozes(state, config)
    }

    fun snoozeIntervalMinutes(context: Context): Int =
        SettingsStore(context).ringConfig().snoozeIntervalMinutes

    /**
     * Применить событие и вернуть решение по сигналу: true — можно глушить, false — оставить звонить.
     *
     * AUD-12 (S-01): снуз пытаемся поставить ДО остановки сигнала. Если `ScheduleSnooze` не удался
     * (нет разрешения точных будильников / любое исключение планирования) — сигнал НЕ глушим, сессию
     * в `SNOOZING` НЕ переводим, пишем `ERROR`. Иначе пользователь получил бы «тишину» без будущего
     * звонка. Поведение ручного и авто-снуза согласовано (один код и одно чистое правило
     * [shouldStopRingingAfterSnooze]).
     */
    private fun applyEvent(
        context: Context,
        alarmId: Long,
        label: String,
        event: RingEvent,
    ): Boolean {
        val now = System.currentTimeMillis()
        val config = SettingsStore(context).ringConfig()
        val store = RingSessionStore(context)
        val state = store.find(alarmId) ?: RingSessionState(alarmId, now)

        val result = RingSessionReducer.reduce(state, event, config, now)

        // 1. Сначала — попытка поставить снуз (если редьюсер её запросил), и только потом — остановка.
        val snoozeAction = result.actions.filterIsInstance<RingAction.ScheduleSnooze>().firstOrNull()
        var snoozeScheduled = true
        if (snoozeAction != null) {
            // Ловим ЛЮБОЙ отказ планирования (не только SecurityException), чтобы исключение
            // не вышло в сервис и не оборвало звонок.
            snoozeScheduled = runCatching {
                AlarmScheduler.scheduleSnoozeAt(context, alarmId, snoozeAction.atMillis, label)
            }.getOrDefault(false)
            if (!snoozeScheduled) {
                writeJournal(
                    context,
                    AlarmEventType.ERROR,
                    "id=$alarmId: снуз не поставлен — сигнал продолжает звонить",
                    now,
                )
            }
        }

        // 2. Решение по сигналу: не глушим, пока снуз не поставлен; сессию в SNOOZING не фиксируем.
        if (!shouldStopRingingAfterSnooze(
                hadSnoozeAttempt = snoozeAction != null,
                snoozeScheduled = snoozeScheduled,
            )
        ) {
            return false
        }

        result.actions.forEach { action ->
            when (action) {
                is RingAction.ScheduleSnooze -> Unit // уже обработан выше

                RingAction.MarkMissed -> postMissedNotification(context, alarmId, label)

                RingAction.CloseSession -> {
                    AlarmScheduler.cancelSnooze(context, alarmId)
                    store.remove(alarmId)
                }

                is RingAction.Journal -> journal(context, action.entry, alarmId, now)
            }
        }

        // Сессию сохраняем, только если она не закрыта (CloseSession её уже удалил).
        if (result.state.phase != RingPhase.CLOSED) {
            store.put(result.state)
        }
        return true
    }

    /**
     * A5: попытка события для всех участников группы с откатом при частичном отказе.
     *
     * Возвращает true, только если действие принято каждым участником; в этом случае (и только
     * в нём) вызывающий глушит сигнал. Иначе успешные снузы откатываются: отменяется системный
     * снуз и восстанавливается сессия, которая была до попытки. Откат идемпотентен, поэтому
     * выполняется для всех участников: у отказавшего сессия уже не менялась.
     */
    private fun applyGroupEvent(
        context: Context,
        members: List<RingGroupMember>,
        attempt: (RingGroupMember) -> Boolean,
    ): Boolean {
        if (members.isEmpty()) return false

        val store = RingSessionStore(context)
        val previous = members.associate { it.alarmId to store.find(it.alarmId) }

        val decision = attemptGroupSnooze(
            members = members,
            alarmIdOf = { it.alarmId },
            attempt = attempt,
        )
        if (decision is GroupSnoozeDecision.StopRinging) return true

        rollbackGroupSnooze(
            context = context,
            members = members,
            previous = previous,
            failedIds = (decision as GroupSnoozeDecision.RollBack).failedIds,
        )
        return false
    }

    /** A5: откат снузов группы и восстановление сессий — группа остаётся звонить целиком. */
    private fun rollbackGroupSnooze(
        context: Context,
        members: List<RingGroupMember>,
        previous: Map<Long, RingSessionState?>,
        failedIds: List<Long>,
    ) {
        val store = RingSessionStore(context)
        members.forEach { member ->
            runCatching { AlarmScheduler.cancelSnooze(context, member.alarmId) }
                .onFailure { error ->
                    Log.w(TAG, "Групповой снуз: не удалось снять снуз id=${member.alarmId}", error)
                }
            val before = previous[member.alarmId]
            if (before != null) {
                store.put(before)
            } else {
                store.remove(member.alarmId)
            }
        }

        // Записи SNOOZED попыток остаются в журнале как след события; явная строка фиксирует откат.
        val rolledBackIds = members.map { it.alarmId }.filterNot { it in failedIds }
        writeJournal(
            context,
            AlarmEventType.ERROR,
            "групповой снуз: отказ у id=${failedIds.joinToString(",")}; " +
                "откатаны снузы id=${rolledBackIds.joinToString(",")} — звонок продолжается",
            System.currentTimeMillis(),
        )
    }

    private fun journal(context: Context, entry: RingJournalEntry, alarmId: Long, nowMillis: Long) {
        val (type, detail) = when (entry) {
            is RingJournalEntry.Snooze ->
                AlarmEventType.SNOOZED to "id=$alarmId отложен вручную №${entry.count}"

            is RingJournalEntry.AutoSnooze ->
                AlarmEventType.SNOOZED to "id=$alarmId авто-перезвон №${entry.count}"

            RingJournalEntry.Missed ->
                AlarmEventType.MISSED to "id=$alarmId звонок не был выключен"

            // Отменён внешне (тумблер/удаление/сохранение) — не пробуждение, «Настроением дня» не считаем.
            RingJournalEntry.Cancelled -> return

            // Реальное «Стоп» = будильник выключен пользователем → сигнал для карточки «Настроение дня»
            // (не снуз и не пропуск). Пишем в DE (locked-safe); любую ошибку глушим, чтобы фича никогда
            // не влияла на путь звонка. Исходный FIRED уже в журнале — отдельно не шумим.
            RingJournalEntry.Stopped -> {
                runCatching {
                    val day = Instant.ofEpochMilli(nowMillis).atZone(ZoneId.systemDefault())
                        .toLocalDate().toEpochDay()
                    SettingsStore(context).recordDismissed(day)
                    // Уведомление «Настроение дня» (если включено) — на ПЕРВЫЙ «Стоп» за день.
                    DayGreetingNotifier.maybePost(context, nowMillis)
                }
                return
            }
        }

        writeJournal(context, type, detail, nowMillis)
    }

    /**
     * Запись в диагностический журнал с fallback в device-protected буфер: CE-журнал недоступен
     * до разблокировки (авто-снуз залоченным), а сам звонок важнее записи — ошибки глушим.
     */
    private fun writeJournal(
        context: Context,
        type: AlarmEventType,
        detail: String,
        nowMillis: Long,
    ) {
        try {
            AlarmEventLog(context).record(type, detail, nowMillis)
        } catch (_: Exception) {
            try {
                DirectBootEventBuffer(context).add(type.name, detail, nowMillis)
            } catch (_: Exception) {
                // Даже DPS-буфер недоступен — звонок важнее записи, продолжаем.
            }
        }
    }

    /** Ненавязчивая нотификация «будильник не был выключен» (лимит авто-перезвона исчерпан). */
    private fun postMissedNotification(context: Context, alarmId: Long, label: String) {
        try {
            val manager = context.getSystemService(NotificationManager::class.java) ?: return
            manager.createNotificationChannel(
                NotificationChannel(
                    MISSED_CHANNEL_ID,
                    "Пропущенные будильники",
                    NotificationManager.IMPORTANCE_DEFAULT
                ).apply { description = "Звонок не был выключен" }
            )

            val open = PendingIntent.getActivity(
                context,
                MISSED_NOTIFICATION_BASE,
                Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )

            val title = AlarmService.displayText(label)
            val notification = NotificationCompat.Builder(context, MISSED_CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
                .setContentTitle("Будильник не был выключен")
                .setContentText(title)
                .setCategory(NotificationCompat.CATEGORY_REMINDER)
                .setAutoCancel(true)
                .setContentIntent(open)
                .build()

            // Уникальный id по будильнику, чтобы разные будильники не затирали нотификации друг друга.
            manager.notify(MISSED_NOTIFICATION_BASE + alarmId.toInt(), notification)
        } catch (_: Exception) {
            // Нет разрешения на уведомления / залочено — не критично, событие уже в журнале.
        }
    }

    private const val MISSED_CHANNEL_ID = "missed_channel"
    private const val MISSED_NOTIFICATION_BASE = 2000
    private const val TAG = "RingSessionController"
}
