package ru.titeha.shiftalarm.alarm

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
