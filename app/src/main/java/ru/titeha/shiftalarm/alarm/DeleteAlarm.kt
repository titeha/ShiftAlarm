package ru.titeha.shiftalarm.alarm

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * D5.3: результат удаления будильника на уровне «DE recovery-план + системные сигналы».
 */
internal sealed interface DeleteAlarmOutcome {
    /** DE-план подтвердил снятие, системные сигналы сняты — запись CE можно удалять. */
    data object Released : DeleteAlarmOutcome

    /** DE-план не подтвердил снятие: сигналы не тронуты, удаление не выполняется. */
    data object DePlanRejected : DeleteAlarmOutcome
}

/**
 * D5.3: порядок удаления будильника.
 *
 * Сначала DE-recovery-план, только потом системные сигналы. Обратный порядок оставлял бы запись
 * удаляемого будильника в `cache_v1` (подтверждённый на устройстве дефект D5.3): locked-ребут
 * перевыставил бы звонок через `reArmFromCache`, а `handleAlarmLocked` пропустил бы его через
 * `FiringPolicy.planAdmits`.
 *
 * При отказе DE-записи сигналы не снимаются: будильник остаётся работоспособным, а вызывающий слой
 * не выдаёт удаление за успех (DE-отказ = отказ действия, как в контракте A3).
 *
 * Компенсации нет: это не транзакция. Падение процесса между [removeFromDePlan] и [cancelSignals]
 * оставляет будильник в CE без DE-записи до ближайшего перепланирования (`refreshDirectBootCache`);
 * падение после [cancelSignals] до удаления CE — уже штатное удаление, запись появится снова
 * только после пересборки плана.
 */
internal fun deleteAlarmOutcome(
    removeFromDePlan: () -> Boolean,
    cancelSignals: () -> Unit,
): DeleteAlarmOutcome {
    if (!removeFromDePlan()) return DeleteAlarmOutcome.DePlanRejected
    cancelSignals()
    return DeleteAlarmOutcome.Released
}

/**
 * D5.3/F2: удаление под границей построения DE-плана.
 *
 * `refreshDirectBootCache` держит [planMutex] от чтения CE до записи `cache_v1`. Удаление
 * (снятие DE-записи + системные сигналы + удаление CE) обязано войти в тот же замок: иначе
 * конкурентная пересборка, уже снявшая снимок с удаляемым id, запишет устаревший план после
 * удаления — и locked-путь после reboot может прозвонить удалённый будильник.
 *
 * Замок берётся до чтения плана и держится до удаления CE-записи: удалить CE вне замка
 * недостаточно (refresh может прочитать его между unlock и удалением).
 *
 * `false` — DE-план не подтвердил снятие: сигналы и CE-запись не тронуты (см. [deleteAlarmOutcome]).
 */
internal suspend fun deleteAlarmCoordinated(
    planMutex: Mutex,
    removeFromDePlan: () -> Boolean,
    cancelSignals: () -> Unit,
    deleteRecord: suspend () -> Unit,
): Boolean = planMutex.withLock {
    if (deleteAlarmOutcome(removeFromDePlan, cancelSignals) == DeleteAlarmOutcome.DePlanRejected) {
        return@withLock false
    }
    deleteRecord()
    true
}
