package ru.titeha.shiftalarm.alarm

import ru.titeha.shiftalarm.data.AlarmEntity
import ru.titeha.shiftalarm.schedule.AlarmTimes

/**
 * P2 (1.2.0): подтверждение «пропустить следующий звонок» из списка — точная пара
 * `(alarmId, triggerAtMillis)`, выбранная в момент открытия диалога.
 *
 * Пара, а не «следующее событие»: между показом диалога и нажатием расписание, enabled или сама
 * запись могли измениться, и действие не должно молча переехать на другое срабатывание.
 */
data class SkipNextRequest(
    val alarmId: Long,
    val triggerAtMillis: Long,
)

/** Почему подтверждённое T не применено. Действие не переносится на другое событие. */
enum class SkipStaleReason {
    /** Будильник удалён между открытием диалога и подтверждением. */
    AlarmMissing,

    /** Будильник уже выключен (постоянно или из плашки) — пропускать нечего. */
    AlarmDisabled,

    /** Разовый будильник: пропуск из списка не предлагается, действует обычное выключение. */
    OneShot,

    /** Расписание/правки/отпуск сдвинули звонок: сохранённое T больше не актуальное событие. */
    NextMoved,

    /** Следующего непропущенного события нет или оно неизвестно — пропуск недоступен. */
    NextUnavailable,
}

/**
 * Результат операции пропуска. Исходы различимы, чтобы UI не выдавал отказ за успех:
 * - [Accepted] — DE-маркер подтверждён (skip состоялся). Возможные ошибки зеркала/перепланирования
 *   перечислены отдельными флагами и остаются видимыми: DE-факт уже принят и не откатывается;
 * - [AlreadySkipped] — тот же `(id, T)` уже пропущен: повтор подтверждения не пропускает следующее;
 * - [Stale] — подтверждение устарело, ничего не изменено;
 * - [DeRefused] — DE-запись не подтверждена: `enabled` не менялся, CE-зеркало не писалось.
 */
sealed interface SkipNextResult {
    data class Accepted(
        val request: SkipNextRequest,
        /** CE-зеркало не записано; DE-маркер авторитетен, reconcile добавит зеркало из DE. */
        val ceMirrorFailed: Boolean = false,
        /** Перепланирование бросило ошибку/не подтвердилось; DE-маркер сохранён. */
        val rescheduleFailed: Boolean = false,
    ) : SkipNextResult

    data class AlreadySkipped(val request: SkipNextRequest) : SkipNextResult

    data class Stale(
        val request: SkipNextRequest,
        val reason: SkipStaleReason,
    ) : SkipNextResult

    data class DeRefused(
        val request: SkipNextRequest,
        val marker: MarkerAddResult,
    ) : SkipNextResult
}

/**
 * Факты для решения по [SkipNextRequest]. Собираются из актуальных данных (не из снимка диалога):
 * запись, текущее непропущенное срабатывание и подтверждённый DE-маркер ровно этой пары.
 */
internal data class SkipNextFacts(
    val alarm: AlarmEntity?,
    val oneShot: Boolean,
    val currentNextMillis: Long?,
    val markerCommitted: Boolean,
)

/** Решение по подтверждению до любых мутаций. */
internal sealed interface SkipNextDecision {
    data object Proceed : SkipNextDecision

    data object AlreadySkipped : SkipNextDecision

    data class Stale(val reason: SkipStaleReason) : SkipNextDecision
}

/**
 * P2: применить ли подтверждённое T.
 *
 * Порядок проверок намеренный: идемпотентность маркера проверяется ДО устаревания. После принятого
 * пропуска «следующее» уже сдвинулось, поэтому повторная доставка того же подтверждения (двойное
 * нажатие, повтор из плашки) должна быть распознана как повтор — иначе она пропустила бы второе
 * событие. Явный новый выбор в свежем диалоге — это другое подтверждение с другим T.
 *
 * Точное совпадение `currentNextMillis == triggerAtMillis` — единственное доказательство, что T всё
 * ещё актуальное событие; любое расхождение (правка, выключение, отпуск, прошедшее время) = stale.
 */
internal fun skipNextDecision(
    request: SkipNextRequest,
    facts: SkipNextFacts,
): SkipNextDecision {
    if (facts.markerCommitted) return SkipNextDecision.AlreadySkipped

    val alarm = facts.alarm ?: return SkipNextDecision.Stale(SkipStaleReason.AlarmMissing)
    if (!alarm.enabled) return SkipNextDecision.Stale(SkipStaleReason.AlarmDisabled)
    if (facts.oneShot) return SkipNextDecision.Stale(SkipStaleReason.OneShot)

    val next = facts.currentNextMillis
        ?: return SkipNextDecision.Stale(SkipStaleReason.NextUnavailable)
    if (next != request.triggerAtMillis) return SkipNextDecision.Stale(SkipStaleReason.NextMoved)

    return SkipNextDecision.Proceed
}

