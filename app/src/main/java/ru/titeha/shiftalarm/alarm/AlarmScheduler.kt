package ru.titeha.shiftalarm.alarm

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import ru.titeha.shiftalarm.AlarmActivity
import ru.titeha.shiftalarm.data.AlarmEntity
import ru.titeha.shiftalarm.data.AlarmEventLog
import ru.titeha.shiftalarm.data.AlarmEventType
import ru.titeha.shiftalarm.data.AlarmPeriod
import ru.titeha.shiftalarm.data.AlarmRepository
import ru.titeha.shiftalarm.data.SettingsStore
import ru.titeha.shiftalarm.schedule.AlarmTimes
import ru.titeha.shiftalarm.schedule.ProductionCalendars
import ru.titeha.shiftalarm.schedule.ScheduleOverrides
import java.time.LocalDateTime
import ru.titeha.shiftalarm.schedule.AlarmInstant

/**
 * Планирование будильников через системный AlarmManager.setAlarmClock —
 * «честный» будильник: переживает Doze и показывает системную иконку будущего сигнала.
 *
 * У каждого будильника свой PendingIntent: код запроса выводится из id записи,
 * поэтому несколько будильников не затирают друг друга.
 */
object AlarmScheduler {
  const val EXTRA_ALARM_ID = "alarm_id"
  const val EXTRA_TRIGGER_AT_MILLIS = "trigger_at_millis"

  /** Метка снуз-звонка: срабатывание — продолжение сессии, а не плановое (валидатор пропускаем). */
  const val EXTRA_IS_SNOOZE = "is_snooze"

  const val NO_ID = -1L
  const val NO_TRIGGER_AT_MILLIS = AlarmFireValidator.MISSING_TRIGGER_AT_MILLIS

  private const val TAG = "AlarmScheduler"

  /**
   * AUD-10 (R-02): сериализует полное CE-перепланирование в процессе — app-start, boot и UI
   * не гоняют между собой (Application.onCreate и BootReceiver поднимают конкурирующие корутины).
   */
  private val RESCHEDULE_MUTEX = Mutex()

  /**
   * AUD-14 (R-06): замок пересборки DE-плана (чтение CE → построение → запись). Отдельный от
   * [RESCHEDULE_MUTEX], чтобы вложенный вызов из rescheduleAll не дал самоблокировку.
   */
  private val PLAN_MUTEX = Mutex()

  /**
   * AUD-2: глубина device-protected плана срабатываний (дни). Открытый вопрос плана (3 против 7):
   * принято предложенное значение 3 — меняется одной константой.
   */
  private const val DE_PLAN_DAYS = 3L

  /** AUD-2: максимум записей плана на один будильник. */
  private const val MAX_PLAN_PER_ALARM = 4

  /** AUD-2: максимум записей плана суммарно — защита device-protected prefs от разрастания. */
  private const val MAX_PLAN_TOTAL = 32

  /** Насколько должно просрочиться срабатывание из кэша, чтобы счесть его пропущенным (мс). */
  private const val MISS_GRACE_MS = 90_000L

  /** Повтор «нет данных календаря» не чаще раза в сутки (мс): состояние устойчивое. */
  private const val CALENDAR_DEGRADED_REPEAT_WINDOW_MS = 24L * 60 * 60 * 1000

  /**
   * Повтор «запланирован» с тем же временем не пишется в пределах этого окна (мс): старт процесса
   * и обновление кэша планируют одно и то же дважды, системные события приходят подряд, и без
   * дедупликации журнал состоял почти только из них (N6). Действия пользователя и сменившееся время
   * звонка происходят заметно позже и в журнал попадают.
   */
  private const val SCHEDULED_REPEAT_WINDOW_MS = 10L * 60 * 1000

  /** Грейс для перевыставления просроченного за время ребута звонка при locked boot (мс). */
  private const val LOCKED_BOOT_OVERDUE_GRACE_MS = FiringPolicy.FRESHNESS_WINDOW_MS

  /**
   * Запланировать, подгрузив периоды отпуска и правки календаря из репозитория.
   */
  suspend fun reschedule(context: Context, repo: AlarmRepository, alarm: AlarmEntity) {
    // AUD-2/B-04: собрать пропуски из старого кэша ДО перезаписи в refreshDirectBootCache ниже.
    collectMissed(context)
    val next = if (alarm.enabled) {
      nextUnskipped(context, repo, alarm, offPeriodsFor(repo, alarm), overridesFor(repo, alarm))
    } else {
      null
    }
    schedule(context, alarm, next)
    refreshDirectBootCache(context, repo)
  }

  /**
   * Запланировать или отменить будильник по уже вычисленному времени [next].
   *
   * Если будильник выключен или ближайшего срабатывания нет, системный сигнал снимается.
   */
  private fun schedule(context: Context, alarm: AlarmEntity, next: LocalDateTime?) {
    if (next == null) {
      cancel(context, alarm.id)
      AlarmEventLog(context).record(
        AlarmEventType.CANCELLED,
        "id=${alarm.id} (выключен или нет ближайшего срабатывания)",
        System.currentTimeMillis()
      )
    } else {
      val scheduled = scheduleAt(
        context = context,
        alarmId = alarm.id,
        triggerAtMillis = AlarmInstant.epochMilli(next)
      )

      if (scheduled) {
        // B-01: пред-сигнал ставим ТОЛЬКО при успешно поставленном основном звонке и с собственной
        // обработкой отказа (см. schedulePreRing) — вторичный сигнал не должен ломать перепланирование.
        schedulePreRing(context, alarm.id, AlarmInstant.epochMilli(next))
        AlarmEventLog(context).recordIfFresh(
          type = AlarmEventType.SCHEDULED,
          detail = "id=${alarm.id} → %02d.%02d %02d:%02d".format(
            next.dayOfMonth, next.monthValue, next.hour, next.minute
          ),
          atMillis = System.currentTimeMillis(),
          windowMillis = SCHEDULED_REPEAT_WINDOW_MS
        )
      } else {
        AlarmEventLog(context).record(
          AlarmEventType.ERROR,
          "id=${alarm.id}: не удалось запланировать (нет разрешения на точные будильники)",
          System.currentTimeMillis()
        )
      }

      // Деградация календаря — ПОСЛЕ системного планирования: сбой диагностического журнала не должен
      // оставлять будильник без сигнала. Проверяется год ЗВОНКА, а не год отсчёта: иначе невидим самый
      // частый случай «конец декабря → в следующем году данных нет» (находка F4 ревью TE1).
      recordCalendarDegradation(context, alarm, next)
    }
  }

