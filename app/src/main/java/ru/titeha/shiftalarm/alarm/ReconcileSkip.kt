package ru.titeha.shiftalarm.alarm

/**
 * A3 (R3): что делать reconcile'у с одним DE-маркером при разблокировке.
 */
enum class ReconcileSkipAction {
    /** Маркер оставляем как есть, CE не трогаем: прошедший маркер живого будильника (late-delivery)
     * или маркер, чью пару ещё может восстановить DE-план (locked reboot). */
    Skip,

    /** Будильника нет и его пары нет в DE-плане — осиротевший маркер чистим, CE не воскрешаем. */
    RemoveDeOrphan,

    /** Будущий маркер живого будильника — добавить в CE-зеркало, если его там нет. */
    AddToCe,
}

/**
 * A3 (R3): чистое решение reconcile'а для одного маркера. [alarmExists] — есть ли родительский
 * будильник в Room (FK на `alarms(id) ON DELETE CASCADE` не даст вставить child для удалённого).
 * [inDePlan] — есть ли эта же пара в текущем DE-плане: пока T может быть восстановлен из плана
 * (locked reboot), маркер остаётся единственной защитой и удалять его нельзя.
 *
 * A3.3: порядок условий — сначала сиротство, потом «прошедшее»: иначе прошедший маркер удалённого
 * будильника вне DE-плана навсегда оставался в DE (`Skip`) и безвозвратно расходовал лимит
 * маркеров. Удалённый будильник при этом звонить не может: удаление возможно только в
 * разблокированной сессии, поэтому и поздняя доставка идёт путём с чтением Room (`byId == null`),
 * а после ребута перевыставлять нечего — пары нет в DE-плане.
 */
internal fun reconcileSkipDecision(
    marker: SkippedMarker,
    alarmExists: Boolean,
    nowMillis: Long,
    inDePlan: Boolean,
): ReconcileSkipAction = when {
    // Будильника нет: пару ещё может перевыставить locked reboot — маркер пока не трогаем.
    !alarmExists && inDePlan -> ReconcileSkipAction.Skip
    // Будильника нет и в плане пары нет — осиротевший маркер больше никого не защищает.
    !alarmExists -> ReconcileSkipAction.RemoveDeOrphan
    // Живой будильник: прошедший маркер в CE не реплицируем, но и не удаляем (late-delivery).
    marker.triggerAtMillis < nowMillis -> ReconcileSkipAction.Skip
    else -> ReconcileSkipAction.AddToCe
}
