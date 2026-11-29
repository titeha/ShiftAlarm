package ru.titeha.shiftalarm.alarm

import android.content.Context
import android.util.Log
import androidx.core.content.edit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.nio.charset.StandardCharsets
import java.util.Base64

/**
 * Одна запись кэша ближайших звонков: чего достаточно, чтобы ПЕРЕВЫСТАВИТЬ будильник вслепую,
 * не обращаясь к базе (которая до разблокировки устройства недоступна).
 */
data class CachedAlarm(
    val alarmId: Long,
    val triggerAtMillis: Long,
    val label: String,
    /** AUD-2: разовый будильник — после locked-срабатывания следующее звонок не ставится. */
    val oneShot: Boolean = false,
)

/**
 * Кодек кэша ближайших звонков (список ↔ строка). Чистый и версионированный, поэтому round-trip и
 * повреждённые данные проверяются обычными unit-тестами. Метка кодируется URL-safe Base64, чтобы не
 * конфликтовать с разделителями.
 *
 * Формат текущей версии `v2`: первая строка `v2`, далее по строке на запись
 * `id|millis|base64url(label)|oneShot`, где `oneShot` — `0`/`1`.
 *
 * Обратная совместимость: понимается и старый `v1` (`id|millis|base64url(label)`, без флага), потому
 * что в prefs пользователя могли остаться данные, записанные предыдущей версией приложения.
 */
object DirectBootAlarmCacheCodec {
    private const val VERSION_V1 = "v1"
    private const val VERSION_V2 = "v2"

    private fun b64(value: String): String =
        Base64.getUrlEncoder().withoutPadding()
            .encodeToString(value.toByteArray(StandardCharsets.UTF_8))

    private fun unb64(value: String): String =
        String(Base64.getUrlDecoder().decode(value), StandardCharsets.UTF_8)

    fun encode(alarms: List<CachedAlarm>): String = buildString {
        append(VERSION_V2)
        alarms.forEach { alarm ->
            append('\n')
            append(alarm.alarmId)
            append('|')
            append(alarm.triggerAtMillis)
            append('|')
            append(b64(alarm.label))
            append('|')
            append(if (alarm.oneShot) "1" else "0")
        }
    }

    fun decodeOrNull(encoded: String): List<CachedAlarm>? {
        return try {
            val lines = encoded.split('\n')
            when (lines.firstOrNull()) {
                VERSION_V2 -> lines.drop(1)
                    .filter { it.isNotEmpty() }
                    .map { line ->
                        val parts = line.split('|')
                        require(parts.size == 4) { "Ожидалось 4 поля в записи кэша v2." }
                        CachedAlarm(
                            alarmId = parts[0].toLong(),
                            triggerAtMillis = parts[1].toLong(),
                            label = unb64(parts[2]),
                            oneShot = parts[3] == "1",
                        )
                    }

                VERSION_V1 -> lines.drop(1)
                    .filter { it.isNotEmpty() }
                    .map { line ->
                        val parts = line.split('|')
                        require(parts.size == 3) { "Ожидалось 3 поля в записи кэша v1." }
                        CachedAlarm(
                            alarmId = parts[0].toLong(),
                            triggerAtMillis = parts[1].toLong(),
                            label = unb64(parts[2]),
                        )
                    }

                else -> null
            }
        } catch (_: Exception) {
            null
        }
    }
}

/**
 * Device-protected хранилище кэша ближайших звонков.
 *
 * Пишется в credential-НЕзависимое (device-protected) хранилище через
 * [Context.createDeviceProtectedStorageContext], поэтому доступно ещё ДО ввода пин-кода —
 * `directBootAware`-ресивер читает его при `LOCKED_BOOT_COMPLETED` и перевыставляет будильники,
 * не трогая Room (та до разблокировки недоступна).
 */
/**
 * Детект пропущенных звонков по старому кэшу (TL02): записи, чьё время прошло больше чем на
 * [graceMs], а приложение не отработало срабатывание (при штатном звонке кэш обновился бы).
 * Чистая функция — покрыта unit-тестами; вызывать ДО любой перезаписи кэша
 * (см. `AlarmScheduler.collectMissed`), иначе перезапись скроет просроченные записи.
 */
