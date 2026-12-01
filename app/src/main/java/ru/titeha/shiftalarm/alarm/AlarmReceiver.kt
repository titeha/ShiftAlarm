package ru.titeha.shiftalarm.alarm

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.UserManager
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import ru.titeha.shiftalarm.data.AlarmEntity
import ru.titeha.shiftalarm.data.AlarmEventLog
import ru.titeha.shiftalarm.data.AlarmEventType
import ru.titeha.shiftalarm.data.AlarmPeriod
import ru.titeha.shiftalarm.data.AlarmRepository
import ru.titeha.shiftalarm.data.SettingsStore
import ru.titeha.shiftalarm.schedule.AlarmTimes
import ru.titeha.shiftalarm.schedule.ScheduleOverrides

/**
 * Срабатывает в назначенное время.
 *
 * Важно: звонок нельзя запускать до проверки intent.
 * Сначала проверяем id, наличие будильника в базе, включённость и актуальность
 * планового времени. Только после этого запускаем [AlarmService].
 */
class AlarmReceiver : BroadcastReceiver() {
  override fun onReceive(context: Context, intent: Intent) {
    val id = intent.getLongExtra(
      AlarmScheduler.EXTRA_ALARM_ID,
      AlarmScheduler.NO_ID
    )

    if (id == AlarmScheduler.NO_ID) {
      return
    }

    val scheduledTriggerAtMillis = intent.getLongExtra(
      AlarmScheduler.EXTRA_TRIGGER_AT_MILLIS,
      AlarmScheduler.NO_TRIGGER_AT_MILLIS
    )

    val appContext = context.applicationContext

    /*
     * Снуз-срабатывание — продолжение сессии звонка, а не плановое: валидатор актуальности пропускаем
     * (снуз-время не совпадает с расписанием), звоним по метке из extras без обращения к Room. Снуз-
     * запись в кэше «использована» — убираем, чтобы после ребута уже отзвонивший снуз не повторился.
     */
    if (intent.getBooleanExtra(AlarmScheduler.EXTRA_IS_SNOOZE, false)) {
      val label = intent.getStringExtra(AlarmService.EXTRA_LABEL).orEmpty()
      DirectBootAlarmStore(appContext).removeSnooze(id)
      Log.i(TAG, "Снуз-срабатывание id=$id — звоним без валидатора")
      AlarmService.start(appContext, id, label)
      return
    }

    /*
     * До разблокировки (Direct Boot) credential-encrypted хранилище недоступно: Room не прочитать,
     * валидатор и репозиторий использовать нельзя. Звоним по данным из RingCache/extras, ничего не
     * трогая в базе. Полный пересчёт произойдёт по USER_UNLOCKED / первому старту приложения.
     */
    val userManager = appContext.getSystemService(UserManager::class.java)
    if (userManager != null && !userManager.isUserUnlocked) {
      handleAlarmLocked(appContext, id, scheduledTriggerAtMillis)
      return
    }

    val pending = goAsync()

    // Асинхронно, чтобы не блокировать broadcast-поток. goAsync() держит процесс живым до finish()
    // (до ~10 c) — на загрузку из БД и запуск сервиса звонка этого хватает.
    CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
      try {
        handleAlarm(
          context = appContext,
          alarmId = id,
          scheduledTriggerAtMillis = scheduledTriggerAtMillis
        )
      } catch (error: Exception) {
        Log.w(TAG, "Не удалось обработать срабатывание будильника", error)
        // AUD-14 (R-07): журналирование не должно снова бросить исключение — минимальный сигнал важнее диагностики.
        runCatching {
          AlarmEventLog(appContext).record(
            AlarmEventType.ERROR,
            "срабатывание id=$id: ${error.message ?: error.javaClass.simpleName}",
            System.currentTimeMillis()
          )
        }
      } finally {
        pending.finish()
      }
    }
  }

  private suspend fun handleAlarm(
    context: Context,
    alarmId: Long,
    scheduledTriggerAtMillis: Long
  ) {
    val repo = AlarmRepository(context)
    val alarm = repo.byId(alarmId) ?: return

    // AUD-11 (R-03): время сработавшего firing'а — для точечного удаления записи из DE-плана
    // (fallback на «сейчас», если extra не пришёл).
    val nowMillis = System.currentTimeMillis()
    val firedAtMillis = if (scheduledTriggerAtMillis == AlarmScheduler.NO_TRIGGER_AT_MILLIS) {
      nowMillis
    } else {
      scheduledTriggerAtMillis
    }

    val periods = periodsFor(repo, alarm)
    val overrides = overridesFor(repo, alarm)
    val skippedMillis = skippedFor(context, repo, alarmId)

    val shouldRing = AlarmFireValidator.shouldStartRinging(
      alarm = alarm,
      periods = periods,
      overrides = overrides,
      scheduledTriggerAtMillis = scheduledTriggerAtMillis,
      nowMillis = nowMillis,
      globalWeek = SettingsStore(context).globalWorkWeek(),
      skippedMillis = skippedMillis,
    )

    if (!shouldRing) {
      val reason = when {
        !alarm.enabled -> "будильник выключен"
        scheduledTriggerAtMillis in skippedMillis -> "пропущено из плашки"
        FiringPolicy.isExpired(scheduledTriggerAtMillis, nowMillis) ->
          "истекло — позже окна актуальности"
        else -> "устаревшее срабатывание"
      }
      AlarmEventLog(context).record(
        AlarmEventType.SKIPPED,
        "id=$alarmId ($reason)",
        nowMillis
      )
      // AUD-11 (R-03): отклонённый (устаревший/выключенный) firing — убираем РОВНО его запись из
      // DE-плана ДО reschedule/collectMissed, иначе она была бы посчитана ложным пропуском.
      // Следующее здесь не ставим — reschedule пересоберёт план из Room.
      DirectBootAlarmStore(context).removeFired(alarmId, firedAtMillis)
      AlarmScheduler.reschedule(context, repo, alarm)
      return
    }

    // AUD-11 (R-03): убираем РОВНО сработавшую запись, СОХРАНЯЯ будущие записи плана. Для
    // повторяющегося будильника СРАЗУ (до AlarmService.start и до Room-перепланирования) ставим
    // следующее срабатывание из кэша — это recovery-план, если процесс/устройство оборвётся до
    // перепланирования. Раньше здесь был removeBase, стиравший весь план (crash → locked boot без
    // recovery). Для разового следующее не ставим (однократная семантика).
    val directBootStore = DirectBootAlarmStore(context)
    directBootStore.removeFired(alarmId, firedAtMillis)
    val repeating = !isOneShot(alarm)
    if (repeating) {
      AlarmScheduler.scheduleNextFromCache(context, alarmId, nowMillis)
    }

    // A3.4 (C1 §5.1): последняя проверка маркера непосредственно перед стартом звонка. Между ней и
    // AlarmService.start нет suspend-точек, поэтому окно «сняли из плашки, пока шла проверка»
    // сводится к минимуму. CE-зеркало здесь не читаем: DE-маркер — recovery authority и пишется
    // первым; синхронное чтение CE потребовало бы suspend прямо перед стартом.
    if (markerAppearedSinceCheck(context, alarmId, scheduledTriggerAtMillis)) {
      AlarmEventLog(context).record(
        AlarmEventType.SKIPPED,
        "id=$alarmId (снято из плашки во время проверки)",
        System.currentTimeMillis(),
      )
      return
    }

    AlarmEventLog(context).record(
      AlarmEventType.FIRED, "id=$alarmId «${alarm.label}»", nowMillis
    )

    AlarmService.start(context, alarm.id, alarm.label, firedAtMillis)

    when {
      isOneShot(alarm) && AlarmTimes.autoDeletesAfterFiring(alarm) -> {
        // Датированный (D2) и legacy-разовый с флагом — удаляем. Иначе запись осталась бы
        // выключенной с прошедшей датой.
        repo.delete(alarm)
      }

      isOneShot(alarm) -> {
        repo.update(alarm.copy(enabled = false))
      }

      else -> {
        AlarmScheduler.reschedule(context, repo, alarm)
      }
    }
  }

  /**
   * Звонок до разблокировки устройства (Direct Boot). Метка берётся из device-protected RingCache,
   * Room и журнал (CE) НЕ трогаются. Перепланирование/удаление отложено до USER_UNLOCKED.
   */
  private fun handleAlarmLocked(
    context: Context,
    alarmId: Long,
    scheduledTriggerAtMillis: Long
  ) {
    val now = System.currentTimeMillis()
    val legacy = scheduledTriggerAtMillis == AlarmScheduler.NO_TRIGGER_AT_MILLIS
    val store = DirectBootAlarmStore(context)

    // A3.4 (D1/D3): то же окно актуальности, что и в unlocked-ветке. Просроченное сверх окна
    // срабатывание (ребут занял слишком долго или звонок давний) не звоним.
    // R-C2-1: armed сигнал уже потреблён этой доставкой, поэтому следующее срабатывание ставим тем
    // же путём, что и в ветке маркера — иначе повторяющийся будильник замолчал бы до следующего
    // boot/unlock/перепланирования. Запись самого T в плане не трогаем: карточку «пропущен» и раньше
    // решал детектор по плану, поведение до C2 не меняется. Для разового следующей записи нет —
    // повтор не создаётся (`nextCachedUnskipped` вернёт null).
    if (FiringPolicy.isExpired(scheduledTriggerAtMillis, now)) {
      Log.w(TAG, "Locked: срабатывание id=$alarmId просрочено сверх окна актуальности — не звоним")
      DirectBootEventBuffer(context).add(
        AlarmEventType.SKIPPED.name, "id=$alarmId просрочено сверх окна актуальности (locked)", now
      )
      AlarmScheduler.scheduleNextFromCache(context, alarmId, now)
      return
    }

    // A3: совпавший DE skip-маркер — пользователь снял это срабатывание из плашки (пропуск
    // повторяющегося A3.2 или завершение разового A3.3, Q1): не звоним, убираем ровно firing T из
    // DE-плана и ставим следующее допустимое срабатывание (без Room).
    if (!legacy &&
      store.readSkipped().any { it.alarmId == alarmId && it.triggerAtMillis == scheduledTriggerAtMillis }
    ) {
      Log.i(TAG, "Locked: срабатывание id=$alarmId снято пользователем (DE-маркер)")
      DirectBootEventBuffer(context).add(
        AlarmEventType.SKIPPED.name, "id=$alarmId срабатывание снято пользователем (locked)", now
      )
      store.removeFired(alarmId, scheduledTriggerAtMillis)
      AlarmScheduler.scheduleNextFromCache(context, alarmId, now)
      return
    }

    // A3.4 (D2): срабатывание должно быть тем, что актуальный DE-план ещё ожидает. Пустой или
    // нечитаемый план — «не знаем» (fail-open): сбой кэша не должен глушить настоящий звонок.
    val plan = store.read()
    if (!legacy && !FiringPolicy.planAdmits(plan, alarmId, scheduledTriggerAtMillis)) {
      Log.w(TAG, "Locked: срабатывания id=$alarmId нет в актуальном DE-плане — не звоним")
      DirectBootEventBuffer(context).add(
        AlarmEventType.SKIPPED.name, "id=$alarmId отсутствует в актуальном DE-плане (locked)", now
      )
      return
    }

    val entry = plan.firstOrNull { it.alarmId == alarmId }
    val label = entry?.label.orEmpty()

    Log.i(TAG, "Locked: звоним по RingCache id=$alarmId")
    DirectBootEventBuffer(context).add(AlarmEventType.FIRED.name, "id=$alarmId «$label» (locked)", now)
    // AUD-2: убираем ровно сработавшую запись плана и не даём ей стать ложным пропуском.
    //  - разовый: следующее срабатывание НЕ ставим (N-1 — иначе rescheduleAll на разблокировке
    //    поставил бы «завтра то же время»); отметку применим после разблокировки;
    //  - повторяющийся: сразу ставим следующее из кэша (N-2), чтобы залоченный телефон звенел
    //    и дальше без разблокировки.
    val firedAt = if (scheduledTriggerAtMillis == AlarmScheduler.NO_TRIGGER_AT_MILLIS) {
      now
    } else {
      scheduledTriggerAtMillis
    }
    store.removeFired(alarmId, firedAt)
    if (entry?.oneShot == true) {
      store.markOneShotFired(alarmId)
    } else {
      AlarmScheduler.scheduleNextFromCache(context, alarmId, now)
    }
    AlarmService.start(context, alarmId, label, scheduledTriggerAtMillis)
  }

  /**
   * A3.4 (C1 §5.1): появился ли DE-маркер для этого срабатывания после первой проверки. Вызывается
   * непосредственно перед стартом звонка: между проверкой и `AlarmService.start` нет suspend-точек.
   * Legacy-intent (идентичность неизвестна) не проверяем — сверять не с чем.
   */
  private fun markerAppearedSinceCheck(
    context: Context,
    alarmId: Long,
    scheduledTriggerAtMillis: Long,
  ): Boolean = scheduledTriggerAtMillis > 0 &&
    DirectBootAlarmStore(context).readSkipped()
      .any { it.alarmId == alarmId && it.triggerAtMillis == scheduledTriggerAtMillis }

  private suspend fun periodsFor(
    repo: AlarmRepository,
    alarm: AlarmEntity
  ): List<AlarmPeriod> {
    // Периоды без будильника (отпуск/больничный/…) применимы всем режимам, не только сменам.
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

  /**
   * Пропущенные срабатывания будильника (epoch millis) для барьера A2 — union CE+DE.
   * Fail-open для CE-read (A2 сохраняется): сбой чтения БД не должен заглушить легитимный звонок.
   * Успешно прочитанный DE-маркер обязан применяться (A3: DE — recovery authority, доступен и до
   * разблокировки). [CancellationException] пробрасываем: отмену coroutine нельзя глотать (иначе
   * звонок может стартовать уже после отмены обработки broadcast).
   */
  private suspend fun skippedFor(context: Context, repo: AlarmRepository, alarmId: Long): Set<Long> {
    val ce = try {
      repo.skippedFor(alarmId).toSet()
    } catch (error: CancellationException) {
      throw error
    } catch (error: Exception) {
      Log.w(TAG, "Не удалось прочитать skip-store id=$alarmId — звонок не блокируем", error)
      emptySet()
    }

    val de = runCatching {
      DirectBootAlarmStore(context).readSkipped()
        .filter { it.alarmId == alarmId }
        .map { it.triggerAtMillis }
        .toSet()
    }.getOrElse { error ->
      Log.w(TAG, "Не удалось прочитать DE skip-маркеры id=$alarmId", error)
      emptySet()
    }

    return ce + de
  }

  /**
   * Разовый ли будильник — правило живёт в чистом слое ([AlarmTimes.isOneShot]), приёмник только
   * делегирует ему, чтобы «выключить/удалить после звонка» совпадало с тем, что посчитал движок.
   */
  private fun isOneShot(alarm: AlarmEntity): Boolean = AlarmTimes.isOneShot(alarm)

  private companion object {
    const val TAG = "AlarmReceiver"
  }
}