  /**
   * Записать в журнал, что на год звонка [next] нет данных производственного календаря, а будильник
   * его учитывает ([AlarmTimes.usesProductionCalendar]).
   *
   * Состояние устойчивое (данных не будет, пока не обновится кэш), поэтому повтор не пишется, если
   * такое же событие для этого будильника и года уже есть за последние
   * [CALENDAR_DEGRADED_REPEAT_WINDOW_MS]: иначе каждый старт процесса добавлял бы запись на каждый
   * будильник и вытеснял срабатывания из кольцевого буфера на 200 записей.
   *
   * Сбой записи или проверок глушится: диагностика не должна снова сломать уже завершённое планирование.
   */
  private fun recordCalendarDegradation(context: Context, alarm: AlarmEntity, next: LocalDateTime) {
    // Внутри runCatching и проверки: hasData() дёргает внешний источник календаря, и исключение из него
    // не должно доходить до вызывающего (в suspend-перегрузке за reschedule идёт refreshDirectBootCache).
    runCatching {
      if (!AlarmTimes.usesProductionCalendar(alarm)) return@runCatching
      if (ProductionCalendars.hasData(next.year)) return@runCatching

      AlarmEventLog(context).recordIfFresh(
        type = AlarmEventType.CALENDAR_DEGRADED,
        detail = "id=${alarm.id}: нет данных календаря на ${next.year} — " +
          "нерабочие праздники не учитываются",
        atMillis = System.currentTimeMillis(),
        windowMillis = CALENDAR_DEGRADED_REPEAT_WINDOW_MS
      )
    }.onFailure {
      // Глушим, но не бесследно: до правки исключение охраны доходило до отчёта батча и давало ERROR.
      Log.w(TAG, "CALENDAR_DEGRADED: проверки или запись не удались", it)
    }
  }

  /**
   * Перепланировать набор будильников после загрузки, перезагрузки устройства
   * или массового изменения настроек.
   *
   * Ошибка одной записи не прекращает обработку остальных. Каждая ошибка
   * попадает в диагностический журнал, а вызывающий код получает сводный отчёт.
   */
  /**
   * AUD-10 (R-02)/AUD-16 (D2): ЕДИНАЯ граница полного CE-перепланирования. Сначала применяет отметки
   * сработавших в локе разовых будильников ([reconcileFiredOneShots]), затем читает АКТУАЛЬНЫЙ
   * список `repo.enabled()` (уже после reconcile — список не передаётся снаружи) и только потом
   * планирует. Всё под общим [RESCHEDULE_MUTEX], чтобы конкурирующие пути (Application.onCreate и
   * BootReceiver) не гоняли. Так разовый будильник, прозвонивший до разблокировки, не уезжает на
   * завтра (N-1/R-02).
   */
  suspend fun rescheduleAll(
    context: Context,
    repo: AlarmRepository
  ): AlarmRescheduleReport = RESCHEDULE_MUTEX.withLock {
    reconcileFiredOneShots(context, repo)
    rescheduleAllLocked(context, repo, repo.enabled())
  }

  /**
   * AUD-10 (R-02): применить отметки разовых будильников, сработавших в locked-пути
   * (`deleteAfterFiring` → удалить, иначе → выключить; затем снять отметку). Решение — в чистой
   * [firedOneShotAction]. Идемпотентно; вызывается до любого CE-перепланирования.
   */
  suspend fun reconcileFiredOneShots(context: Context, repo: AlarmRepository) {
    val store = DirectBootAlarmStore(context)
    store.readFiredOneShots().forEach { alarmId ->
      when (val action = firedOneShotAction(repo.byId(alarmId))) {
        is FiredOneShotAction.Delete -> repo.delete(action.alarm)
        is FiredOneShotAction.Disable -> repo.update(action.alarm.copy(enabled = false))
        FiredOneShotAction.ClearMarkOnly -> Unit
      }
      store.clearFiredOneShot(alarmId)
    }
  }

  /**
   * A3: согласовать CE-зеркало с DE skip-маркерами после DE-success/CE-failure. Добавляет в Room
   * только будущие маркеры (`triggerAtMillis >= now`), которых ещё нет в CE: прошедшие маркеры
   * защищает сам DE (union читает его напрямую), а CE-cleanup ниже удалил бы их в тот же цикл —
   * репликация прошедших только гоняла бы записи вхолостую. Удалённые будильники не восстанавливаются.
   */
  private suspend fun reconcileSkipped(context: Context, repo: AlarmRepository) {
    val now = System.currentTimeMillis()
    val store = DirectBootAlarmStore(context)
    store.readSkipped().forEach { marker ->
      try {
        when (
          reconcileSkipDecision(
            marker = marker,
            alarmExists = repo.byId(marker.alarmId) != null,
            nowMillis = now,
          )
        ) {
          ReconcileSkipAction.Skip -> Unit
          ReconcileSkipAction.AddToCe ->
            if (!repo.isSkipped(marker.alarmId, marker.triggerAtMillis)) {
              repo.addSkipped(marker.alarmId, marker.triggerAtMillis)
            }
        }
      } catch (error: CancellationException) {
        throw error
      } catch (error: Exception) {
        // R3: ошибка одного маркера (например, FK при конкурентном удалении будильника) не должна
        // останавливать пересборку общего DE-плана.
        Log.w(TAG, "reconcile skip id=${marker.alarmId} не удался", error)
      }
    }
  }