internal fun staleMissed(
  cache: List<CachedAlarm>,
  nowMillis: Long,
  graceMs: Long
): List<CachedAlarm> = cache.filter { it.triggerAtMillis < nowMillis - graceMs }

/**
 * A3: просроченные записи кэша, НЕ покрытые skip-маркером. Пользовательский skip не должен
 * превращаться в ложную missed-карточку (D2). Сверка — по точной паре `(alarmId, triggerAtMillis)`.
 */
internal fun missedExcludingSkipped(
  cache: List<CachedAlarm>,
  skipped: Set<Pair<Long, Long>>,
  nowMillis: Long,
  graceMs: Long
): List<CachedAlarm> = cache.filter {
  it.triggerAtMillis < nowMillis - graceMs && (it.alarmId to it.triggerAtMillis) !in skipped
}

/** A3: DE-план без skip-маркеров (по точной паре `(alarmId, triggerAtMillis)`). */
internal fun excludingSkipped(
  cache: List<CachedAlarm>,
  skipped: Set<Pair<Long, Long>>
): List<CachedAlarm> = cache.filterNot { (it.alarmId to it.triggerAtMillis) in skipped }

/**
 * AUD-2: собрать записи плана одного будильника из списка будущих моментов срабатывания.
 * Чистая функция — покрыта unit-тестами; разовый будильник несёт флаг [CachedAlarm.oneShot].
 */
internal fun planEntries(
  alarmId: Long,
  label: String,
  nextMillis: List<Long>,
  oneShot: Boolean,
): List<CachedAlarm> = nextMillis.map { millis ->
  CachedAlarm(alarmId = alarmId, triggerAtMillis = millis, label = label, oneShot = oneShot)
}

/**
 * AUD-13 (R-04): выбрать подмножество плана так, чтобы у КАЖДОГО будильника (с ближайшим
 * срабатыванием в горизонте) была хотя бы одна запись. Сначала берём ближайшую запись каждого
 * будильника, затем добираем остальные записи (до [maxPerAlarm] на будильник) по времени, пока
 * не исчерпан бюджет [maxTotal].
 *
 * Если будильников больше [maxTotal] (мягкий лимит), возвращаем их все по одной: молча отбрасывать
 * recovery-запись будильника нельзя. Размер DE-prefs при этом ограничен числом будильников
 * пользователя.
 */
internal fun selectPlanEntries(
  perAlarm: List<List<CachedAlarm>>,
  maxPerAlarm: Int,
  maxTotal: Int,
): List<CachedAlarm> {
  val trimmed = perAlarm.map { it.take(maxPerAlarm) }.filter { it.isNotEmpty() }
  val mandatory = trimmed.map { it.first() }
  val budget = (maxTotal - mandatory.size).coerceAtLeast(0)
  val extras = trimmed
    .flatMap { it.drop(1) }
    .sortedBy { it.triggerAtMillis }
    .take(budget)
  return (mandatory + extras).sortedBy { it.triggerAtMillis }
}

/**
 * AUD-2: ближайшая будущая (строго позже [nowMillis]) запись этого будильника.
 * Нужна locked-пути, чтобы после срабатывания поставить следующее звонок без Room.
 */
internal fun nextCached(
  cache: List<CachedAlarm>,
  alarmId: Long,
  nowMillis: Long,
): CachedAlarm? = cache
  .filter { it.alarmId == alarmId && it.triggerAtMillis > nowMillis }
  .minByOrNull { it.triggerAtMillis }

/**
 * A3: ближайшая будущая НЕпропущенная запись этого будильника. [skippedMillis] — trigger-времена
 * этого же будильника, помеченные skip-маркером (DE или union CE+DE).
 */
internal fun nextCachedUnskipped(
  cache: List<CachedAlarm>,
  alarmId: Long,
  nowMillis: Long,
  skippedMillis: Set<Long>,
): CachedAlarm? = cache
  .filter { it.alarmId == alarmId && it.triggerAtMillis > nowMillis && it.triggerAtMillis !in skippedMillis }
  .minByOrNull { it.triggerAtMillis }

