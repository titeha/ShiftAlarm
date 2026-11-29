package ru.titeha.shiftalarm.alarm

/**
 * A3 (R3): что делать reconcile-у с одним DE-маркером при разблокировке.
 *
 * Reconcile отвечает только за CE-зеркало: удаление маркеров — не его дело. Единственный владелец
 * правила удаления — [markerRetention] (A3.4 C3), и применяет его [DirectBootAlarmStore.pruneSkipped]
 * после подтверждённой записи DE-плана. Так нет второй копии «истекло + пары нет в плане».
 */
enum class ReconcileSkipAction {
    /** Оставить как есть: зеркалировать нечего (прошедший маркер/нет будильника). */
    Skip,

    /** Будущий маркер живого будильника — добавить в CE-зеркало, если его там нет. */
    AddToCe,
}

/**
 * A3 (R3): чистое решение reconcile-а для одного маркера. [alarmExists] — есть ли родительский
 * будильник в Room (FK на `alarms(id) ON DELETE CASCADE` не даст вставить child для удалённого).
 *
 * Зеркалируются только будущие маркеры (`T >= now`) живого будильника: прошедшие защищает сам DE
 * (union читает его напрямую), а CE-cleanup удалил бы их в том же цикле — репликация была бы
 * вхолостую. Удалённые будильники не восстанавливаются.
 */
internal fun reconcileSkipDecision(
    marker: SkippedMarker,
    alarmExists: Boolean,
    nowMillis: Long,
): ReconcileSkipAction =
    if (alarmExists && marker.triggerAtMillis >= nowMillis) {
        ReconcileSkipAction.AddToCe
    } else {
        ReconcileSkipAction.Skip
    }
