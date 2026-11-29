package ru.titeha.shiftalarm.alarm

/**
 * Один skip-маркер в device-protected хранилище: точная пара `(alarmId, triggerAtMillis)`.
 *
 * В отличие от [CachedAlarm], маркер не несёт ни метки, ни флага разового — это только факт
 * «это конкретное срабатывание пользователь пропустил из плашки». Пара точная, чтобы один и тот же
 * будильник мог иметь несколько пропущенных срабатываний (по одному на каждое время звонка).
 */
data class SkippedMarker(
    val alarmId: Long,
    val triggerAtMillis: Long,
)

/**
 * Кодек списка skip-маркеров (список ↔ строка). Чистый и версионированный, чтобы round-trip и
 * повреждённые данные проверялись обычными unit-тестами. Оба поля — числа, поэтому base64 не нужен.
 *
 * Формат: первая строка `v1`, далее по строке на маркер `alarmId|triggerAtMillis`.
 */
object DirectBootSkipCodec {
    private const val VERSION = "v1"

    fun encode(markers: List<SkippedMarker>): String = buildString {
        append(VERSION)
        markers.forEach { marker ->
            append('\n')
            append(marker.alarmId)
            append('|')
            append(marker.triggerAtMillis)
        }
    }

    fun decodeOrNull(encoded: String): List<SkippedMarker>? {
        return try {
            val lines = encoded.split('\n')
            if (lines.isEmpty() || lines[0] != VERSION) return null

            lines.drop(1)
                .filter { it.isNotEmpty() }
                .map { line ->
                    val parts = line.split('|')
                    require(parts.size == 2) { "Ожидалось 2 поля в записи skip-маркера." }
                    SkippedMarker(
                        alarmId = parts[0].toLong(),
                        triggerAtMillis = parts[1].toLong(),
                    )
                }
        } catch (_: Exception) {
            null
        }
    }
}

/**
 * Идемпотентная вставка маркера: повторная запись той же пары не дублирует её.
 * Чистая функция — RMW-логика [DirectBootAlarmStore] покрывается unit-тестами без Android.
 */
internal fun withSkipped(markers: List<SkippedMarker>, marker: SkippedMarker): List<SkippedMarker> =
    if (markers.any { it.alarmId == marker.alarmId && it.triggerAtMillis == marker.triggerAtMillis }) {
        markers
    } else {
        markers + marker
    }

/** Точечное удаление ровно одной пары `(alarmId, triggerAtMillis)`. */
internal fun withoutSkipped(
    markers: List<SkippedMarker>,
    alarmId: Long,
    triggerAtMillis: Long,
): List<SkippedMarker> =
    markers.filterNot { it.alarmId == alarmId && it.triggerAtMillis == triggerAtMillis }

/**
 * Удалить маркеры, чьё время строго раньше [cutoffMillis].
 *
 * Применяется только ПОСЛЕ успешной записи DE-плана (см. `AlarmScheduler.refreshDirectBootCache`):
 * прошедшие сверх грейса срабатывания гарантированно отсутствуют в новом плане, а locked-путь
 * отклоняет их и без маркера (по overdue-грейсу в `handleAlarmLocked`).
 */
internal fun withoutSkippedOlderThan(
    markers: List<SkippedMarker>,
    cutoffMillis: Long,
): List<SkippedMarker> =
    markers.filterNot { it.triggerAtMillis < cutoffMillis }

/** Пары `(alarmId, triggerAtMillis)` из маркеров — для точечной сверки DE-плана и missed. */
internal fun skippedPairs(markers: List<SkippedMarker>): Set<Pair<Long, Long>> =
    markers.map { it.alarmId to it.triggerAtMillis }.toSet()

/** A3.3: пары `(alarmId, triggerAtMillis)` текущего DE-плана — точная сверка с skip-маркерами. */
internal fun planPairs(cache: List<CachedAlarm>): Set<Pair<Long, Long>> =
    cache.map { it.alarmId to it.triggerAtMillis }.toSet()