  private suspend fun rescheduleAllLocked(
    context: Context,
    repo: AlarmRepository,
    alarms: List<AlarmEntity>
  ): AlarmRescheduleReport {
    // TL02: честный детект пропусков — ДО любой перезаписи DE-кэша ниже по методу.
    // Инцидент 2026-10-10: без этого перезапись в цикле скрывала просроченные записи
    // (locked-звонок не доставлен при выключенном автозапуске MIUI — пользователь
    // не видел ни звонка, ни карточки пропуска).
    collectMissed(context)
    // Все периоды и правки грузим ДВУМЯ запросами и группируем по alarmId, а не по запросу на каждый
    // будильник (N+1). Путь массовый (boot/системное событие) — так меньше обращений к БД.
    val periodsByAlarm = repo.allPeriodsList().groupBy { it.alarmId }
    val overridesByAlarm = repo.allOverridesList()
      .groupBy { it.alarmId }
      .mapValues { (_, list) -> list.mapNotNull { it.toDayOverrideOrNull() } }

    val report = AlarmRescheduleBatch.run(
      alarms = alarms,
      operation = { alarm ->
        // next считаем здесь (периоды/правки уже сгруппированы), а [schedule] не трогает кэш Direct
        // Boot — он пересобирается один раз ниже, а не на каждой записи. Периоды применимы всем
        // режимам; правки (подмены смен) — только сменным.
        val next = if (alarm.enabled) {
          nextUnskipped(
            context = context,
            repo = repo,
            alarm = alarm,
            periods = periodsByAlarm[alarm.id].orEmpty(),
            overrides = if (alarm.mode == AlarmEntity.MODE_SHIFT) {
              overridesByAlarm[alarm.id].orEmpty()
            } else {
              emptyList()
            }
          )
        } else {
          null
        }
        schedule(context, alarm, next)
      }
    )

    if (report.failures.isNotEmpty()) {
      val eventLog = AlarmEventLog(context)
      val now = System.currentTimeMillis()

      report.failures.forEach { failure ->
        val detail =
          "Массовое перепланирование: " +
                  "id=${failure.alarmId}, ${failure.reason}"

        /*
         * Ошибка диагностического журнала не должна снова
         * сломать уже завершённый пакет.
         */
        runCatching {
          eventLog.record(
            AlarmEventType.ERROR,
            detail,
            now
          )
        }

        Log.w(
          TAG,
          detail
        )
      }
    }

    refreshDirectBootCache(context, repo)

    return report
  }

  /**
   * Собрать пропущенные звонки из старого DE-кэша (TL02). Вызывается в начале rescheduleAll —
   * до перезаписей кэша циклом перепланирования. Безопасно вызывать повторно: после первой
   * перезаписи просроченных записей в кэше нет.
   *
   * A3 (D2): просроченные записи, помеченные DE skip-маркером, НЕ считаются пропущенными —
   * пользовательский skip не превращается в ложную missed-карточку.
   */
  fun collectMissed(context: Context) {
    val store = DirectBootAlarmStore(context)
    val skipped = skippedPairs(store.readSkipped())
    val stale = missedExcludingSkipped(
      store.read(),
      skipped,
      System.currentTimeMillis(),
      MISS_GRACE_MS
    )
    if (stale.isEmpty()) return
    // Идемпотентность: повторный вызов до перезаписи кэша не должен дублировать карточки пропусков.
    val known = store.readMissed().map { it.alarmId to it.triggerAtMillis }.toSet()
    store.addMissed(stale.filter { (it.alarmId to it.triggerAtMillis) !in known })
  }

  /**
   * AUD-2: поставить ближайшее будущее срабатывание будильника из device-protected плана — без
   * обращения к Room (locked-путь). A3: помеченные skip-маркером срабатывания пропускаются.
   * true — сигнал поставлен; false — будущих непропущенных записей нет.
   */
  fun scheduleNextFromCache(context: Context, alarmId: Long, nowMillis: Long): Boolean {
    val store = DirectBootAlarmStore(context)
    val skipped = store.readSkipped()
      .filter { it.alarmId == alarmId }
      .map { it.triggerAtMillis }
      .toSet()
    val next = nextCachedUnskipped(store.read(), alarmId, nowMillis, skipped) ?: return false
    return scheduleAt(context = context, alarmId = alarmId, triggerAtMillis = next.triggerAtMillis)
  }

