package ru.titeha.shiftalarm.alarm

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.media.RingtoneManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import ru.titeha.shiftalarm.data.SettingsStore
import androidx.core.app.NotificationCompat
import ru.titeha.shiftalarm.AlarmActivity
import ru.titeha.shiftalarm.R
import ru.titeha.shiftalarm.data.AlarmEventLog
import ru.titeha.shiftalarm.data.AlarmEventType

/**
 * Foreground-сервис, который проигрывает сигнал будильника независимо от UI.
 *
 * Стартует из [AlarmReceiver] в момент срабатывания; останавливается из экрана «Стоп».
 *
 * Не «липкий» ([START_NOT_STICKY]): надёжность звонка держит AlarmManager+[AlarmReceiver],
 * поэтому если ОС убьёт сервис под нехваткой памяти — сам он не воскресает. Приходящий при
 * воскрешении пустой (`null`) интент трактуется как стоп — иначе сервис зазвенел бы без
 * привязки к будильнику, в том числе после уже нажатого «Стоп».
 */
class AlarmService : Service() {
  private var player: MediaPlayer? = null
  private var wakeLock: PowerManager.WakeLock? = null
  private var signalStarted = false

  /**
   * AUD-17 (BKL1): группа совпадающих звонков. Сущности остаются отдельными (по `alarmId`), но сигнал,
   * уведомление и экран — одни на группу. Пустая до первого срабатывания.
   */
  private var group: List<RingGroupMember> = emptyList()

  /** Допуск объединения: то же значение, что у валидатора (`AlarmFireValidator.DefaultTolerance`). */
  private val joinWindowMillis: Long = AlarmFireValidator.DefaultTolerance.toMillis()

  // Таймаут авто-перезвона: пока сервис звенит (жив, с wake-lock), по истечении T глушим и авто-снузим.
  private val timeoutHandler = Handler(Looper.getMainLooper())
  private val timeoutRunnable = Runnable { onRingTimeout() }

  override fun onBind(intent: Intent?): IBinder? = null

  override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
    val action = intent?.action

    /*
     * intent == null приходит, когда ОС воскрешает убитый сервис.
     * Нам это не нужно: надёжность звонка держит AlarmManager+AlarmReceiver,
     * а не «липучесть» сервиса. «Стоп» дополнительно закрывает сессию звонка.
     */
    if (intent == null || action == ACTION_STOP) {
      // AUD-17: «Стоп» — по ВСЕЙ группе (решение владельца: действие над звонком, не над сущностью).
      group.forEach { RingSessionController.onStopped(this, it.alarmId) }
      stopRingingAndSelf()
      return START_NOT_STICKY
    }

    /*
     * «Отложить» — по всей группе. Снуз ставится КАЖДОМУ участнику отдельно (своя сессия) и только
     * если он реально поставлен. AUD-12 (S-01): сигнал глушим, только если снуз удалось поставить
     * (или глушить нечего) КАЖДОМУ участнику; иначе звонок продолжается.
     * A5: при частичном отказе уже поставленные снузы откатываются (группа не остаётся «наполовину
     * отложенной»), а плашка остаётся путём повтора.
     */
    if (action == ACTION_SNOOZE) {
      val mayStop = RingSessionController.onSnoozePressedGroup(this, group)
      if (mayStop) {
        stopRingingAndSelf()
      }
      return START_NOT_STICKY
    }

    val alarmId = intent.getLongExtra(EXTRA_ALARM_ID, AlarmScheduler.NO_ID)
    if (alarmId == AlarmScheduler.NO_ID) {
      return START_NOT_STICKY
    }
    val label = intent.getStringExtra(EXTRA_LABEL).orEmpty()
    val scheduledAt = intent
      .getLongExtra(AlarmScheduler.EXTRA_TRIGGER_AT_MILLIS, AlarmScheduler.NO_TRIGGER_AT_MILLIS)
      .takeIf { it != AlarmScheduler.NO_TRIGGER_AT_MILLIS }
      ?: System.currentTimeMillis()
    val member = RingGroupMember(
      alarmId = alarmId,
      label = label,
      scheduledTriggerAtMillis = scheduledAt
    )

    // AUD-17: присоединяем к активной группе в пределах окна; иначе начинаем новую. Присоединение
    // НЕ перезапускает мелодию (сигнал уже играет).
    val joining = group.isNotEmpty() && ringGroupCanJoin(group, member, joinWindowMillis)
    group = if (joining) ringGroupWith(group, member) else listOf(member)

    /*
    * Состояние устанавливается до foreground-уведомления:
    * full-screen PendingIntent может открыть Activity прямо во время goForeground().
    */
    AlarmSignalState.markStarted()

