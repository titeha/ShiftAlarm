package ru.titeha.shiftalarm.alarm

import kotlinx.coroutines.CancellationException

/**
 * A3.4 (C4): запуск безопасной уборки маркеров на существующих путях работы приложения.
 *
 * Плановое обслуживание идёт после подтверждённой пересборки DE-плана и не чаще раза в
 * [INTERVAL_MS] после последней **успешной** уборки. Отметка успеха хранится в DE
 * ([DirectBootAlarmStore.readMaintenanceStamp]) — иначе после процесса/ребута throttle не работает.
 *
 * Никакой новой инфраструктуры: no WorkManager, no exact alarm, no service. Частота обслуживания —
 * не retention: срок жизни маркера по-прежнему определяется `FiringPolicy.FRESHNESS_WINDOW_MS`
 * ([markerRetention]).
 */
object SkipMaintenance {
    /** Интервал между плановыми уборками (D7: «не чаще раза в 24 часа»). */
    const val INTERVAL_MS: Long = 24L * 60L * 60L * 1000L

    /**
     * Пора ли обслуживать хранилище маркеров.
     *
     * `force` (внеплановая попытка при заполненной ёмкости) игнорирует throttle.
     * Откат часов (`nowMillis < stampMillis`) НЕ замораживает уборку до старой будущей даты:
     * считаем её due, а успешная уборка перепишет отметку текущим временем (см. [runMaintenance]).
     */
    fun isDue(
        stampMillis: Long?,
        nowMillis: Long,
        force: Boolean = false,
        intervalMs: Long = INTERVAL_MS,
    ): Boolean = force ||
        stampMillis == null ||
        nowMillis < stampMillis ||
        nowMillis - stampMillis >= intervalMs
}

/**
 * A3.4 (C4): общий результат обслуживания. «Нечего делать» (успех) и отказы различаются — по ним
 * решается, обновлять ли отметку и писать ли диагностику.
 */
enum class MaintenanceOutcome {
    /** Не due: уборка не запускалась. */
    Throttled,

    /** Уборка проверена и подтверждена (в том числе когда удалять было нечего), отметка записана. */
    Cleaned,

    /** План не подтверждён (write == false): уборки не было, отметка не тронута. */
    PlanNotSaved,

    /** Не удалось прочитать список будильников: уборки не было (ошибка чтения ≠ «будильников нет»). */
    ParentReadFailed,

    /** Удаление маркеров не подтверждено: прежнее состояние сохранено, отметка не обновлена. */
    MarkerWriteFailed,

    /** Уборка прошла, но отметку записать не удалось — следующий запуск снова due (безопасный повтор). */
    StampWriteFailed,
    ;

    /** Отказ, а не «нечего делать»: пишем диагностику и не считаем уборку успешной. */
    val isFailure: Boolean
        get() = this == PlanNotSaved || this == ParentReadFailed ||
            this == MarkerWriteFailed || this == StampWriteFailed
}

/**
 * A3.4 (C4): что делать после неудачного добавления маркера.
 *
 * Уборкой лечится только занятая ёмкость. Ошибку записи (диск/атомарная замена) нельзя выдавать за
 * «нет места»: повтор уборки бессмысленен и не должен запускать цикл «уборка → повтор».
 */
enum class MarkerAddRecovery {
    /** Ёмкость заполнена: разрешена одна внеплановая уборка и ровно один повтор добавления. */
    RetryAfterMaintenance,

    /** Успех или ошибка записи: уборку не запускаем. */
    NoRetry,
}

internal fun markerAddRecovery(result: MarkerAddResult): MarkerAddRecovery =
    if (result == MarkerAddResult.LimitReached) {
        MarkerAddRecovery.RetryAfterMaintenance
    } else {
        MarkerAddRecovery.NoRetry
    }

/**
 * A3.4 (C4): оркестрация одного прохода обслуживания. Все побочные эффекты переданы операциями —
 * так покрываются отказы (план/чтение будильников/запись маркеров/запись отметки) без Android.
 *
 * Порядок жёсткий: подтверждённый план → throttle → чтение будильников → уборка → отметка успеха.
 * Отметка пишется только после подтверждённой уборки, поэтому неуспех никогда не выглядит успехом.
 *
 * @param readParentIds `null` — список будильников прочитать не удалось (уборка отменяется).
 * @param pruneMarkers `false` — удаление не подтверждено.
 * @param writeStamp `false` — отметка не записана.
 */
internal suspend fun runMaintenance(
    nowMillis: Long,
    stampMillis: Long?,
    planConfirmed: Boolean,
    readParentIds: suspend () -> Set<Long>?,
    pruneMarkers: (Set<Long>) -> Boolean,
    writeStamp: (Long) -> Boolean,
    force: Boolean = false,
    intervalMs: Long = SkipMaintenance.INTERVAL_MS,
): MaintenanceOutcome {
    if (!planConfirmed) return MaintenanceOutcome.PlanNotSaved
    if (!SkipMaintenance.isDue(stampMillis, nowMillis, force, intervalMs)) {
        return MaintenanceOutcome.Throttled
    }
    val parentIds = try {
        readParentIds()
    } catch (error: CancellationException) {
        throw error
    } catch (error: Exception) {
        null
    } ?: return MaintenanceOutcome.ParentReadFailed

    if (!pruneMarkers(parentIds)) return MaintenanceOutcome.MarkerWriteFailed
    return if (writeStamp(nowMillis)) {
        MaintenanceOutcome.Cleaned
    } else {
        MaintenanceOutcome.StampWriteFailed
    }
}