  /**
   * P2 (1.2.0): пропуск ровно одного срабатывания повторяющегося будильника из списка.
   *
   * Заменяет копию логики плашки: действие принимает точную пару `(alarmId, triggerAtMillis)` из
   * подтверждения и идёт тем же DE-first путём, что и `PreRingReceiver.ACTION_DISABLE`:
   * DE-маркер (recovery authority) → CE-зеркало → перепланирование по union CE+DE.
   *
   * Границы и порядок:
   * - вся операция под [RESCHEDULE_MUTEX]: двойное нажатие и гонка с другим skip (плашка, повтор)
   *   сериализуются, второе подтверждение видит уже записанный маркер и не пропускает следующий T;
   * - вложенные замки идут в существующем порядке D5.3: [RESCHEDULE_MUTEX] → [PLAN_MUTEX]
   *   (`refreshDirectBootCache`/`performMaintenance`) → store `LOCK`. Обратного порядка нет;
   * - отказ DE-маркера не меняет `enabled`, не пишет CE-зеркало и не снимает звонок;
   * - session звонка/снуз не трогаем: пропуск касается БУДУЩЕГО события, «Стоп» и уже принятый
   *   снуз остаются как были.
   */
  suspend fun skipNextOccurrence(
    context: Context,
    repo: AlarmRepository,
    request: SkipNextRequest,
  ): SkipNextResult {
    val store = DirectBootAlarmStore(context)

    val result = RESCHEDULE_MUTEX.withLock {
      runSkipNext(
        request = request,
        loadAlarm = { id -> repo.byId(id) },
        loadNextMillis = { alarm -> nextTriggerAtMillis(context, repo, alarm) },
        markerCommitted = { confirmed ->
          store.readSkipped().any {
            it.alarmId == confirmed.alarmId && it.triggerAtMillis == confirmed.triggerAtMillis
          }
        },
        commitMarker = { confirmed ->
          commitSkipMarker(
            add = { store.addSkipped(confirmed.alarmId, confirmed.triggerAtMillis) },
            maintenance = { performMaintenance(context, repo, force = true) },
            onMaintenance = { outcome ->
              Log.w(
                TAG,
                "Пропуск id=${confirmed.alarmId}: ёмкость маркеров заполнена — " +
                  "внеплановая уборка: $outcome",
              )
            },
          )
        },
        writeCeMirror = { confirmed ->
          try {
            repo.addSkipped(confirmed.alarmId, confirmed.triggerAtMillis)
            true
          } catch (error: CancellationException) {
            throw error
          } catch (error: Exception) {
            Log.w(
              TAG,
              "Пропуск id=${confirmed.alarmId}: CE-зеркало не записано — reconcile добавит из DE",
              error,
            )
            runCatching {
              AlarmEventLog(context).record(
                AlarmEventType.ERROR,
                "id=${confirmed.alarmId}: CE skip не записан, reconcile добавит из DE",
                System.currentTimeMillis(),
              )
            }
            false
          }
        },
        reschedule = { alarm ->
          try {
            reschedule(context, repo, alarm)
            true
          } catch (error: CancellationException) {
            throw error
          } catch (error: Exception) {
            Log.w(
              TAG,
              "Пропуск id=${request.alarmId}: перепланирование не удалось (DE-маркер сохранён)",
              error,
            )
            runCatching {
              AlarmEventLog(context).record(
                AlarmEventType.ERROR,
                "id=${request.alarmId}: перепланирование после skip не удалось (DE-маркер сохранён)",
                System.currentTimeMillis(),
              )
            }
            false
          }
        },
      )
    }

    // Отказ DE не маскируется: событие в журнале для диагностики, решение сообщает вызывающий слой.
    if (result is SkipNextResult.DeRefused) {
      Log.w(
        TAG,
        "Пропуск id=${request.alarmId}: DE-маркер не записан (${result.marker}) — пропуск не применён",
      )
      runCatching {
        AlarmEventLog(context).record(
          AlarmEventType.ERROR,
          "id=${request.alarmId}: DE skip-маркер не записан (${result.marker}), пропуск из списка не применён",
          System.currentTimeMillis(),
        )
      }
    }

    return result
  }

  /**
   * B-02: актуальное ближайшее срабатывание будильника (мс) тем же движком, что и планирование.
   * null — будильник выключен или срабатываний нет. Нужно приёмнику пред-сигнала, чтобы перед
   * показом плашки сверить сохранённое время с фактическим расписанием.
   */
  suspend fun nextTriggerAtMillis(
    context: Context,
    repo: AlarmRepository,
    alarm: AlarmEntity,
  ): Long? {
    if (!alarm.enabled) return null
    val next = nextUnskipped(
      context = context,
      repo = repo,
      alarm = alarm,
      periods = offPeriodsFor(repo, alarm),
      overrides = overridesFor(repo, alarm),
    ) ?: return null
    return AlarmInstant.epochMilli(next)
  }

  /**
   * Ближайшее НЕпропущенное срабатывание будильника (LocalDateTime). Читает union CE+DE skip-множества
   * ([skippedUnion]) один раз и делегирует чистой логике [AlarmTimes.nextUnskipped].
   */
  private suspend fun nextUnskipped(
    context: Context,
    repo: AlarmRepository,
    alarm: AlarmEntity,
    periods: List<AlarmPeriod>,
    overrides: List<ScheduleOverrides.DayOverride>,
  ): LocalDateTime? {
    val skipped = skippedUnion(context, repo, alarm.id)
    return AlarmTimes.nextUnskipped(
      alarm = alarm,
      periods = periods,
      overrides = overrides,
      from = LocalDateTime.now(),
      globalWeek = SettingsStore(context).globalWorkWeek(),
      skippedMillis = skipped,
    )
  }

  /**
   * A3: union CE+DE пропущенных срабатываний будильника (epoch millis). Логика объединения —
   * [SkippedUnion] (общий владелец с UI). CE Room — зеркало, DE-маркер — recovery authority;
   * ни один путь не должен разрешить trigger, помеченный в любом из хранилищ. DE читается напрямую
   * (SharedPreferences/файл, синхронно) — доступно и до разблокировки.
   */
  private suspend fun skippedUnion(
    context: Context,
    repo: AlarmRepository,
    alarmId: Long,
  ): Set<Long> = SkippedUnion.millis(
    ceMillis = repo.skippedFor(alarmId),
    deMarkers = DirectBootAlarmStore(context).readSkipped(),
    alarmId = alarmId,
  )

