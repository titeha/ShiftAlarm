package ru.titeha.shiftalarm.alarm

/**
 * A3.4 (C3): политика retention DE skip-маркеров — единственное правило удаления.
 *
 * Маркер `(alarmId, T)` защищает решение пользователя «это срабатывание не звонить». Он нужен, пока
 * доставка `T` ещё может быть принята, и пока запись в DE-плане иначе превратилась бы в ложную
 * карточку «пропущен». Контракт и доказательство:
 * `.agent/tasks/prering-skip-current-ring/A3.4-report.md`, §4 (решения D1–D9).
 *
 * Инвариант: маркер удаляется только когда его срабатывание заведомо уже не примется —
 * `FiringPolicy.isExpired` (то же окно и то же сравнение, что в барьере приёма, D1/D3). Поэтому
 * после удаления маркера поздняя доставка `T` отклоняется свежестью, а не маркером.
 *
 * Чистая логика без Android — покрыта unit-тестами.
 */
enum class MarkerRetention {
    /** `T + W > now`: срабатывание ещё может быть доставлено — маркер обязан остаться. */
    KeepFuture,

    /**
     * Пара всё ещё есть в текущем DE-плане: маркер нужен либо как защита (будущее срабатывание),
     * либо как guard детектора пропусков (D2) — уборка подождёт пересборки плана.
     */
    KeepPlanGuard,

    /** Срабатывание истекло и пары нет в плане: свежесть уже отклонит любую доставку. */
    RemoveExpired,

    /** Будильника нет и пары нет в плане: защищать нечего (удаление возможно только после unlock). */
    RemoveOrphan,
    ;

    /** Можно ли удалить маркер с этим решением. */
    val isRemovable: Boolean
        get() = this == RemoveExpired || this == RemoveOrphan
}

/**
 * Решение retention для одного маркера.
 *
 * @param alarmExists есть ли будильник в Room (ошибка чтения ≠ отсутствие — вызывающий код обязан
 *   пропустить уборку, если список будильников не прочитан).
 * @param inDePlan есть ли эта же пара в текущем DE-плане (том самом, который читает детектор
 *   пропусков и locked-путь).
 */
internal fun markerRetention(
    marker: SkippedMarker,
    nowMillis: Long,
    alarmExists: Boolean,
    inDePlan: Boolean,
    windowMs: Long = FiringPolicy.FRESHNESS_WINDOW_MS,
): MarkerRetention {
    val expired = FiringPolicy.isExpired(marker.triggerAtMillis, nowMillis, windowMs)
    return when {
        inDePlan && expired -> MarkerRetention.KeepPlanGuard
        inDePlan -> MarkerRetention.KeepFuture
        !alarmExists -> MarkerRetention.RemoveOrphan
        expired -> MarkerRetention.RemoveExpired
        else -> MarkerRetention.KeepFuture
    }
}

/**
 * Маркеры, которые можно удалить прямо сейчас. [planPairs] — пары `(alarmId, T)` текущего DE-плана,
 * [existingAlarmIds] — id всех будильников из Room. Оба входа обязательны: без плана поломается
 * guard D2, без списка будильников осиротевшие маркеры не отличить от защитных.
 */
internal fun markersToRemove(
    markers: List<SkippedMarker>,
    planPairs: Set<Pair<Long, Long>>,
    existingAlarmIds: Set<Long>,
    nowMillis: Long,
    windowMs: Long = FiringPolicy.FRESHNESS_WINDOW_MS,
): List<SkippedMarker> = markers.filter { marker ->
    markerRetention(
        marker = marker,
        nowMillis = nowMillis,
        alarmExists = marker.alarmId in existingAlarmIds,
        inDePlan = (marker.alarmId to marker.triggerAtMillis) in planPairs,
        windowMs = windowMs,
    ).isRemovable
}

/**
 * A3.4 (C3): CE-очистка подчиняется DE-retention — маркер в Room-зеркале нельзя удалять раньше,
 * чем DE разрешает удалить сам маркер. Иначе при неуспешной записи DE (или для legacy-маркеров без
 * DE-пары) unlocked-путь терял бы защиту до `T + W`.
 *
 * Возвращает cutoff для `DELETE ... WHERE triggerAtMillis < cutoff`: DAO удаляет строго меньшие, то
 * есть CE может отстать от DE на один миг — в сторону сохранения защиты, это безопасно.
 */
internal fun ceCleanupCutoff(
    nowMillis: Long,
    windowMs: Long = FiringPolicy.FRESHNESS_WINDOW_MS,
): Long = nowMillis - windowMs
