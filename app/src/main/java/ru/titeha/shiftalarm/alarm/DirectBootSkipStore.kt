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
 * В A3.2 эта функция НЕ применяется автоматически для DE-маркеров: безопасная ограниченная
 * retention для поздней доставки intent не определена (см. отчёт A3.2). Функция оставлена чистой,
 * чтобы правило очистки было проверяемо и готово к включению после решения владельца.
 */
internal fun withoutSkippedOlderThan(
    markers: List<SkippedMarker>,
    cutoffMillis: Long,
): List<SkippedMarker> =
    markers.filterNot { it.triggerAtMillis < cutoffMillis }

/**
 * Ограничить хранилище последними [max] маркерами — защита device-protected prefs от
 * неограниченного роста (bounded storage). Старейшие вытесняются последними.
 */
internal fun boundedSkipped(markers: List<SkippedMarker>, max: Int): List<SkippedMarker> =
    markers.takeLast(max)

/** Пары `(alarmId, triggerAtMillis)` из маркеров — для точечной сверки DE-плана и missed. */
internal fun skippedPairs(markers: List<SkippedMarker>): Set<Pair<Long, Long>> =
    markers.map { it.alarmId to it.triggerAtMillis }.toSet()
