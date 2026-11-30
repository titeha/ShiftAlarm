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

/**
 * P2 (1.2.0): что диалог выключения может предложить как «пропустить следующий звонок».
 *
 * [triggerAtMillis] — ровно то T, которое показано пользователю и уйдёт в подтверждение (snapshot
 * диалога, а не автоматически переписанный preview). `null` — пропуск недоступен, причина в
 * [unavailableReason]; постоянное выключение остаётся отдельным выбором.
 */
internal data class SkipNextOffer(
    val triggerAtMillis: Long? = null,
    val timeText: String? = null,
    val unavailableReason: String? = null,
) {
    val available: Boolean get() = triggerAtMillis != null
}

/**
 * Текст даты/времени для подтверждения пропуска: без года, если год текущий; время обязательно.
 * Формат отличен от «след:», потому что событие может быть не завтра (сменный график, отпуск).
 */
internal fun skipOccurrenceText(value: LocalDateTime, today: LocalDate): String {
    val time = "%02d:%02d".format(value.hour, value.minute)
    val date = when {
        value.toLocalDate() == today -> "сегодня"
        value.year == today.year -> "%02d.%02d".format(value.dayOfMonth, value.monthValue)
        else -> "%02d.%02d.%d".format(value.dayOfMonth, value.monthValue, value.year)
    }
    return "$date в $time"
}

/**
 * P2: доступен ли пропуск из диалога выключения и с каким T.
 *
 * Пропуск не предлагается, если:
 * - будильник разовый — для него сохраняется прежнее выключение целиком ([SkipNextOffer.unavailableReason]);
 * - снимок DE-маркеров ещё не загружен или повреждён: в этом случае «следующее» неизвестно
 *   достоверно, и догадка не выдаётся за подтверждённое действие;
 * - ближайшего непропущенного срабатывания нет или оно уже прошло по настенным часам.
 */
internal fun skipNextOffer(
    alarm: AlarmEntity,
    next: LocalDateTime?,
    markers: SkippedMarkersSnapshot,
    today: LocalDate,
    wallNowMillis: Long,
): SkipNextOffer {
    if (AlarmTimes.isOneShot(alarm)) {
        return SkipNextOffer(
            unavailableReason = "Разовый будильник выключается только целиком."
        )
    }
    when (markers) {
        SkippedMarkersSnapshot.Loading -> return SkipNextOffer(
            unavailableReason = "Данные о звонках ещё загружаются — попробуйте через секунду."
        )

        SkippedMarkersSnapshot.Unavailable -> return SkipNextOffer(
            unavailableReason = "Не удалось прочитать данные о звонках — выключить ближайший нельзя."
        )

        is SkippedMarkersSnapshot.Loaded -> Unit
    }
    val atMillis = next
        ?.takeIf { AlarmInstant.epochMilli(it) > wallNowMillis }
        ?.let { AlarmInstant.epochMilli(it) }
        ?: return SkipNextOffer(
            unavailableReason = "Ближайший звонок неизвестен — выключить его нельзя."
        )
    return SkipNextOffer(
        triggerAtMillis = atMillis,
        timeText = skipOccurrenceText(next, today),
    )
}
