package ru.titeha.shiftalarm.alarm

import ru.titeha.shiftalarm.data.SkippedAlarmOccurrence

/**
 * Единственный владелец объединения CE+DE пропусков по точной паре `(alarmId, triggerAtMillis)`.
 *
 * CE Room — зеркало, DE-маркер — recovery authority (A3): ни один путь не должен разрешить trigger,
 * помеченный в любом из хранилищ. Планировщик ([AlarmScheduler]) и превью списка используют этот же
 * union, поэтому «пропущено» означает одно и то же в расписании и в UI.
 */
object SkippedUnion {

    /**
     * Моменты (epoch millis) пропущенных срабатываний одного будильника из CE и DE.
     * Вход для [ru.titeha.shiftalarm.schedule.AlarmTimes.nextUnskipped].
     */
    fun millis(
        ceMillis: Collection<Long>,
        deMarkers: Collection<SkippedMarker>,
        alarmId: Long,
    ): Set<Long> =
        ceMillis.toSet() +
            deMarkers.asSequence()
                .filter { it.alarmId == alarmId }
                .map { it.triggerAtMillis }

    /**
     * Пропуски по всем будильникам (CE ∪ DE, без дублей) — пакетно, без запроса на карточку.
     * Пары сравниваются целиком, поэтому одинаковый момент у разных будильников не смешивается.
     */
    fun byAlarm(
        ce: Collection<SkippedAlarmOccurrence>,
        de: Collection<SkippedMarker>,
    ): Map<Long, Set<Long>> {
        val union = HashMap<Long, MutableSet<Long>>()
        ce.forEach { occurrence ->
            union.getOrPut(occurrence.alarmId) { HashSet() }
                .add(occurrence.triggerAtMillis)
        }
        de.forEach { marker ->
            union.getOrPut(marker.alarmId) { HashSet() }
                .add(marker.triggerAtMillis)
        }
        return union.mapValues { it.value.toSet() }
    }
}
