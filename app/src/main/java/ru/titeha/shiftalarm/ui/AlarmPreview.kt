package ru.titeha.shiftalarm.ui

import ru.titeha.shiftalarm.alarm.SkippedMarkersSnapshot
import ru.titeha.shiftalarm.data.AlarmEntity
import ru.titeha.shiftalarm.data.AlarmPeriod
import ru.titeha.shiftalarm.data.AlarmOverride
import ru.titeha.shiftalarm.schedule.AlarmInstant
import ru.titeha.shiftalarm.schedule.AlarmTimes
import ru.titeha.shiftalarm.schedule.ScheduleOverrides
import ru.titeha.shiftalarm.schedule.WorkWeek
import java.time.LocalDate
import java.time.LocalDateTime

/**
 * Значения строки «след:» для карточки списка — единственный владелец текста превью.
 *
 * Пока снимок DE-маркеров не загружен или недоступен, показывать рассчитанное время как достоверный
 * план нельзя: часть пропусков могла не дойти до CE (DE-success/CE-failure — допустимое состояние
 * recovery), поэтому UI сообщает ожидание/неизвестность вместо старого T.
 */
internal const val PREVIEW_PENDING = "след: уточняется…"

internal const val PREVIEW_UNKNOWN = "след: неизвестно"

/**
 * Ближайшее НЕпропущенное срабатывание для карточки: тот же [AlarmTimes.nextUnskipped], что и в
 * планировщике, с тем же union CE+DE. Календарный алгоритм не дублируется.
 *
 * [now] — начало текущей минуты (см. [rememberCurrentMinute]): карточки используют одну временную
 * точку, и уже прошедшее срабатывание не считается будущим.
 */
internal fun previewNextOccurrence(
    alarm: AlarmEntity,
    periods: List<AlarmPeriod>,
    overrides: List<ScheduleOverrides.DayOverride>,
    now: LocalDateTime,
    globalWeek: WorkWeek,
    skippedMillis: Set<Long>,
): LocalDateTime? = AlarmTimes.nextUnskipped(
    alarm = alarm,
    periods = periods,
    overrides = overrides,
    from = now,
    globalWeek = globalWeek,
    skippedMillis = skippedMillis,
)

/**
 * Текст строки «след:» или `null`, если строку показывать не нужно.
 *
 * [wallNowMillis] — настенное время на момент отрисовки: рассчитанное T, которое уже прошло,
 * не выдаётся за будущее (устаревший минутный тик или перевод часов).
 */
internal fun nextPreviewText(
    next: LocalDateTime?,
    markers: SkippedMarkersSnapshot,
    today: LocalDate,
    wallNowMillis: Long,
): String? = when (markers) {
    SkippedMarkersSnapshot.Loading -> PREVIEW_PENDING

    SkippedMarkersSnapshot.Unavailable -> PREVIEW_UNKNOWN

    is SkippedMarkersSnapshot.Loaded ->
        next?.takeIf { AlarmInstant.epochMilli(it) > wallNowMillis }
            ?.let { "след: ${formatPreviewNext(it, today)}" }
}

/** Формат подписи времени: «сегодня HH:mm» либо «dd.MM HH:mm». */
internal fun formatPreviewNext(value: LocalDateTime, today: LocalDate): String {
    val time = "%02d:%02d".format(value.hour, value.minute)
    return if (value.toLocalDate() == today) {
        "сегодня $time"
    } else {
        "%02d.%02d %s".format(value.dayOfMonth, value.monthValue, time)
    }
}