/**
 * A3: выбор ближайшей допустимой записи будильника для re-arm из кэша (locked boot): не просрочена
 * сверх [graceMs] и не помечена skip-маркером.
 */
internal fun rearmCandidate(
  entries: List<CachedAlarm>,
  skippedMillis: Set<Long>,
  nowMillis: Long,
  graceMs: Long,
): CachedAlarm? = entries
  .filter { it.triggerAtMillis >= nowMillis - graceMs && it.triggerAtMillis !in skippedMillis }
  .minByOrNull { it.triggerAtMillis }

/**
 * AUD-2: убрать ровно сработавшую запись и сохранить остальные записи того же будильника.
 *
 * Сначала ищем запись с точным временем срабатывания; если exact нет (locked re-arm мог сдвинуть
 * звонок на "сейчас") — убираем самую раннюю запись этого будильника не позже сработавшего времени.
 */
internal fun removeFired(
  cache: List<CachedAlarm>,
  alarmId: Long,
  firedAtMillis: Long,
): List<CachedAlarm> {
  val exact = cache.indexOfFirst { it.alarmId == alarmId && it.triggerAtMillis == firedAtMillis }
  val index = if (exact >= 0) {
    exact
  } else {
    cache.indices
      .filter { cache[it].alarmId == alarmId && cache[it].triggerAtMillis <= firedAtMillis }
      .minByOrNull { cache[it].triggerAtMillis }
      ?: return cache
  }
  return cache.filterIndexed { i, _ -> i != index }
}

/**
 * AUD-3 (B-05): убрать все записи будильника из базового кэша плана (сработал/удалён/выключен).
 * Чистая функция — вне Android, чтобы RMW было чем покрыть тестами.
 */
internal fun withoutBase(cache: List<CachedAlarm>, alarmId: Long): List<CachedAlarm> =
  cache.filterNot { it.alarmId == alarmId }

/**
 * D5.3/F1: снятие id из DE-плана с учётом подтверждённости записи.
 *
 * `SharedPreferences.commit() == false` уже меняет память: чтение возвращает план **без** записи,
 * хотя на диске она осталась. Поэтому «в памяти ничего не изменилось» само по себе не доказывает,
 * что на диске записи нет: при неподтверждённом плане такой вызов обязан вернуть `false`
 * (отказ), а не разрешить удаление CE-записи — иначе после ребута старый план вернёт удалённый
 * будильник в locked-путь (дефект D5.3).
 *
 * `before` — план в памяти (может быть «грязным» после неуспешной записи); `planConfirmed` —
 * доверяем ли памяти как подтверждённому состоянию диска (см. [PlanWriteState]).
 */
internal fun removeAllOutcome(
  before: List<CachedAlarm>,
  planConfirmed: Boolean,
  persist: (List<CachedAlarm>) -> Boolean,
  alarmId: Long,
): Boolean {
  val after = withoutBase(before, alarmId)
  if (after == before) return planConfirmed
  return persist(after)
}

/** AUD-3: вставить/обновить снуз-запись будильника (один активный снуз на будильник). */
internal fun withSnooze(snoozes: List<CachedAlarm>, snooze: CachedAlarm): List<CachedAlarm> =
  snoozes.filterNot { it.alarmId == snooze.alarmId } + snooze

/** AUD-3: убрать снуз-запись будильника. */
internal fun withoutSnooze(snoozes: List<CachedAlarm>, alarmId: Long): List<CachedAlarm> =
  snoozes.filterNot { it.alarmId == alarmId }

/** AUD-3: добавить пропущенные к накопленным, храня последние [max]. */
internal fun withMissed(
  existing: List<CachedAlarm>,
  missed: List<CachedAlarm>,
  max: Int,
): List<CachedAlarm> = (existing + missed).takeLast(max)

class DirectBootAlarmStore(context: Context) {
    private val deContext = context.applicationContext
        .createDeviceProtectedStorageContext()
    private val prefs = deContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private val deDir = deContext.filesDir