  /**
   * Поставить системный сигнal на [triggerAtMillis]. Возвращает false, если ОС отказала из-за
   * отсутствия разрешения на точные будильники (`SecurityException`, API 31-32) — тогда планировщик
   * не роняем (готовность уже ведёт в настройки), а событие фиксирует вызывающий код (журналом,
   * который недоступен при locked boot). true — сигнал поставлен.
   *
   * A3.4 (C2): [identityAtMillis] — исходное T события, оно уходит в extra и не меняется, даже если
   * сигнал ставится «на сейчас» (просроченная запись при locked rearm). Так маркер на T продолжает
   * совпадать с доставкой.
   */
  fun scheduleAt(
    context: Context,
    alarmId: Long,
    triggerAtMillis: Long,
    identityAtMillis: Long = triggerAtMillis,
  ): Boolean {
    val alarmManager = context.getSystemService(AlarmManager::class.java)

    val show = PendingIntent.getActivity(
      context,
      showRequest(alarmId),
      Intent(context, AlarmActivity::class.java),
      PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
    )

    val info = AlarmManager.AlarmClockInfo(triggerAtMillis, show)

    return try {
      alarmManager.setAlarmClock(
        info,
        firePendingIntent(
          context = context,
          alarmId = alarmId,
          triggerAtMillis = identityAtMillis
        )
      )
      true
    } catch (error: SecurityException) {
      Log.e(
        TAG,
        "Не удалось запланировать id=$alarmId: нет разрешения на точные будильники",
        error
      )
      false
    }
  }

  fun cancel(context: Context, alarmId: Long) {
    cancelRing(context, alarmId)
    cancelPreRing(context, alarmId)
  }

  /** Снять только системный звонок будильника (без пред-сигнала и без плашки). */
  private fun cancelRing(context: Context, alarmId: Long) {
    context.getSystemService(AlarmManager::class.java).cancel(
      firePendingIntent(
        context = context,
        alarmId = alarmId,
        triggerAtMillis = NO_TRIGGER_AT_MILLIS
      )
    )
  }

  /**
   * A3.3: немедленно снять участника группы, который больше не должен звонить (принятый
   * `CompleteOneShot`, удалённый участник): системный сигнал + все его записи в DE-плане.
   *
   * Зачем отдельно от [reschedule]: действие из плашки для группы завершает участников по одному,
   * а `reschedule` выполняется только при полном успехе группы. Если другой участник не принял
   * skip, `rescheduleTasks` не выполняется и старый `setAlarmClock` на T остался бы выставленным:
   * до разблокировки `AlarmReceiver` звонит по DE-плану, не читая Room, а `reArmFromCache`
   * переставил бы ту же запись после ребута.
   *
   * Узкая операция: НЕ вызывает [reschedule]/`refreshDirectBootCache` и НЕ снимает плашку
   * (`cancelPreRing` снял бы общую плашку группы по любому участнику, а она нужна как повторный
   * путь для неуспешного участника). `false` — DE-план не подтвердил снятие записи.
   */
  fun releaseFinishedAlarm(context: Context, alarmId: Long): Boolean {
    cancelRing(context, alarmId)
    return DirectBootAlarmStore(context).removeAll(alarmId)
  }

  /**
   * D5.3: удаление будильника пользователем — снять id из DE recovery-плана (`cache_v1`),
   * оба системных сигнала (base + pre-ring) и удалить CE-запись **в одной границе построения
   * плана**.
   *
   * F1: отказ DE-записи = отказ удаления: сигналы и CE-запись не трогаются, будильник остаётся
   * рабочим, ошибка видна вызывающему слою. Широкий `rescheduleAll` не вызывается.
   *
   * F2: `refreshDirectBootCache` держит [PLAN_MUTEX] от чтения CE до записи плана. Если удалять
   * CE вне этого замка, конкурентная пересборка с уже снятым снимком успела бы записать
   * устаревший план с удалённым id — после reboot до unlock locked-путь мог бы прозвонить его.
   * Порядок замков тот же, что у `rescheduleAll`: [RESCHEDULE_MUTEX] → [PLAN_MUTEX] → store `LOCK`
   * (внутри `removeAll`), обратного порядка в коде нет.
   */
  suspend fun deleteAlarm(
    context: Context,
    repo: AlarmRepository,
    alarm: AlarmEntity,
  ): Boolean {
    val released = RESCHEDULE_MUTEX.withLock {
      deleteAlarmCoordinated(
        planMutex = PLAN_MUTEX,
        removeFromDePlan = { DirectBootAlarmStore(context).removeAll(alarm.id) },
        cancelSignals = { cancel(context, alarm.id) },
        deleteRecord = { repo.delete(alarm) },
      )
    }
    if (!released) {
      Log.w(
        TAG,
        "Удаление id=${alarm.id}: DE-план не подтвердил снятие — сигналы и запись не тронуты",
      )
    }
    return released
  }

