package ru.titeha.shiftalarm.ui

import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import ru.titeha.shiftalarm.data.AlarmEntity
import ru.titeha.shiftalarm.data.AlarmOverride
import ru.titeha.shiftalarm.data.AlarmPeriod
import ru.titeha.shiftalarm.schedule.HolidayModePolicy

/** Способ расписания, выбранный в редакторе. */
internal enum class EditMethod {
    ONCE,
    WEEKLY,
    CALENDAR,
    SHIFT
}

/** Определить способ расписания по сохранённой записи. */
internal fun methodOf(
    alarm: AlarmEntity
): EditMethod {
    return when {
        alarm.mode == AlarmEntity.MODE_SHIFT ->
            EditMethod.SHIFT

        // Режим календаря проверяется до маски: calendar-запись с пустой daysMask
        // не должна попадать в ONCE (инвариант D-2 фазы D).
        alarm.mode == AlarmEntity.MODE_CALENDAR ->
            EditMethod.CALENDAR

        alarm.daysMask == 0 ->
            EditMethod.ONCE

        else ->
            EditMethod.WEEKLY
    }
}

/**
 * Привести общий черновик к фактически выбранному способу расписания.
 *
 * Черновики других способов остаются в [draft], но расчёт, проверка
 * и сохранение используют только результат этой функции.
 */
internal fun effective(
    draft: AlarmEntity,
    method: EditMethod
): AlarmEntity {
    return when (method) {
        EditMethod.ONCE ->
            draft.copy(
                mode = AlarmEntity.MODE_WEEKLY,
                daysMask = 0,
                // D2: у датированного нет флага «удалить после срабатывания» — он удаляется всегда.
                deleteAfterFiring = if (draft.targetEpochDay != null) false else draft.deleteAfterFiring
            )

        EditMethod.WEEKLY ->
            draft.copy(
                mode = AlarmEntity.MODE_WEEKLY
            )

        // Календарный способ: honorHolidays фиксируется (инвариант D-1),
        // daysMask не обнуляется (инвариант D-2) — при возврате в weekly дни сохранятся.
        EditMethod.CALENDAR ->
            draft.copy(
                mode = AlarmEntity.MODE_CALENDAR,
                honorHolidays = true
            )

        EditMethod.SHIFT ->
            HolidayModePolicy.normalize(
                draft.copy(
                    mode = AlarmEntity.MODE_SHIFT
                )
            )
    }
}

/**
 * Состояние одной сессии редактора будильника.
 *
 * Объект хранится в [AlarmListViewModel], поэтому переживает пересоздание
 * Activity. Компактный снимок дополнительно сохраняется через SavedStateHandle,
 * чтобы восстановить подтверждённый черновик после системного уничтожения процесса.
 */
class AlarmEditorSession(
    initialAlarm: AlarmEntity,
    initialPeriods: List<AlarmPeriod>,
    initialOverrides: List<AlarmOverride>
) {
    internal val initialMethod: EditMethod =
        methodOf(initialAlarm)

    private val initialAlarmSnapshot: AlarmEntity =
        effective(
            initialAlarm,
            initialMethod
        )

    private val initialPeriodsSnapshot:
        List<AlarmPeriod> =
        initialPeriods.toList()

    private val initialOverridesSnapshot:
        List<AlarmOverride> =
        initialOverrides.toList()

    internal val draftState:
        MutableState<AlarmEntity> =
        mutableStateOf(initialAlarm)

    internal val periodsState:
        MutableState<List<AlarmPeriod>> =
        mutableStateOf(
            initialPeriods.toList()
        )

    internal val overridesState:
        MutableState<List<AlarmOverride>> =
        mutableStateOf(
            initialOverrides.toList()
        )

    internal val methodState:
        MutableState<EditMethod> =
        mutableStateOf(initialMethod)

    internal val discardDialogState:
        MutableState<Boolean> =
        mutableStateOf(false)

    val isNew: Boolean =
        initialAlarm.id == 0L

    /** Текущий черновик в форме для расчёта и сохранения. */
    internal fun currentAlarm(): AlarmEntity {
        return effective(
            draft = draftState.value,
            method = methodState.value
        )
    }

    /**
     * Периоды, сохранённые на момент открытия редактора.
     *
     * Нужны D5/P3.5, чтобы предупреждать только о днях, которые период накрывает впервые,
     * а не о любом сохранении с уже известным пересечением.
     */
    internal fun initialPeriods(): List<AlarmPeriod> =
        initialPeriodsSnapshot

    /** Есть ли изменения относительно состояния при открытии. */
    internal fun hasUnsavedChanges(): Boolean {
        return methodState.value != initialMethod ||
            AlarmEditorDirtyState.hasUnsavedChanges(
                initialAlarm =
                    initialAlarmSnapshot,
                currentAlarm =
                    currentAlarm(),
                initialPeriods =
                    initialPeriodsSnapshot,
                currentPeriods =
                    periodsState.value,
                initialOverrides =
                    initialOverridesSnapshot,
                currentOverrides =
                    overridesState.value
            )
    }

    /** Снимок для SavedStateHandle. */
    internal fun toSnapshot():
        AlarmEditorSessionSnapshot {
        return AlarmEditorSessionSnapshot(
            initialAlarm =
                initialAlarmSnapshot,
            initialPeriods =
                initialPeriodsSnapshot,
            initialOverrides =
                initialOverridesSnapshot,
            /*
             * Сохраняется сырой draft, а не currentAlarm():
             * так не теряются настройки временно неактивного способа.
             */
            currentAlarm =
                draftState.value,
            currentPeriods =
                periodsState.value.toList(),
            currentOverrides =
                overridesState.value.toList(),
            currentMethod =
                methodState.value,
            discardDialogVisible =
                discardDialogState.value
        )
    }

    internal companion object {
        /** Восстановить сессию из проверенного снимка. */
        fun fromSnapshot(
            snapshot: AlarmEditorSessionSnapshot
        ): AlarmEditorSession {
            return AlarmEditorSession(
                initialAlarm =
                    snapshot.initialAlarm,
                initialPeriods =
                    snapshot.initialPeriods,
                initialOverrides =
                    snapshot.initialOverrides
            ).apply {
                draftState.value =
                    snapshot.currentAlarm

                periodsState.value =
                    snapshot.currentPeriods.toList()

                overridesState.value =
                    snapshot.currentOverrides.toList()

                methodState.value =
                    snapshot.currentMethod

                discardDialogState.value =
                    snapshot.discardDialogVisible
            }
        }
    }
}