    /**
     * AUD-3: запись плана целиком. Критичная — `commit()` (последующий [read] должен видеть
     * результат). Всё — в критическом участке под общим замком [LOCK].
     */
    fun write(alarms: List<CachedAlarm>): Boolean = synchronized(LOCK) {
        writeBaseLocked(alarms)
    }

    fun read(): List<CachedAlarm> = synchronized(LOCK) { readBaseLocked() }

    /**
     * AUD-2: убрать из плана ровно сработавшую запись, сохранив будущие записи этого будильника
     * (следующее срабатывание ставится из них в locked-пути).
     * AUD-3: RMW под общим замком, `commit()` — от удаления зависит постановка следующего звонка.
     */
    fun removeFired(alarmId: Long, firedAtMillis: Long) = synchronized(LOCK) {
        writeBaseLocked(removeFired(readBaseLocked(), alarmId, firedAtMillis))
    }

    /**
     * A3.3: убрать из DE-плана ВСЕ записи будильника, который больше не должен звонить
     * (завершённый разовый, удалённый участник группы). `false` — запись не подтверждена, старый
     * план остаётся авторитетным для locked boot.
     *
     * Пишем только при реальном изменении и только по известному плану: повреждённое значение
     * декодируется в пустой список, поэтому отсутствие записей трактуется как «уже снято» и не
     * стирает чужой план перезаписью.
     * D5.3/F1: «изменений нет» засчитывается только для подтверждённого плана — после
     * `commit=false` память уже без записи, а на диске она осталась, и повтор не должен выдавать
     * успех без подтверждённой записи (см. [removeAllOutcome]).
     */
    fun removeAll(alarmId: Long): Boolean = synchronized(LOCK) {
        removeAllOutcome(
            before = readBaseLocked(),
            planConfirmed = planState.isConfirmed,
            persist = { next -> writeBaseLocked(next) },
            alarmId = alarmId,
        )
    }

    /**
     * AUD-2: отметить, что разовый будильник прозвонил до разблокировки. Room недоступна, поэтому
     * отметка живёт в device-protected хранилище и применяется при `USER_UNLOCKED`.
     * AUD-3: RMW под общим замком, `commit()` — отметка не должна потеряться до разблокировки.
     */
    fun markOneShotFired(alarmId: Long) = synchronized(LOCK) {
        writeFiredOneShotsLocked(readFiredOneShotsLocked() + alarmId.toString())
    }

    /** AUD-2: id разовых будильников, прозвонивших в locked-режиме и ждущих применения. */
    fun readFiredOneShots(): List<Long> = synchronized(LOCK) {
        readFiredOneShotsLocked().mapNotNull(String::toLongOrNull)
    }

    /**
     * AUD-2: снять отметку разового после применения (выключение/удаление по Room).
     * AUD-3: RMW под общим замком, `commit()`.
     */
    fun clearFiredOneShot(alarmId: Long) = synchronized(LOCK) {
        writeFiredOneShotsLocked(readFiredOneShotsLocked() - alarmId.toString())
    }

    /**
     * Отложенные (снуз) звонки — отдельный список, чтобы перевыставление после ребута внутри снуз-окна
     * не теряло звонок. Тот же формат [CachedAlarm]; принадлежность к снузу задаётся самим списком.
     */
    fun readSnoozes(): List<CachedAlarm> = synchronized(LOCK) { readSnoozesLocked() }

    /** Вставить/обновить снуз-звонок. AUD-3: RMW под общим замком, `commit()`. */
    fun putSnooze(snooze: CachedAlarm): Boolean = synchronized(LOCK) {
        writeSnoozesLocked(withSnooze(readSnoozesLocked(), snooze))
    }

    /** Убрать снуз-звонок. AUD-3: RMW под общим замком, `commit()`. */
    fun removeSnooze(alarmId: Long): Boolean = synchronized(LOCK) {
        writeSnoozesLocked(withoutSnooze(readSnoozesLocked(), alarmId))
    }

    /** Пропущенные звонки (обнаружены как «застрявшие» в кэше после гэпа), для показа пользователю. */
    fun readMissed(): List<CachedAlarm> = synchronized(LOCK) { readMissedLocked() }