  /**
   * Тихий точный сигнал за [PreRingPolicy.LEAD_MINUTES] минут до звонка (NF1): по нему
   * `PreRingReceiver` покажет плашку «час до звонка» с действием «Выключить будильник».
   * `setExactAndAllowWhileIdle`, а не `setAlarmClock` — чтобы не жечь системный значок
   * будильника в статус-баре. Настройка выключена или до звонка меньше часа — сигнал снимается.
   */
  fun schedulePreRing(context: Context, alarmId: Long, ringAtMillis: Long) {
    val manager = context.getSystemService(AlarmManager::class.java)
    val enabled = SettingsStore(context).preRingEnabled()

    // AUD-13 (R-05): если опубликована плашка для ДРУГОГО времени звонка — план изменился, снимаем её.
    val publishedRingAt = activePreRingRingAt(context, alarmId)
    if (publishedRingAt != null && publishedRingAt != ringAtMillis) {
      cancelPreRingNotification(context, alarmId)
    }

    // R-01: два РАЗНЫХ времени. plan.preAtMillis — системный trigger (время доставки, звонок минус
    // LEAD_MINUTES); plan.ringAtMillis — время ОСНОВНОГО звонка, его кладём в extra для приёмника
    // (приёмник сверяет extra с пересчитанным расписанием).
    val plan = if (enabled) {
      PreRingPolicy.plan(ringAtMillis, System.currentTimeMillis())
    } else {
      null
    }
    if (plan == null) {
      manager.cancel(preRingPendingIntent(context, alarmId, NO_TRIGGER_AT_MILLIS))
      // Тумблер выключен — опубликованная плашка тоже не нужна. (<1 ч до звонка плашку НЕ трогаем:
      // она про этот же звонок и могла быть штатно показана.)
      if (!enabled) cancelPreRingNotification(context, alarmId)
      return
    }
    try {
      manager.setExactAndAllowWhileIdle(
        AlarmManager.RTC_WAKEUP,
        plan.preAtMillis,
        preRingPendingIntent(context, alarmId, plan.ringAtMillis)
      )
    } catch (error: SecurityException) {
      // B-01: отказ вторичного сигнала не должен ломать основной звонок и перепланирование.
      // Снимаем только pre-ring PendingIntent, основной сигнал не трогаем.
      Log.w(
        TAG,
        "PreRing id=$alarmId: нет разрешения на точные будильники — плашка не поставлена",
        error
      )
      runCatching {
        AlarmEventLog(context).record(
          AlarmEventType.ERROR,
          "id=$alarmId: пред-сигнал «час до звонка» не поставлен (нет разрешения на точные будильники)",
          System.currentTimeMillis()
        )
      }
      manager.cancel(preRingPendingIntent(context, alarmId, NO_TRIGGER_AT_MILLIS))
    }
  }

  fun cancelPreRing(context: Context, alarmId: Long) {
    context.getSystemService(AlarmManager::class.java)
      .cancel(preRingPendingIntent(context, alarmId, NO_TRIGGER_AT_MILLIS))
    // AUD-13 (R-05): снимаем и уже опубликованную плашку (id плашки не пересекается с id звонка).
    cancelPreRingNotification(context, alarmId)
  }

  /**
   * R-01: PendingIntent пред-сигнала. [ringAtMillis] — время ОСНОВНОГО звонка, его и кладём в
   * `EXTRA_TRIGGER_AT_MILLIS` (НЕ время доставки): приёмник сверяет его с пересчитанным расписанием.
   * Системный trigger доставки задаётся отдельно в [schedulePreRing] (`plan.preAtMillis`).
   */
  private fun preRingPendingIntent(
    context: Context,
    alarmId: Long,
    ringAtMillis: Long
  ): PendingIntent {
    val intent = Intent(context, PreRingReceiver::class.java)
      .setAction(PreRingReceiver.ACTION_PRE_RING)
      .putExtra(PreRingReceiver.EXTRA_ALARM_ID, alarmId)
      .putExtra(PreRingReceiver.EXTRA_TRIGGER_AT_MILLIS, ringAtMillis)
    return PendingIntent.getBroadcast(
      context,
      AlarmRequestCodes.preRing(alarmId),
      intent,
      PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
    )
  }

  /**
   * Поставить снуз-звонок будильника [alarmId] на [atMillis] — отдельным (снуз-)неймспейсом, чтобы не
   * затирать базовое расписание. Пишется в device-protected снуз-кэш, чтобы пережить ребут в снуз-окне.
   * true — сигнал поставлен.
   */
  fun scheduleSnoozeAt(context: Context, alarmId: Long, atMillis: Long, label: String): Boolean {
    val alarmManager = context.getSystemService(AlarmManager::class.java)
    val info = AlarmManager.AlarmClockInfo(atMillis, snoozeShowPendingIntent(context, alarmId))

    return confirmedSnooze(
      schedule = {
        alarmManager.setAlarmClock(info, snoozeFirePendingIntent(context, alarmId, atMillis, label))
        true
      },
      persist = {
        DirectBootAlarmStore(context).putSnooze(
          CachedAlarm(alarmId = alarmId, triggerAtMillis = atMillis, label = label)
        )
      },
      cleanup = { cancelSnooze(context, alarmId) },
      cleanupFailed = { Log.e(TAG, "Снуз id=$alarmId отклонён; снятие не подтверждено") },
    )
  }

  /** Both boundaries are attempted; false means cleanup is not confirmed. */
  fun cancelSnooze(context: Context, alarmId: Long): Boolean {
    val cancelled = try {
      context.getSystemService(AlarmManager::class.java)
        .cancel(snoozeFirePendingIntent(context, alarmId, NO_TRIGGER_AT_MILLIS, ""))
      true
    } catch (error: Exception) {
      Log.e(TAG, "Не удалось отменить снуз id=$alarmId", error)
      false
    }
    val removed = try {
      DirectBootAlarmStore(context).removeSnooze(alarmId)
    } catch (error: Exception) {
      Log.e(TAG, "Не удалось удалить DE снуз id=$alarmId", error)
      false
    }
    return cancelled && removed
  }

