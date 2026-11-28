package ru.titeha.shiftalarm.alarm

/**
 * A3 (R3): что делать reconcile'у с одним DE-маркером при разблокировке.
 */
enum class ReconcileSkipAction {
    /** Прошедший маркер: CE не реплицируем (защищает сам DE), не удаляем (late-delivery). */
    Skip,

    /** Будильник удалён — осиротевший DE-маркер чистим, CE не воскрешаем. */
    RemoveDeOrphan,

    /** Будущий маркер живого будильника — добавить в CE-зеркало, если его там нет. */
    AddToCe,
}

/**
 * A3 (R3): чистое решение reconcile'а для одного маркера. [alarmExists] — есть ли родительский
 * будильник в Room (FK на `alarms(id) ON DELETE CASCADE` не даст вставить child для удалённого).
 * [inDePlan] — есть ли эта же пара в текущем DE-плане: пока T может быть восстановлен из плана
 * (locked reboot), маркер остаётся единственной защитой и удалять его нельзя.
 */
internal fun reconcileSkipDecision(
    marker: SkippedMarker,
    alarmExists: Boolean,
    nowMillis: Long,
    inDePlan: Boolean,
): ReconcileSkipAction = when {
    marker.triggerAtMillis < nowMillis -> ReconcileSkipAction.Skip
    !alarmExists && inDePlan -> ReconcileSkipAction.Skip
    !alarmExists -> ReconcileSkipAction.RemoveDeOrphan
    else -> ReconcileSkipAction.AddToCe
}
