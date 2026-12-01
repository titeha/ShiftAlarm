package ru.titeha.shiftalarm.ui

import ru.titeha.shiftalarm.data.AlarmEntity

/** D5/P3.5: итог удаления выбранных датированных будильников перед сохранением периода. */
internal sealed interface DatedRemovalResult {
    /** Все перечисленные записи удалены безопасной границей. */
    data object AllRemoved : DatedRemovalResult

    /** Удаление отклонено на [alarm]; период не сохраняется. */
    data class Rejected(val alarm: AlarmEntity) : DatedRemovalResult
}

/**
 * Удалить выбранные пользователем датированные будильники по одному.
 *
 * Первый отказ останавливает проход: период не сохраняется, частичное удаление не выдаётся за
 * успех. Само удаление выполняет вызывающий слой безопасной границей
 * (`AlarmScheduler.deleteAlarm`: DE-план → системные сигналы → CE); здесь только порядок и
 * честный исход. Чистая функция без Android — покрыта unit-тестами.
 */
internal suspend fun removeDatedAlarms(
    dated: List<AlarmEntity>,
    deleteOne: suspend (AlarmEntity) -> Boolean
): DatedRemovalResult {
    for (alarm in dated) {
        if (!deleteOne(alarm)) return DatedRemovalResult.Rejected(alarm)
    }

    return DatedRemovalResult.AllRemoved
}