  /**
   * Пересобрать device-protected кэш ближайших звонков — чтобы после ночного ребута залоченным
   * `directBootAware`-ресивер мог перевыставить будильники, не обращаясь к Room.
   *
   * Пересобрать device-protected кэш — план ближайших срабатываний, чтобы после ночного ребута
   * залоченным `directBootAware`-ресивер мог перевыставить будильники, не обращаясь к Room.
   *
   * Берёт включённые будильники, считает ближайшие срабатывания каждого (тем же движком, что и
   * планирование) и кладёт в кэш до [MAX_PLAN_PER_ALARM] записей на будильник в пределах горизонта
   * [DE_PLAN_DAYS] дней (суммарно — не более [MAX_PLAN_TOTAL]).
   */
  suspend fun refreshDirectBootCache(context: Context, repo: AlarmRepository) {
    // AUD-14 (R-06): вся пересборка (чтение CE → построение → запись) под одним замком, чтобы
    // конкурентные rescheduleAll/reschedule не записали устаревший снимок последним.
    PLAN_MUTEX.withLock {
      // A3: сначала добить CE-зеркало из DE-маркеров (DE-success/CE-failure reconciliation).
      reconcileSkipped(context, repo)
      // AUD-2/B-04: единственная точка перезаписи кэша — пропуски собираем ДО неё (идемпотентно).
      collectMissed(context)
      // Пропущенные срабатывания НЕ удаляем в момент пропуска: запись должна пережить повторное
      // перепланирование в окне до времени звонка (иначе «пропущенное» срабатывание воскреснет на
      // старте/разблокировке). CE-зеркало чистим по тому же окну, что и DE-маркеры (A3.4 C3):
      // более ранняя чистка лишила бы unlocked-путь защиты у маркеров без DE-пары.
      repo.cleanupSkippedOlderThan(ceCleanupCutoff(System.currentTimeMillis()))

      val store = DirectBootAlarmStore(context)

      val now = LocalDateTime.now()
      val horizonMillis = AlarmInstant.epochMilli(now.plusDays(DE_PLAN_DAYS))
      // Глобальная рабочая неделя — одна на весь кэш (настройка глобальная, Q1=1а); DE-хранилище
      // читается и до разблокировки (Q2=2а).
      val globalWeek = SettingsStore(context).globalWorkWeek()

      // AUD-2: план ближайших срабатываний — до MAX_PLAN_PER_ALARM записей на будильник, чтобы
      // залоченный телефон мог прозвонить несколько раз до разблокировки (N-2). Разовый будильник
      // получает ровно одну запись с флагом oneShot (без «завтра то же время» — N-1). Пропущенные
      // срабатывания (skip-store) не попадают в план.
      val plan = repo.enabled().map { alarm ->
        val oneShot = AlarmTimes.isOneShot(alarm)
        val periods = offPeriodsFor(repo, alarm)
        val overrides = overridesFor(repo, alarm)
        val skipped = skippedUnion(context, repo, alarm.id)
        val nextMillis = buildList {
          var cursor = now
          while (size < MAX_PLAN_PER_ALARM) {
            val next = AlarmTimes.nextUnskipped(
              alarm, periods, overrides, cursor, globalWeek, skipped
            ) ?: break
            val millis = AlarmInstant.epochMilli(next)
            if (millis > horizonMillis) break
            add(millis)
            if (oneShot) break
            cursor = next
          }
        }
        planEntries(alarmId = alarm.id, label = alarm.label, nextMillis = nextMillis, oneShot = oneShot)
      }

      // AUD-13 (R-04): сначала гарантируем ближайшую запись каждому будильнику, затем добираем extras.
      val saved = store.write(selectPlanEntries(plan, MAX_PLAN_PER_ALARM, MAX_PLAN_TOTAL))
      if (!saved) {
        // AUD-14 (R-06): не делаем вид, что recovery-план сохранён.
        runCatching {
          AlarmEventLog(context).record(
            AlarmEventType.ERROR,
            "device-protected план срабатываний не сохранён (commit=false)",
            System.currentTimeMillis(),
          )
        }
      }
      // A3.4 (C3+C4): порядок «сначала план, потом маркер». Обслуживание проверяет подтверждённость
      // плана само (`DirectBootAlarmStore.planConfirmed`), поэтому после `saved == false` вернётся
      // PlanNotSaved и ничего не тронется (ни маркеры, ни отметка).
      maintenanceLocked(context = context, repo = repo, force = false)
    }
  }

  /**
   * A3.4 (C4): одна внеплановая безопасная уборка — для заполненной ёмкости маркеров.
   *
   * Берёт [PLAN_MUTEX] сам, поэтому вызывать его можно только снаружи: из `refreshDirectBootCache`
   * (он уже держит этот mutex) нужно использовать [maintenanceLocked], иначе взаимная блокировка.
   *
   * Плашку pre-ring не трогает: ни `reschedule`, ни `schedulePreRing`, ни отмены уведомлений здесь
   * нет, поэтому неуспешный участник группы сохраняет свой повторный путь.
   */
  suspend fun performMaintenance(
    context: Context,
    repo: AlarmRepository,
    force: Boolean = true,
  ): MaintenanceOutcome = PLAN_MUTEX.withLock {
    // План не переписываем (это потянуло бы reschedule и снятие плашки). Подтверждённость плана в
    // памяти проверяет сама уборка (R-C4-1): если последняя запись плана не подтвердилась, вернётся
    // PlanNotSaved и ничего не будет удалено — «в памяти без T, на диске с T» больше не опасно.
    maintenanceLocked(context = context, repo = repo, force = force)
  }

  /**
   * A3.4 (C4): сердце обслуживания — решение «пора/не пора» ([runMaintenance]) с настоящими
   * операциями: DE-план уже подтверждён, список будильников читается из Room, уборка и отметка —
   * из device-protected хранилища. Вызывать только внутри [PLAN_MUTEX].
   *
   * Неуспех (план/чтение будильников/запись маркеров/запись отметки) — отдельный исход, а не
   * «нечего делать»: отметка успеха не обновляется, диагностика пишется.
   */
  private suspend fun maintenanceLocked(
    context: Context,
    repo: AlarmRepository,
    force: Boolean,
  ): MaintenanceOutcome {
    val store = DirectBootAlarmStore(context)
    val now = System.currentTimeMillis()
    val outcome = runMaintenance(
      nowMillis = now,
      stampMillis = store.readMaintenanceStamp(),
      // R-C4-1: не константа, а проверенный факт «план в памяти подтверждён записью на диск».
      planConfirmed = store.planConfirmed(),
      readParentIds = {
        try {
          repo.allAlarmIds()
        } catch (error: CancellationException) {
          throw error
        } catch (error: Exception) {
          // Ошибка чтения ≠ «будильников нет»: уборка отменяется целиком.
          Log.w(TAG, "skip-маркеры: уборка пропущена — не удалось прочитать список будильников", error)
          null
        }
      },
      pruneMarkers = { parentIds -> store.pruneSkipped(now, parentIds) },
      writeStamp = { atMillis -> store.writeMaintenanceStamp(atMillis) },
      force = force,
    )
    // О неуспехе записи плана уже сообщено выше — не дублируем то же событие.
    if (outcome.isFailure && outcome != MaintenanceOutcome.PlanNotSaved) {
      Log.w(TAG, "skip-маркеры: обслуживание не завершено — $outcome")
      runCatching {
        AlarmEventLog(context).record(
          AlarmEventType.ERROR,
          "уборка skip-маркеров не завершена: $outcome",
          System.currentTimeMillis(),
        )
      }
    }
    return outcome
  }

