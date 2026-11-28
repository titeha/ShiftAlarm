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

/** A3.4 (F-C5-1): статус одной уборки skip-маркеров. */
internal enum class SkipPruneStatus {
    /**
     * DE-план в памяти не подтверждён записью на диск: уборка отменена целиком, отметка успешной
     * уборки не пишется (следующий запуск снова сможет её сделать).
     */
    PlanNotConfirmed,

    /** Убирать нечего — это успех (отметка успешной уборки обновляется). */
    NothingToRemove,

    /** Новая версия маркеров подтверждена; [SkipPruneResult.removedCount] записей убрано. */
    Saved,

    /** Удаление не подтверждено: прежнее подтверждённое состояние маркеров сохранено. */
    WriteFailed,
    ;

    /** Уборка завершилась успешно (в том числе когда удалять было нечего). */
    val isClean: Boolean
        get() = this == NothingToRemove || this == Saved
}

/** A3.4 (F-C5-1): результат уборки: статус и число удалённых маркеров (для журнала). */
internal data class SkipPruneResult(
    val status: SkipPruneStatus,
    val removedCount: Int = 0,
)

/**
 * A3.4 (F-C5-1): вся уборка skip-маркеров как чистая функция над операциями; production-вызов —
 * [DirectBootAlarmStore.pruneSkipped] строго внутри общего store LOCK.
 *
 * Финальная проверка подтверждённости DE-плана — ПЕРВОЙ и именно здесь. Первоначальная проверка в
 * `AlarmScheduler.maintenanceLocked` выполняется до suspend-чтения списка будильников, а
 * конкурентный receiver (`removeFired`/`removeAll` не под `PLAN_MUTEX`) успевает за это время
 * записать план с `commit=false`: в памяти prefs пары уже нет, на диске — есть. Удаление по такому
 * «грязному» плану сняло бы D2-guard (ложная карточка «пропущен» после ребута). Пока
 * подтверждённость не восстановлена, план и маркеры не читаются и ничего не удаляется.
 *
 * @param readMarkers/readPlanPairs вызываются только после проверки подтверждённости плана.
 * @param persist запись нового списка; `true` — подтверждена (диск), `false` — прежнее состояние.
 */
internal fun pruneSkipMarkers(
    planConfirmed: Boolean,
    readMarkers: () -> List<SkippedMarker>,
    readPlanPairs: () -> Set<Pair<Long, Long>>,
    existingAlarmIds: Set<Long>,
    nowMillis: Long,
    persist: (List<SkippedMarker>) -> Boolean,
    windowMs: Long = FiringPolicy.FRESHNESS_WINDOW_MS,
): SkipPruneResult {
    if (!planConfirmed) return SkipPruneResult(SkipPruneStatus.PlanNotConfirmed)
    val markers = readMarkers()
    if (markers.isEmpty()) return SkipPruneResult(SkipPruneStatus.NothingToRemove)
    val removable = markersToRemove(
        markers = markers,
        planPairs = readPlanPairs(),
        existingAlarmIds = existingAlarmIds,
        nowMillis = nowMillis,
        windowMs = windowMs,
    )
    if (removable.isEmpty()) return SkipPruneResult(SkipPruneStatus.NothingToRemove)
    return if (persist(markers - removable.toSet())) {
        SkipPruneResult(SkipPruneStatus.Saved, removedCount = removable.size)
    } else {
        SkipPruneResult(SkipPruneStatus.WriteFailed)
    }
}
