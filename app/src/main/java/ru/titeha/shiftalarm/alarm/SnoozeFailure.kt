package ru.titeha.shiftalarm.alarm

/**
 * AUD-12 (S-01): можно ли останавливать текущий сигнал после реакции сессии.
 *
 * [hadSnoozeAttempt] — редьюсер запросил постановку снуза (`RingAction.ScheduleSnooze`);
 * [snoozeScheduled] — снуз реально поставлен (`AlarmScheduler.scheduleSnoozeAt` == true).
 *
 * Глушим сигнал, если снуз НЕ запрашивался (Стоп/пропуск/лимит) или запрашивался и удался.
 * Если снуз запрашивался и НЕ удался — сигнал оставляем играть: иначе пользователь получает
 * «тишину» без будущего звонка (S-01). Правило одно для ручного снуза и авто-перезвона.
 */
internal fun shouldStopRingingAfterSnooze(
    hadSnoozeAttempt: Boolean,
    snoozeScheduled: Boolean,
): Boolean = !hadSnoozeAttempt || snoozeScheduled

/**
 * A5: решение по группе звонка после попытки отложить каждого участника.
 *
 * Групповое действие принимается целиком или не принимается вовсе: если снуз удался не всем,
 * группа не должна остаться «наполовину отложенной» (часть участников замолчит и прозвонит позже,
 * часть продолжит звонить). Поэтому успешные снузы откатываются, а сигнал продолжает играть —
 * плашка остаётся доступным путём повтора.
 */
internal sealed interface GroupSnoozeDecision {
    /** Снуз поставлен или не требовался каждому участнику — сигнал можно глушить. */
    data object StopRinging : GroupSnoozeDecision

    /** Частичный (или полный) отказ: откатить уже поставленные снузы и оставить группу звонить. */
    data class RollBack(val failedIds: List<Long>) : GroupSnoozeDecision
}

/**
 * A5: выполнить попытку снуза для КАЖДОГО участника и решить судьбу группы.
 *
 * Попытки идут по всем участникам без короткого замыкания (`all { … }` остановился бы на первом
 * отказе, оставив остальных без попытки и с несогласованным состоянием). Пустая группа — повод
 * оставить сигнал (откатывать нечего): вызывающий слой не должен глушить чужой звонок.
 *
 * [memberIds] и [attemptResults] — параллельные списки в одном порядке.
 */
internal fun groupSnoozeDecision(
    memberIds: List<Long>,
    attemptResults: List<Boolean>,
): GroupSnoozeDecision {
    require(memberIds.size == attemptResults.size) {
        "Списки участников и результатов должны совпадать по размеру."
    }

    val failedIds = memberIds.filterIndexed { index, _ -> !attemptResults[index] }
    return if (failedIds.isEmpty() && memberIds.isNotEmpty()) {
        GroupSnoozeDecision.StopRinging
    } else {
        GroupSnoozeDecision.RollBack(failedIds)
    }
}

/**
 * A5: попытка снуза для группы с гарантией «каждому участнику».
 *
 * Чистая оркестрация: [attempt] вызывается ровно [members].size раз (даже если предыдущий отказ),
 * а итог отдаётся в [groupSnoozeDecision]. Побочные эффекты попытки и отката остаются в Android-слое.
 */
internal fun <T> attemptGroupSnooze(
    members: List<T>,
    alarmIdOf: (T) -> Long,
    attempt: (T) -> Boolean,
): GroupSnoozeDecision = groupSnoozeDecision(
    memberIds = members.map(alarmIdOf),
    // Все участники, а не до первого отказа: частичный снуз — это несогласованное состояние группы.
    attemptResults = members.map(attempt),
)