  /**
   * Слепо перевыставить будильники из device-protected кэша — для `LOCKED_BOOT_COMPLETED`, когда
   * Room ещё недоступна. PendingIntent собирается только из данных кэша (id + время срабатывания),
   * без единого обращения к базе.
   */
  fun reArmFromCache(context: Context) {
    val now = System.currentTimeMillis()
    val store = DirectBootAlarmStore(context)
    val skippedByAlarm = store.readSkipped().groupBy({ it.alarmId }, { it.triggerAtMillis })

    // AUD-2: на будильник в плане несколько записей, а PendingIntent у него один — выставляем
    // ближайшую допустимую запись каждого будильника (просроченные сверх грейса пропускаем).
    // A3 (D1): записи, помеченные DE skip-маркером, не перевыставляются.
    store.read()
      .groupBy { it.alarmId }
      .forEach { (alarmId, entries) ->
        val candidate = rearmCandidate(
          entries = entries,
          skippedMillis = skippedByAlarm[alarmId].orEmpty().toSet(),
          nowMillis = now,
          graceMs = LOCKED_BOOT_OVERDUE_GRACE_MS,
        ) ?: return@forEach
        scheduleAt(
          context = context,
          alarmId = alarmId,
          triggerAtMillis = FiringPolicy.rearmDeliveryMillis(candidate.triggerAtMillis, now),
          // A3.4 (C2 §3.2): идентичность события — исходное T, а не время перевыставления.
          identityAtMillis = candidate.triggerAtMillis,
        )
      }

    // Отложенные (снуз) звонки — тем же правилом грейса, но снуз-неймспейсом, чтобы ребут внутри
    // снуз-окна не потерял звонок и сессия продолжилась (счётчик снуза лежит в RingSessionStore).
    store.readSnoozes().forEach { snooze ->
      if (snooze.triggerAtMillis < now - LOCKED_BOOT_OVERDUE_GRACE_MS) {
        return@forEach
      }
      scheduleSnoozeAt(
        context = context,
        alarmId = snooze.alarmId,
        atMillis = maxOf(snooze.triggerAtMillis, now),
        label = snooze.label
      )
    }
  }

  private suspend fun offPeriodsFor(
    repo: AlarmRepository,
    alarm: AlarmEntity
  ): List<AlarmPeriod> {
    // Периоды без будильника (отпуск/больничный/…) применимы и к сменам, и к «по дням недели».
    return repo.periodsList(alarm.id)
  }

  private suspend fun overridesFor(
    repo: AlarmRepository,
    alarm: AlarmEntity
  ): List<ScheduleOverrides.DayOverride> {
    return if (alarm.mode == AlarmEntity.MODE_SHIFT) {
      repo.overridesList(alarm.id).mapNotNull { it.toDayOverrideOrNull() }
    } else {
      emptyList()
    }
  }

  private fun firePendingIntent(
    context: Context,
    alarmId: Long,
    triggerAtMillis: Long
  ): PendingIntent {
    val intent = Intent(context, AlarmReceiver::class.java)
      .putExtra(EXTRA_ALARM_ID, alarmId)
      .putExtra(EXTRA_TRIGGER_AT_MILLIS, triggerAtMillis)

    return PendingIntent.getBroadcast(
      context,
      fireRequest(alarmId),
      intent,
      PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
    )
  }

  /** PendingIntent снуз-срабатывания: тот же AlarmReceiver, но снуз-неймспейс + метка EXTRA_IS_SNOOZE. */
  private fun snoozeFirePendingIntent(
    context: Context,
    alarmId: Long,
    atMillis: Long,
    label: String
  ): PendingIntent {
    val intent = Intent(context, AlarmReceiver::class.java)
      .putExtra(EXTRA_ALARM_ID, alarmId)
      .putExtra(EXTRA_TRIGGER_AT_MILLIS, atMillis)
      .putExtra(EXTRA_IS_SNOOZE, true)
      .putExtra(AlarmService.EXTRA_LABEL, label)

    return PendingIntent.getBroadcast(
      context,
      AlarmRequestCodes.snooze(alarmId),
      intent,
      PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
    )
  }

  /** Show-PendingIntent для AlarmClockInfo (иконка будущего сигнала); одинаков для базы и снуза. */
  private fun snoozeShowPendingIntent(context: Context, alarmId: Long): PendingIntent =
    PendingIntent.getActivity(
      context,
      showRequest(alarmId),
      Intent(context, AlarmActivity::class.java),
      PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
    )

  /*
   * Разные requestCode для «сработать» и «показать экран» — уникальны по id будильника, чтобы
   * несколько будильников не затирали друг друга. Логика — в чистом [AlarmRequestCodes] (покрыта тестом).
   */
  private fun fireRequest(id: Long): Int = AlarmRequestCodes.fire(id)

  private fun showRequest(id: Long): Int = AlarmRequestCodes.show(id)
}