/**
 * A3.4 (C4): результат добавления маркера.
 *
 * «Нет ёмкости» и «ошибка записи» — разные события: первое лечится безопасной уборкой и повтором,
 * второе повторять уборкой бессмысленно (и нельзя выдавать отказ диска за заполненный лимит).
 */
enum class MarkerAddResult {
    /** Маркер принят (в т.ч. идемпотентный повтор уже существующего). */
    Added,

    /** Лимит живых маркеров занят: операция отклонена без вытеснения уже принятых. */
    LimitReached,

    /** Запись не подтверждена (ошибка файла/атомарной замены): прежнее состояние сохранено. */
    WriteFailed,
}

/**
 * A3 (R1/R2): подтверждённое состояние DE skip-маркеров.
 *
 * Состояние обновляется **только при подтверждённой записи** (`persist` → `true`): при отказе
 * записи новый маркер не становится «видимым», и действие, объявленное неуспешным, не продолжает
 * фильтровать срабатывания. Чтение всегда возвращает последнее подтверждённое состояние.
 */
/**
 * Снимок подтверждённых DE skip-маркеров для UI.
 *
 * Публикуется единственным владельцем чтения — [DirectBootSkipStore] — и только по подтверждённым
 * данным (initial с диска/legacy либо успешный `commit`). Неуспешная запись снимок не меняет.
 */
sealed interface SkippedMarkersSnapshot {
    /** Файл ещё не прочитан: опираться на «пропусков нет» нельзя, превью ждёт снимок. */
    data object Loading : SkippedMarkersSnapshot

    /** Подтверждённые маркеры — ровно то, по чему принимают решения планировщик и locked-путь. */
    data class Loaded(val markers: List<SkippedMarker>) : SkippedMarkersSnapshot

    /** Файл повреждён/не декодируется: маркеры недоступны, превью не должно выдавать догадку за факт. */
    data object Unavailable : SkippedMarkersSnapshot
}

class SkipMarkerState(
    private val maxMarkers: Int,
    initial: List<SkippedMarker> = emptyList(),
) {
    private var confirmed: List<SkippedMarker> = initial

    /** Подтверждённые (commit=true) маркеры. */
    fun read(): List<SkippedMarker> = confirmed

    /**
     * Идемпотентно добавить маркер. [persist] записывает список и возвращает `true` только при
     * достоверной фиксации на диске. Отличает занятый лимит [maxMarkers] ([MarkerAddResult.LimitReached],
     * операция отклоняется без потери принятых) от неподтверждённой записи
     * ([MarkerAddResult.WriteFailed]).
     */
    fun add(marker: SkippedMarker, persist: (List<SkippedMarker>) -> Boolean): MarkerAddResult {
        if (confirmed.any { it == marker }) return MarkerAddResult.Added
        if (confirmed.size >= maxMarkers) return MarkerAddResult.LimitReached
        return if (commit(withSkipped(confirmed, marker), persist)) {
            MarkerAddResult.Added
        } else {
            MarkerAddResult.WriteFailed
        }
    }

    /** Удалить ровно одну пару; отсутствующая пара — не ошибка (идемпотентно). */
    fun remove(
        alarmId: Long,
        triggerAtMillis: Long,
        persist: (List<SkippedMarker>) -> Boolean,
    ): Boolean {
        val next = withoutSkipped(confirmed, alarmId, triggerAtMillis)
        if (next.size == confirmed.size) return true
        return commit(next, persist)
    }

    /** Удалить прошедшие маркеры (строго раньше [cutoffMillis]). */
    fun removeOlderThan(
        cutoffMillis: Long,
        persist: (List<SkippedMarker>) -> Boolean,
    ): Boolean {
        val next = withoutSkippedOlderThan(confirmed, cutoffMillis)
        if (next.size == confirmed.size) return true
        return commit(next, persist)
    }

    /** Перезаписать маркеры целиком. */
    fun write(markers: List<SkippedMarker>, persist: (List<SkippedMarker>) -> Boolean): Boolean =
        commit(markers, persist)

    private fun commit(
        next: List<SkippedMarker>,
        persist: (List<SkippedMarker>) -> Boolean,
    ): Boolean {
        val ok = persist(next)
        if (ok) confirmed = next
        return ok
    }
}