    /** Добавить пропущенные к уже накопленным (последние [MAX_MISSED]). AUD-3: RMW, `commit()`. */
    fun addMissed(missed: List<CachedAlarm>) = synchronized(LOCK) {
        if (missed.isEmpty()) return@synchronized
        prefs.edit(commit = true) {
            putString(
                KEY_MISSED,
                DirectBootAlarmCacheCodec.encode(withMissed(readMissedLocked(), missed, MAX_MISSED)),
            )
        }
    }

    fun clearMissed() = synchronized(LOCK) {
        prefs.edit(commit = true) { remove(KEY_MISSED) }
    }

    // --- A3: skip-маркеры (DE recovery authority) ---

    /** Skip-маркеры: точные пары `(alarmId, triggerAtMillis)`. Только подтверждённое состояние. */
    fun readSkipped(): List<SkippedMarker> = synchronized(LOCK) { skipStore().read() }

    /**
     * Перечитать DE skip-маркеры с диска и опубликовать подтверждённый снимок в
     * [skippedMarkers] — для старта процесса и возврата на экран (resume reconciliation).
     * Вызывать вне main thread: читает файл/legacy prefs под общим [LOCK].
     */
    fun refreshSkippedSnapshot() {
        synchronized(LOCK) { skipStore().reload() }
    }

    /**
     * Идемпотентно добавить skip-маркер. A3.2a: атомарная запись в файл с явным результатом.
     * A3.4 (C4): результат отличает занятый лимит ([MarkerAddResult.LimitReached]) от
     * неподтверждённой записи ([MarkerAddResult.WriteFailed]) — только первое лечится уборкой.
     */
    fun addSkipped(alarmId: Long, triggerAtMillis: Long): MarkerAddResult = synchronized(LOCK) {
        skipStore().add(SkippedMarker(alarmId, triggerAtMillis))
    }

    /**
     * A3.4 (C3): убрать маркеры, которые больше никого не защищают ([markersToRemove]).
     *
     * Читает **тот же** DE-план, которым пользуются детектор пропусков и locked-путь, и
     * подтверждённое состояние маркеров — всё под общим [LOCK], поэтому план и маркеры не могут
     * измениться между вычислением и записью (нет lost update и нет «удалили по устаревшему плану»).
     *
     * A3.4 (F-C5-1): подтверждённость плана перепроверяется здесь, под тем же [LOCK], до чтения
     * плана и маркеров ([pruneSkipMarkers]). Значение, которое передаётся в `runMaintenance`, было
     * прочитано до suspend-чтения списка будильников; за это время конкурентный receiver мог
     * записать план с `commit=false` (в памяти пары нет, на диске есть). По такому плану уборка
     * запрещена: маркеры остались бы D2-guard, а не были бы удалены.
     *
     * `true` — удалять было нечего ИЛИ новая версия подтверждена. `false` — запись не подтверждена
     * ИЛИ план не подтверждён к моменту уборки: маркеры остались прежними (подтверждённый снимок
     * [SkipMarkerState] меняется только при успехе), отметка успешной уборки не пишется.
     */
    fun pruneSkipped(
        nowMillis: Long,
        existingAlarmIds: Set<Long>,
        windowMs: Long = FiringPolicy.FRESHNESS_WINDOW_MS,
    ): Boolean = synchronized(LOCK) {
        val store = skipStore()
        val result = pruneSkipMarkers(
            // Финальный гейт F-C5-1: читается ЗДЕСЬ, под store LOCK.
            planConfirmed = planState.isConfirmed,
            readMarkers = { store.read() },
            readPlanPairs = { planPairs(readBaseLocked()) },
            existingAlarmIds = existingAlarmIds,
            nowMillis = nowMillis,
            persist = { next -> store.write(next) },
            windowMs = windowMs,
        )
        when (result.status) {
            SkipPruneStatus.PlanNotConfirmed -> Log.w(
                TAG,
                "skip-маркеры: план не подтверждён записью (commit=false) — уборка отменена",
            )

            SkipPruneStatus.WriteFailed -> Log.w(
                TAG,
                "skip-маркеры: уборка не подтверждена (commit=false) — оставлено прежнее состояние",
            )

            SkipPruneStatus.Saved -> Log.i(
                TAG,
                "skip-маркеры: убрано ${result.removedCount} (retention)",
            )

            SkipPruneStatus.NothingToRemove -> Unit
        }
        return@synchronized result.status.isClean
    }

