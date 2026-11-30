package ru.titeha.shiftalarm.ui

import ru.titeha.shiftalarm.data.AlarmEntity
import ru.titeha.shiftalarm.data.AlarmPeriod

/**
 * D5 (1.2.0): обнаружение пересечения датированного разового будильника с периодами без
 * будильника. Чистая логика без Compose — покрыта обычными unit-тестами.
 *
 * Периоды НЕ глушат и НЕ переносят датированный звонок (решение D5): пользователь явно выбрал
 * дату. Пересечение — только повод показать предупреждение «оставить или убрать» в редакторе:
 * - при выборе даты, попадающей в уже существующий период будильника;
 * - при создании/правке периода, накрывающего уже выбранную дату.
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
}