/**
 * A3.2a: политика DE skip-маркеров поверх атомарного файла [DirectBootSkipFile].
 *
 * Чистый (без `android.*`) seam: чтение/запись идёт в файл, идемпотентность, точечное удаление и
 * лимит — в [SkipMarkerState]. Используется android-обёрткой [DirectBootAlarmStore], а в тестах —
 * напрямую на временной директории.
 *
 * [onSnapshot] — единственная точка публикации подтверждённого снимка для UI: вызывается при
 * первичной загрузке (включая повреждённый файл) и после каждой успешной записи; отказ записи
 * снимок не меняет.
 */
class DirectBootSkipStore(
    directory: java.io.File,
    private val maxMarkers: Int,
    fileName: String = "skipped_v1",
    private val legacy: List<SkippedMarker> = emptyList(),
    private val onSnapshot: ((SkippedMarkersSnapshot) -> Unit)? = null,
) {
    private val file = DirectBootSkipFile.inDirectory(directory, fileName)
    private var state: SkipMarkerState? = null

    /** Подтверждённые маркеры. */
    fun read(): List<SkippedMarker> = state().read()

    /** Есть ли уже какой-либо snapshot на диске (для решения о legacy-импорте). */
    fun exists(): Boolean = file.exists()

    /** Повреждён ли основной/резервный файл (для диагностики — не скрывать как успешный пустой skip). */
    fun corrupted(): Boolean = file.read().corrupted

    /** Идемпотентно добавить маркер; результат отличает занятый лимит от ошибки записи. */
    fun add(marker: SkippedMarker): MarkerAddResult = state().add(marker) { persist(it) }

    /** Удалить ровно одну пару; `false` — запись не подтверждена. */
    fun remove(alarmId: Long, triggerAtMillis: Long): Boolean =
        state().remove(alarmId, triggerAtMillis) { persist(it) }

    /** Удалить прошедшие маркеры; `false` — запись не подтверждена. */
    fun removeOlderThan(cutoffMillis: Long): Boolean =
        state().removeOlderThan(cutoffMillis) { persist(it) }

    /** Перезаписать маркеры целиком; `false` — запись не подтверждена. */
    fun write(markers: List<SkippedMarker>): Boolean =
        state().write(markers) { persist(it) }

    /**
     * Перечитать файл с диска: снимок снова равен подтверждённому на диске состоянию
     * (старт процесса, возврат на экран). Нужно после неудачных записей и для reconciliation.
     */
    fun reload(): List<SkippedMarker> {
        state = null
        return state().read()
    }

    /**
     * Запись подтверждена — только тогда публикуем новый снимок. Отказ записи не должен
     * превращаться в «пропуск принят» (и в скрытое старое T как достоверный план).
     */
    private fun persist(next: List<SkippedMarker>): Boolean {
        val ok = file.write(next)
        if (ok) onSnapshot?.invoke(SkippedMarkersSnapshot.Loaded(next))
        return ok
    }

    /**
     * Инициализация состояния: файл (если есть) — авторитетен; иначе — [legacy] (in-memory защита
     * legacy-маркеров, пока первая запись не перенесёт их в файл). Так неудачный перенос legacy не
     * теряет защиту и не запрещает последующий перенос при первой успешной мутации.
     * Снимок публикуется сразу: [SkippedMarkersSnapshot.Unavailable] для повреждённого файла
     * (читать его как «пропусков нет» нельзя).
     */
    private fun state(): SkipMarkerState {
        state?.let { return it }
        val read = file.read()
        val initial = if (file.exists()) read.markers else legacy
        return SkipMarkerState(maxMarkers, initial).also {
            state = it
            onSnapshot?.invoke(
                if (read.corrupted) {
                    SkippedMarkersSnapshot.Unavailable
                } else {
                    SkippedMarkersSnapshot.Loaded(initial)
                }
            )
        }
    }
}