    /**
     * A3.4 (C4): отметка последней **успешной** уборки маркеров (wall clock, мс) или `null`.
     *
     * Живёт в device-protected prefs рядом с планом: доступна в обоих режимах и переживает процесс/
     * ребут. Откат часов не мешает обслуживанию — [SkipMaintenance.isDue] считает такую отметку due.
     */
    fun readMaintenanceStamp(): Long? = synchronized(LOCK) {
        stampState.read {
            if (prefs.contains(KEY_MAINTENANCE)) prefs.getLong(KEY_MAINTENANCE, 0L) else null
        }
    }

    /**
     * Записать отметку успешной уборки. `false` — запись не подтверждена: тогда следующий запуск
     * снова due, а уборка повторится идемпотентно (неуспех не выдаём за успех).
     */
    fun writeMaintenanceStamp(atMillis: Long): Boolean = synchronized(LOCK) {
        val ok = prefs.edit().putLong(KEY_MAINTENANCE, atMillis).commit()
        // A3.4 (R-C4-2): подтверждённую отметку двигаем только при успешной записи. При commit=false
        // память prefs уже содержит новое значение, но throttle по нему включать нельзя — иначе
        // неуспех превращался бы в «уборка сделана», и повтор бы не случился.
        stampState.onWrite(ok, atMillis)
        if (!ok) Log.w(TAG, "DirectBootAlarmStore: отметка уборки не записана (commit=false)")
        ok
    }

    // --- вспомогательные чтения/записи: вызывать ТОЛЬКО под замком [LOCK] ---

    private fun readBaseLocked(): List<CachedAlarm> = decodeLocked(KEY)

    @Suppress("UseKtx")
    private fun writeBaseLocked(alarms: List<CachedAlarm>): Boolean {
        // AUD-14 (R-06): явный commit() — результат проверяется, чтобы не выдать «сохранено»
        // при отказе записи (KTX edit(commit = true) возвращает Unit).
        val ok = prefs.edit().putString(KEY, DirectBootAlarmCacheCodec.encode(alarms)).commit()
        // A3.4 (R-C4-1): commit=false уже изменил prefs В ПАМЯТИ — подтверждённость плана
        // запоминаем отдельно, иначе уборка маркеров опёрлась бы на план, которого нет на диске.
        planState.onWrite(ok)
        if (!ok) Log.w(TAG, "DirectBootAlarmStore: план срабатываний не записан (commit=false)")
        return ok
    }

    /**
     * A3.4 (R-C4-1): можно ли доверять плану в памяти как подтверждённому.
     *
     * `true` — план либо ещё не писали в этом процессе (память загружена с диска), либо последняя
     * запись подтверждена. `false` — последняя запись плана не подтвердилась: память могла разойтись
     * с диском, и уборка маркеров по такому плану запрещена (после ребута диск вернёт прежний план).
     */
    fun planConfirmed(): Boolean = synchronized(LOCK) { planState.isConfirmed }

    private fun readSnoozesLocked(): List<CachedAlarm> = decodeLocked(KEY_SNOOZE)

    private fun writeSnoozesLocked(snoozes: List<CachedAlarm>): Boolean {
        val ok = prefs.edit().putString(KEY_SNOOZE, DirectBootAlarmCacheCodec.encode(snoozes)).commit()
        if (!ok) Log.w(TAG, "DirectBootAlarmStore: snooze cache not written (commit=false)")
        return ok
    }

    private fun readMissedLocked(): List<CachedAlarm> = decodeLocked(KEY_MISSED)