/**
 * P2: единая граница операции «пропустить следующее срабатывание» без Android-зависимостей —
 * все эффекты инъекцией, поэтому порядок DE→CE→перепланирование и честность каждого исхода
 * покрываются обычными unit-тестами.
 *
 * Контракт порядка (A3):
 * 1. DE-маркер — recovery authority: только `Added` означает «пропуск принят». Отказ DE =
 *    [SkipNextResult.DeRefused], при этом `enabled` не меняется и CE-маркер НЕ пишется;
 * 2. CE Room — зеркало. Ошибка зеркала не откатывает DE-факт и не выдаётся за успех
 *    ([SkipNextResult.Accepted.ceMirrorFailed]);
 * 3. перепланирование — по union CE+DE. Сбой не снимает DE-маркер (старый trigger будет отклонён),
 *    виден вызывающему слою ([SkipNextResult.Accepted.rescheduleFailed]).
 *
 * Вызывается под `AlarmScheduler.RESCHEDULE_MUTEX` (см. `AlarmScheduler.skipNextOccurrence`):
 * два одновременных подтверждения одного T сериализуются, и второе видит уже записанный маркер.
 *
 * @param loadAlarm актуальная запись из Room (вне main thread).
 * @param loadNextMillis актуальное непропущенное срабатывание (union CE+DE) или null.
 * @param markerCommitted есть ли уже подтверждённый DE-маркер ровно этой пары.
 * @param commitMarker запись DE-маркера (с одной внеплановой уборкой при заполненной ёмкости).
 * @param writeCeMirror запись CE-зеркала; `false` — ошибка (DE-факт остаётся).
 * @param reschedule перепланирование; `false` — ошибка (DE-факт остаётся).
 */
internal suspend fun runSkipNext(
    request: SkipNextRequest,
    loadAlarm: suspend (Long) -> AlarmEntity?,
    loadNextMillis: suspend (AlarmEntity) -> Long?,
    markerCommitted: (SkipNextRequest) -> Boolean,
    commitMarker: suspend (SkipNextRequest) -> MarkerAddResult,
    writeCeMirror: suspend (SkipNextRequest) -> Boolean,
    reschedule: suspend (AlarmEntity) -> Boolean,
): SkipNextResult {
    val alarm = loadAlarm(request.alarmId)
    val oneShot = alarm != null && AlarmTimes.isOneShot(alarm)
    // Для выключенного/разового/отсутствующего расчёт не нужен: решение всё равно stale.
    val next = if (alarm != null && alarm.enabled && !oneShot) loadNextMillis(alarm) else null

    val decision = skipNextDecision(
        request = request,
        facts = SkipNextFacts(
            alarm = alarm,
            oneShot = oneShot,
            currentNextMillis = next,
            markerCommitted = markerCommitted(request),
        ),
    )

    return when (decision) {
        SkipNextDecision.AlreadySkipped -> SkipNextResult.AlreadySkipped(request)

        is SkipNextDecision.Stale -> SkipNextResult.Stale(request, decision.reason)

        SkipNextDecision.Proceed -> {
            // decision == Proceed гарантирует запись (см. skipNextDecision).
            val accepted = alarm ?: return SkipNextResult.Stale(
                request,
                SkipStaleReason.AlarmMissing,
            )

            val marker = commitMarker(request)
            if (marker != MarkerAddResult.Added) return SkipNextResult.DeRefused(request, marker)

            val ceMirrorFailed = !writeCeMirror(request)
            val rescheduleFailed = !reschedule(accepted)

            SkipNextResult.Accepted(
                request = request,
                ceMirrorFailed = ceMirrorFailed,
                rescheduleFailed = rescheduleFailed,
            )
        }
    }
}

/**
 * A3.4 (C4)/P2: запись DE-маркера с ОДНОЙ внеплановой уборкой при заполненной ёмкости.
 *
 * «Заполнено» ([MarkerAddResult.LimitReached]) и «ошибка записи» ([MarkerAddResult.WriteFailed]) —
 * разные события: только первое лечится уборкой. Повтор добавления ровно один, поэтому отказ
 * диска не превращается в цикл «уборка → повтор». Общий владелец правила для действия из плашки
 * (PreRing) и из списка: поведения две копии правила не дают.
 */
internal suspend fun commitSkipMarker(
    add: () -> MarkerAddResult,
    maintenance: suspend () -> MaintenanceOutcome,
    onMaintenance: (MaintenanceOutcome) -> Unit = {},
): MarkerAddResult {
    val first = add()
    if (markerAddRecovery(first) != MarkerAddRecovery.RetryAfterMaintenance) return first
    val outcome = maintenance()
    onMaintenance(outcome)
    return add()
}