    // AUD-14 (R-07): минимальный сигнал важнее диагностики/уведомления — отказ FGS или звука не
    // должен ронять сервис и обрывать звонок.
    runCatching { goForeground() }
      .onFailure { Log.w("AlarmService", "goForeground не удался id=$alarmId", it) }
    if (!joining) {
      runCatching { startRinging() }
        .onFailure { Log.w("AlarmService", "startRinging не удался id=$alarmId", it) }
      scheduleAutoRepeatTimeout()
    }
    launchScreen(member)

    return START_NOT_STICKY
  }

  /**
   * Запланировать авто-перезвон: если он включён, через T минут звонок сам «уснёт» и переставится
   * снузом (или пометится пропущенным). Между перезвонами сервис не держим — просыпаемся по снуз-звонку.
   */
  private fun scheduleAutoRepeatTimeout() {
    timeoutHandler.removeCallbacks(timeoutRunnable)
    if (group.isEmpty()) {
      return
    }
    val config = SettingsStore(this).ringConfig()
    if (config.autoRepeatEnabled) {
      timeoutHandler.postDelayed(timeoutRunnable, config.ringDurationMillis)
    }
  }

  private fun onRingTimeout() {
    // AUD-17: таймаут — один раз на группу, но авто-снуз ставится КАЖДОМУ участнику (своя сессия).
    // AUD-12 (S-01): глушим сигнал, только если снуз удалось поставить (или глушить нечего) всем.
    // A5: попытка идёт всем участникам, а при частичном отказе снузы откатываются — группа
    // продолжает звонить согласованно.
    val mayStop = RingSessionController.onRingTimeoutGroup(this, group)
    if (mayStop) {
      stopRingingAndSelf()
    }
  }

  /**
   * Явно поднять экран «Стоп».
   *
   * Full-screen intent из уведомления система сама показывает только при заблокированном
   * экране. Когда приложение видимо или телефон разблокирован, пробуем запустить Activity
   * отсюда. В фоне на части прошивок запуск будет заблокирован — тогда остаётся heads-up
   * уведомление с кнопкой «Стоп».
   */
  private fun launchScreen(member: RingGroupMember) {
    try {
      startActivity(
        Intent(this, AlarmActivity::class.java)
          .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
          .putExtra(EXTRA_LABEL, member.label)
          .putExtra(EXTRA_ALARM_ID, member.alarmId)
          .putExtra(AlarmScheduler.EXTRA_TRIGGER_AT_MILLIS, member.scheduledTriggerAtMillis)
      )
    } catch (_: Exception) {
      // Фоновый запуск Activity заблокирован ОС — звонок глушится из уведомления.
    }
  }

  private fun goForeground() {
    ensureChannel(this)

    val primary = group.firstOrNull()

    val openScreen = PendingIntent.getActivity(
      this,
      0,
      Intent(this, AlarmActivity::class.java)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        .putExtra(EXTRA_LABEL, primary?.label.orEmpty())
        .putExtra(EXTRA_ALARM_ID, primary?.alarmId ?: AlarmScheduler.NO_ID)
        .putExtra(
          AlarmScheduler.EXTRA_TRIGGER_AT_MILLIS,
          primary?.scheduledTriggerAtMillis ?: AlarmScheduler.NO_TRIGGER_AT_MILLIS
        ),
      PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
    )

    val stopPending = PendingIntent.getService(
      this,
      1,
      Intent(this, AlarmService::class.java)
        .setAction(ACTION_STOP),
      PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
    )

    val builder = NotificationCompat.Builder(this, CHANNEL_ID)
      .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
      .setContentTitle("Будильник")
      // AUD-17: перечисляем УНИКАЛЬНЫЕ названия участников группы с усечением (RingGroup).
      .setContentText(ringGroupSummary(group, DEFAULT_TEXT))
      .setPriority(NotificationCompat.PRIORITY_MAX)
      .setCategory(NotificationCompat.CATEGORY_ALARM)
      .setFullScreenIntent(openScreen, true)
      .setContentIntent(openScreen)

    // «Отложить» — если снуз доступен ХОТЯ БЫ одному участнику (кнопка одна на группу).
    val snoozeAvailable = group.any { RingSessionController.remainingSnoozes(this, it.alarmId) > 0 }
    if (snoozeAvailable) {
      val minutes = RingSessionController.snoozeIntervalMinutes(this)
      val snoozePending = PendingIntent.getService(
        this,
        2,
        Intent(this, AlarmService::class.java)
          .setAction(ACTION_SNOOZE),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
      )
      builder.addAction(android.R.drawable.ic_lock_idle_alarm, "Отложить $minutes мин", snoozePending)
    }

    /*
     * Жёсткий режим: из уведомления НЕЛЬЗЯ выключить напрямую — иначе задание («Стоп») обходится
     * шторкой. Тогда действие открывает экран звонка с заданием, а не глушит сигнал.
     */
    val hardDismiss = FeatureFlags.HARD_MODE && SettingsStore(this).dismissMode() != DismissMode.NORMAL
    val dismissLabel = if (hardDismiss) "Выключить" else "Стоп"
    val dismissPending = if (hardDismiss) openScreen else stopPending

    val notification = builder
      .addAction(android.R.drawable.ic_menu_close_clear_cancel, dismissLabel, dismissPending)
      .setDeleteIntent(dismissPending)
      .setOngoing(true)
      .build()

    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
      startForeground(
        NOTIFICATION_ID,
        notification,
        ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
      )
    } else {
      startForeground(NOTIFICATION_ID, notification)
    }
  }

  /** Запустить все доступные каналы сигнала. */
  private fun startRinging() {
    if (signalStarted) {
      return
    }

    signalStarted = true

    /*
     * Держим CPU включённым, пока играет сигнал: foreground-сервиса и USAGE_ALARM недостаточно на
     * части прошивок — при погашенном экране звук/вибрация могут «уснуть». Wake lock со страховочным
     * таймаутом, чтобы никогда не зависнуть навсегда.
     */
    acquireWakeLock()

    /*
     * Вибрация стартует независимо от звука.
     * Если MediaPlayer не сможет открыть мелодию, вибрация останется запасным сигналом.
     */
    AlarmVibration.start(this)

    // Если звук не завёлся (нет мелодии/ошибка) — сигнал остаётся только вибрацией. Фиксируем это
    // в диагностическом журнале, чтобы «почему тихо» можно было понять постфактум. До разблокировки
    // журнал (CE) недоступен — тогда просто не пишем (звонок важнее записи).
    if (!startSound()) {
      val now = System.currentTimeMillis()
      try {
        AlarmEventLog(this).record(
          AlarmEventType.SIGNAL_DEGRADED,
          "звук недоступен — сигнал только вибрацией",
          now
        )
      } catch (_: Exception) {
        // Direct Boot: credential-encrypted журнал недоступен до разблокировки — пишем в DPS-буфер,
        // BootReceiver перельёт его в основной журнал после разблокировки.
        try {
          DirectBootEventBuffer(this).add(
            AlarmEventType.SIGNAL_DEGRADED.name,
            "звук недоступен — сигнал только вибрацией (locked)",
            now
          )
        } catch (_: Exception) {
          // Даже DPS-буфер недоступен — звонок важнее записи, молча продолжаем.
        }
      }
    }
  }

  /**
   * Запустить звуковой сигнал; true — играет, false — ни один источник не завёлся (запас — вибрация).
   *
   * Порядок fallback: (1) системная мелодия будильника → (2) любой рингтон → (3) встроенный в APK
   * raw-сигнал. Последний важен для Direct Boot: системная мелодия может лежать в credential-encrypted
   * хранилище и до разблокировки быть нечитаемой, а raw-ресурс из APK доступен всегда.
   */
  private fun startSound(): Boolean {
    val uri = RingtoneManager.getActualDefaultRingtoneUri(
      this,
      RingtoneManager.TYPE_ALARM
    )
      ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
      ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)

    if (uri != null && playUri(uri)) {
      return true
    }

    return playBundled()
  }

  private val alarmAudioAttributes: AudioAttributes
    get() = AudioAttributes.Builder()
      .setUsage(AudioAttributes.USAGE_ALARM)
      .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
      .build()

  /** Проиграть мелодию по URI. */
  private fun playUri(uri: android.net.Uri): Boolean {
    var createdPlayer: MediaPlayer? = null
    return try {
      createdPlayer = MediaPlayer().apply {
        setDataSource(this@AlarmService, uri)
        setAudioAttributes(alarmAudioAttributes)
        isLooping = true
        prepare()
        start()
      }
      player = createdPlayer
      true
    } catch (_: Exception) {
      releaseQuietly(createdPlayer)
      player = null
      false
    }
  }

  /** Проиграть встроенный в APK запасной сигнал (доступен даже до разблокировки). */
  private fun playBundled(): Boolean {
    var createdPlayer: MediaPlayer? = null
    return try {
      val afd = resources.openRawResourceFd(R.raw.fallback_alarm) ?: return false
      createdPlayer = MediaPlayer().apply {
        afd.use { setDataSource(it.fileDescriptor, it.startOffset, it.length) }
        setAudioAttributes(alarmAudioAttributes)
        isLooping = true
        prepare()
        start()
      }
      player = createdPlayer
      true
    } catch (_: Exception) {
      /*
       * Сигнал недоступен. Не падаем: сервис уже держит foreground-уведомление,
       * экран «Стоп» и вибрацию, если устройство её поддерживает.
       */
      releaseQuietly(createdPlayer)
      player = null
      false
    }
  }

  private fun releaseQuietly(mediaPlayer: MediaPlayer?) {
    try {
      mediaPlayer?.release()
    } catch (_: Exception) {
      // Плеер уже в некорректном состоянии — освобождение не критично.
    }
  }

  private fun stopRingingAndSelf() {
    stopRinging()

    /*
     * Экран наблюдает это состояние и закрывается независимо от того,
     * где пользователь остановил сигнал.
     */
    AlarmSignalState.markStopped()

    stopForeground(STOP_FOREGROUND_REMOVE)
    stopSelf()
  }

  private fun stopRinging() {
    timeoutHandler.removeCallbacks(timeoutRunnable)

    player?.let { currentPlayer ->
      try {
        if (currentPlayer.isPlaying) {
          currentPlayer.stop()
        }
      } catch (_: Exception) {
        // Плеер уже остановлен или в ошибочном состоянии.
      }

      try {
        currentPlayer.release()
      } catch (_: Exception) {
        // Освобождение ресурса уже не удалось, повторять нечего.
      }
    }

    player = null
    AlarmVibration.stop(this)
    releaseWakeLock()
    signalStarted = false
  }

  private fun acquireWakeLock() {
    if (wakeLock != null) {
      return
    }

    wakeLock = getSystemService(PowerManager::class.java)
      .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKE_LOCK_TAG)
      .apply {
        setReferenceCounted(false)
        acquire(WAKE_LOCK_TIMEOUT_MS)
      }
  }

  private fun releaseWakeLock() {
    wakeLock?.let { lock ->
      try {
        if (lock.isHeld) {
          lock.release()
        }
      } catch (_: Exception) {
        // Уже освобождён или в ошибочном состоянии — повторять нечего.
      }
    }
    wakeLock = null
  }

  override fun onDestroy() {
    stopRinging()
    AlarmSignalState.markStopped()
    super.onDestroy()
  }

  companion object {
    const val CHANNEL_ID = "alarm_channel"
    const val NOTIFICATION_ID = 1
    const val ACTION_STOP = "ru.titeha.shiftalarm.action.STOP"
    const val ACTION_SNOOZE = "ru.titeha.shiftalarm.action.SNOOZE"
    const val EXTRA_LABEL = "alarm_label"
    const val EXTRA_ALARM_ID = AlarmScheduler.EXTRA_ALARM_ID

    private const val WAKE_LOCK_TAG = "shiftalarm:ringing"

    /** Страховочный таймаут wake lock: звонок столько не длится, но лок не должен зависнуть. */
    private const val WAKE_LOCK_TIMEOUT_MS = 10L * 60L * 1000L

    /** Текст на экране/в уведомлении звонка: название будильника, иначе — дефолт. */
    const val DEFAULT_TEXT = "Подъём!"
    fun displayText(label: String): String = label.ifBlank { DEFAULT_TEXT }

    /**
     * Запустить звонок будильника [alarmId] с названием [label]. Разрешено из ресивера даже из фона.
     * [scheduledTriggerAtMillis] — плановое время (для группировки совпадающих звонков, AUD-17).
     */
    fun start(
      context: Context,
      alarmId: Long,
      label: String = "",
      scheduledTriggerAtMillis: Long = AlarmScheduler.NO_TRIGGER_AT_MILLIS
    ) {
      val intent = Intent(context, AlarmService::class.java)
        .putExtra(EXTRA_ALARM_ID, alarmId)
        .putExtra(EXTRA_LABEL, label)
        .putExtra(AlarmScheduler.EXTRA_TRIGGER_AT_MILLIS, scheduledTriggerAtMillis)

      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
        context.startForegroundService(intent)
      } else {
        context.startService(intent)
      }
    }

    fun stop(context: Context) {
      context.startService(
        Intent(context, AlarmService::class.java).setAction(ACTION_STOP)
      )
    }

    /** Отложить текущий звонок будильника [alarmId] (из экрана «Стоп»). */
    fun snooze(context: Context, alarmId: Long, label: String = "") {
      context.startService(
        Intent(context, AlarmService::class.java)
          .setAction(ACTION_SNOOZE)
          .putExtra(EXTRA_ALARM_ID, alarmId)
          .putExtra(EXTRA_LABEL, label)
      )
    }

    private fun ensureChannel(context: Context) {
      val channel = NotificationChannel(
        CHANNEL_ID,
        "Будильник",
        NotificationManager.IMPORTANCE_HIGH
      ).apply {
        description = "Срабатывание будильника"
        setSound(null, null) // Звук играет сервис.
      }

      context
        .getSystemService(NotificationManager::class.java)
        .createNotificationChannel(channel)
    }
  }
}