    /** Legacy: старый SharedPreferences-ключ `skipped_v1` (initial при отсутствии файла). */
    private fun readSkippedLocked(): List<SkippedMarker> =
        prefs.getString(KEY_SKIPPED, null)
            ?.let { DirectBootSkipCodec.decodeOrNull(it) }
            ?: emptyList()

    private fun readFiredOneShotsLocked(): Set<String> =
        prefs.getStringSet(KEY_FIRED_ONESHOT, emptySet()).orEmpty()

    private fun writeFiredOneShotsLocked(ids: Set<String>) {
        prefs.edit(commit = true) { putStringSet(KEY_FIRED_ONESHOT, ids) }
    }

    private fun decodeLocked(key: String): List<CachedAlarm> =
        prefs.getString(key, null)
            ?.let { DirectBootAlarmCacheCodec.decodeOrNull(it) }
            ?: emptyList()

    /**
     * Глобальный (на процесс) атомарный файловый skip-store. Инициализируется с диска один раз;
     * legacy `skipped_v1` из SharedPreferences передаётся как initial и используется только если
     * файла ещё нет (первая успешная запись перенесёт его в файл). Старое представление не удаляется.
     */
    private fun skipStore(): DirectBootSkipStore {
        sharedSkipStore?.let { return it }
        val store = DirectBootSkipStore(
            directory = deDir,
            maxMarkers = MAX_SKIPPED_MARKERS,
            legacy = readSkippedLocked(),
            // Единственная точка публикации снимка для UI: initial с диска и каждая успешная запись.
            onSnapshot = { snapshot -> skippedSnapshot.value = snapshot },
        )
        if (store.corrupted()) {
            Log.w(TAG, "DirectBootAlarmStore: skip-файл повреждён — прочитан из backup/пусто")
        }
        sharedSkipStore = store
        return store
    }

    internal companion object {
        /**
         * AUD-3: общий замок на ВСЕ экземпляры [DirectBootAlarmStore] (receiver/service/scheduler/
         * UI создают много объектов). [DirectBootEventBuffer] держит отдельный замок, хотя prefs-файл
         * общий: они пишут разные ключи (`cache_v1`/`snoozes_v1`/`missed_v1` vs `events_v1`), гонка
         * по разным ключам не опасна и допускается сознательно.
         */
        private val LOCK = Any()
        const val TAG = "DirectBootAlarmStore"
        const val PREFS = "direct_boot_alarms"
        const val KEY = "cache_v1"
        const val KEY_MISSED = "missed_v1"
        const val KEY_SNOOZE = "snoozes_v1"
        const val KEY_FIRED_ONESHOT = "fired_oneshot_v1"
        const val KEY_SKIPPED = "skipped_v1"
        const val KEY_MAINTENANCE = "maintenance_v1"
        const val MAX_MISSED = 10

        /** A3: лимит skip-маркеров в device-protected файле (bounded storage). */
        const val MAX_SKIPPED_MARKERS = 200

        /**
         * A3 (R1): глобальный (на процесс) атомарный файловый skip-store — общий для всех экземпляров
         * [DirectBootAlarmStore] (receiver/scheduler/UI создают их много). Синхронизация — под [LOCK].
         */
        private var sharedSkipStore: DirectBootSkipStore? = null

        /** A3.4 (R-C4-1): подтверждённость плана в памяти процесса (общая для всех экземпляров). */
        private val planState = PlanWriteState()

        /** A3.4 (R-C4-2): подтверждённая отметка успешной уборки (общая для всех экземпляров). */
        private val stampState = ConfirmedStamp()

        /**
         * A4: подтверждённый снимок DE skip-маркеров для UI — один владелец на процесс.
         * Начинается с [SkippedMarkersSnapshot.Loading]: до чтения файла пустой набор не выдаётся
         * за «пропусков нет».
         */
        private val skippedSnapshot =
            MutableStateFlow<SkippedMarkersSnapshot>(SkippedMarkersSnapshot.Loading)

        /** Реактивный снимок DE-маркеров: обновляется только подтверждёнными мутациями store. */
        val skippedMarkers: StateFlow<SkippedMarkersSnapshot> = skippedSnapshot.asStateFlow()
    }
}
