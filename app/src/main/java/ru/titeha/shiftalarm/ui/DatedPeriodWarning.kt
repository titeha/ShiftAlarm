package ru.titeha.shiftalarm.ui

import ru.titeha.shiftalarm.data.AlarmEntity
import ru.titeha.shiftalarm.data.AlarmPeriod
import ru.titeha.shiftalarm.data.CalendarRangeEdits
import ru.titeha.shiftalarm.schedule.AlarmTimes

/**
 * D5 (1.2.0): обнаружение пересечения датированного разового будильника с периодами без
 * будильника. Чистая логика без Compose — покрыта обычными unit-тестами.
 *
 * Периоды НЕ глушат и НЕ переносят датированный звонок (решение D5): пользователь явно выбрал
 * дату. Пересечение — только повод показать предупреждение «оставить или убрать» в редакторе:
 * - при выборе даты, попадающей в уже существующий период будильника;
 * - при создании/правке периода, накрывающего уже выбранную дату (в том числе дату другого
 *   будильника — cross-alarm проверка D5/P3.5).
 *
 * Обе стороны используют один предикат включительного диапазона [fromEpochDay]..[toEpochDay].
 */
object DatedPeriodWarning {

    /** Периоды, накрывающие [epochDay] (границы включительно). */
    fun periodsCovering(
        periods: List<AlarmPeriod>,
        epochDay: Long
    ): List<AlarmPeriod> = periods.filter { covers(it, epochDay) }

    /** Накрывает ли период [period] день [epochDay] (границы включительно). */
    fun covers(period: AlarmPeriod, epochDay: Long): Boolean =
        epochDay in period.fromEpochDay..period.toEpochDay

    /**
     * Направление «создание/правка периода поверх существующего датированного»: накрывает ли
     * период [period] выбранную дату будильника [alarm]. null/false — запись не датированная.
     */
    fun periodCoversAlarm(period: AlarmPeriod, alarm: AlarmEntity): Boolean {
        val day = alarm.targetEpochDay ?: return false
        return covers(period, day)
    }

    /** Направление «создание датированного внутри периода»: дата будильника в одном из периодов. */
    fun alarmCoveredByPeriods(alarm: AlarmEntity, periods: List<AlarmPeriod>): Boolean {
        val day = alarm.targetEpochDay ?: return false
        return periodsCovering(periods, day).isNotEmpty()
    }

    /**
     * Дни, которые черновик [current] накрывает сверх уже сохранённых [saved].
     *
     * Сравнивается именно покрытие дней, а не записи: разрезанный, переименованный или
     * переставленный период, сохранивший прежние дни, новым покрытием не считается. Поэтому
     * правка соседнего периода не поднимает предупреждение о датированном будильнике, который
     * и раньше попадал в отпуск.
     */
    fun newlyCoveredPeriods(
        current: List<AlarmPeriod>,
        saved: List<AlarmPeriod>
    ): List<AlarmPeriod> = saved.fold(current) { remaining, period ->
        CalendarRangeEdits.removeFromPeriods(
            periods = remaining,
            fromEpochDay = period.fromEpochDay,
            toEpochDay = period.toEpochDay
        )
    }

    /**
     * Датированные будильники из [alarms], чья дата попадает в [periods] (границы включительно).
     *
     * [editingAlarmId] исключён: пересечение даты с периодами того же будильника показывает
     * отдельная карточка редактора ([alarmCoveredByPeriods]). Порядок — по дате, затем по id,
     * чтобы список в предупреждении был устойчивым.
     */
    fun datedCoveredBy(
        periods: List<AlarmPeriod>,
        alarms: List<AlarmEntity>,
        editingAlarmId: Long
    ): List<AlarmEntity> = alarms
        .filter { it.id != editingAlarmId && AlarmTimes.isDated(it) }
        .filter { alarm -> alarm.targetEpochDay?.let { day -> periods.any { covers(it, day) } } == true }
        .sortedWith(compareBy({ it.targetEpochDay }, { it.id }))

    /**
     * D5 (1.2.0, вариант б): cross-alarm проверка при сохранении периода.
     *
     * Период может создаваться позже датированного будильника, поэтому проверяются все
     * существующие датированные записи, а не только те, что попали в период при создании даты.
     * Предупреждение показывается только для дней, которые период накрывает впервые: повторное
     * сохранение уже известного пересечения не блокирует запись.
     */
    fun crossAlarmConflicts(
        currentPeriods: List<AlarmPeriod>,
        savedPeriods: List<AlarmPeriod>,
        alarms: List<AlarmEntity>,
        editingAlarmId: Long
    ): List<AlarmEntity> = datedCoveredBy(
        periods = newlyCoveredPeriods(currentPeriods, savedPeriods),
        alarms = alarms,
        editingAlarmId = editingAlarmId
    )
}
