package ru.titeha.shiftalarm.ui

import android.app.Application
import android.util.Log
import androidx.compose.runtime.snapshotFlow
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import ru.titeha.shiftalarm.alarm.AlarmScheduler
import ru.titeha.shiftalarm.alarm.DirectBootAlarmStore
import ru.titeha.shiftalarm.alarm.MarkerAddResult
import ru.titeha.shiftalarm.alarm.RingSessionController
import ru.titeha.shiftalarm.alarm.SkipNextRequest
import ru.titeha.shiftalarm.alarm.SkipNextResult
import ru.titeha.shiftalarm.alarm.SkipStaleReason
import ru.titeha.shiftalarm.alarm.SkippedMarkersSnapshot
import ru.titeha.shiftalarm.alarm.SkippedUnion
import ru.titeha.shiftalarm.data.AlarmEntity
import ru.titeha.shiftalarm.data.AlarmEventLog
import ru.titeha.shiftalarm.data.AlarmEventType
import ru.titeha.shiftalarm.data.AlarmOverride
import ru.titeha.shiftalarm.data.AlarmPeriod
import ru.titeha.shiftalarm.data.AlarmRepository
import ru.titeha.shiftalarm.data.HolidayCalendarRepository
import ru.titeha.shiftalarm.data.SkippedAlarmOccurrence
import ru.titeha.shiftalarm.data.SettingsStore
import ru.titeha.shiftalarm.schedule.AlarmTimes
import ru.titeha.shiftalarm.schedule.WorkWeekPreset

/** Состояние экрана списка будильников и сгруппированных дочерних данных. */
data class AlarmListUiState(
    val alarms: List<AlarmEntity> = emptyList(),
    val periodsByAlarm: Map<Long, List<AlarmPeriod>> = emptyMap(),
    val overridesByAlarm: Map<Long, List<AlarmOverride>> = emptyMap(),
    /**
     * Пропущенные срабатывания по будильникам (CE ∪ DE, epoch millis) — вход превью «след:».
     * Пустой набор не значит «пропусков нет»: смотри [skippedMarkers].
     */
    val skippedMillisByAlarm: Map<Long, Set<Long>> = emptyMap(),
    /** Снимок DE-маркеров: пока не загружен или недоступен, превью не выдаёт догадку за факт. */
    val skippedMarkers: SkippedMarkersSnapshot = SkippedMarkersSnapshot.Loading,
)

/**
 * Сборка состояния списка — единственное место, где CE-пропуски (Room) объединяются с
 * подтверждённым снимком DE-маркеров ([SkippedUnion]). Пока снимок не загружен или повреждён,
 * пропуски пусты, а [AlarmListUiState.skippedMarkers] говорит UI «показать ожидание/неизвестность»,
 * а не старое T как достоверный план.
 */
internal fun alarmListUiStates(
    alarms: Flow<List<AlarmEntity>>,
    periods: Flow<List<AlarmPeriod>>,
    overrides: Flow<List<AlarmOverride>>,
    ceSkipped: Flow<List<SkippedAlarmOccurrence>>,
    deSkipped: Flow<SkippedMarkersSnapshot>,
): Flow<AlarmListUiState> =
    combine(alarms, periods, overrides, ceSkipped, deSkipped) { alarmList, periodList, overrideList, ce, de ->
        AlarmListUiState(
            alarms = alarmList,
            periodsByAlarm = periodList.groupBy { it.alarmId },
            overridesByAlarm = overrideList.groupBy { it.alarmId },
            skippedMillisByAlarm = when (de) {
                is SkippedMarkersSnapshot.Loaded -> SkippedUnion.byAlarm(ce, de.markers)

                SkippedMarkersSnapshot.Loading,
                SkippedMarkersSnapshot.Unavailable -> emptyMap()
            },
            skippedMarkers = de,
        )
    }

/**
 * A5: текст результата настройки «Рабочая неделя». Успех сообщается только после
 * подтверждённого перепланирования; [rescheduleFailures] == null — перепланирование не выполнено.
 */
internal fun workWeekMessage(title: String, rescheduleFailures: Int?): String = when {
    rescheduleFailures == null -> WORK_WEEK_RESCHEDULE_INCOMPLETE
    rescheduleFailures > 0 ->
        "Рабочая неделя сохранена, но не перепланировано будильников: $rescheduleFailures"

    else -> "Рабочая неделя: $title"
}

/** A5: ошибка массового перепланирования видна вызывающему слою (null — операция не выполнена). */
internal fun rescheduleFailureMessage(failedCount: Int?): String =
    if (failedCount == null) {
        RESCHEDULE_INCOMPLETE
    } else {
        "Не удалось перепланировать будильники: $failedCount"
    }

internal const val WORK_WEEK_NOT_SAVED = "Рабочая неделя: не удалось сохранить настройку"

internal const val WORK_WEEK_RESCHEDULE_INCOMPLETE =
    "Рабочая неделя сохранена, но сигналы не перепланированы — проверьте будильники"

internal const val RESCHEDULE_INCOMPLETE =
    "Не удалось перепланировать будильники — проверьте их в списке"

/**
 * P2 (1.2.0): текст результата пропуска следующего звонка. `null` — успех без оговорок
 * (Switch остаётся включённым, «след:» обновляется через снимок DE-маркеров).
 *
 * Ошибки CE-зеркала и перепланирования не выглядят успехом: DE-факт уже принят и не откатывается,
 * но пользователь видит, что осталось недоделанным, а не считает пропуск полностью применённым.
 */
internal fun skipNextMessage(result: SkipNextResult): String? = when (result) {
    is SkipNextResult.Accepted -> when {
        result.rescheduleFailed && result.ceMirrorFailed ->
            "Ближайший звонок выключен, но зеркало и перепланирование не удались — проверьте «след:»"

        result.rescheduleFailed ->
            "Ближайший звонок выключен, но системный сигнал не перепланирован — проверьте «след:»"

        result.ceMirrorFailed ->
            "Ближайший звонок выключен; зеркало записи обновится после разблокировки"

        else -> null
    }

    is SkipNextResult.AlreadySkipped ->
        "Этот звонок уже выключен — второй раз не выключаем"

    is SkipNextResult.Stale -> when (result.reason) {
        SkipStaleReason.AlarmMissing -> "Будильник уже удалён — выключать нечего"

        SkipStaleReason.AlarmDisabled -> "Будильник уже выключен"

        SkipStaleReason.OneShot -> "Разовый будильник выключается только целиком"

        SkipStaleReason.NextMoved ->
            "Расписание изменилось — откройте диалог снова и выберите новый звонок"

        SkipStaleReason.NextUnavailable -> "Ближайший звонок неизвестен — ничего не изменено"
    }

    is SkipNextResult.DeRefused -> when (result.marker) {
        MarkerAddResult.LimitReached ->
            "Не удалось выключить ближайший звонок: хранилище заполнено"

        MarkerAddResult.WriteFailed ->
            "Не удалось выключить ближайший звонок: запись не подтверждена — будильник не изменён"

        MarkerAddResult.Added -> null // недостижимо: Added означает принято
    }
}

/**
 * ViewModel экрана списка: держит потоки Room и операции над будильниками.
 *
 * Сохранение имеет отдельное состояние, чтобы редактор не закрывался раньше
 * результата транзакции и не запускал несколько параллельных сохранений.
 */
class AlarmListViewModel(
    app: Application,
    private val savedStateHandle: SavedStateHandle
) : AndroidViewModel(app) {
    private val repo = AlarmRepository(app)

    private val directBootStore = DirectBootAlarmStore(app)

    /**
     * Единственный владелец снимка DE-маркеров для списка: [DirectBootAlarmStore.skippedMarkers].
     * VM только просит перечитать файл (старт/resume) — публикацию делает сам store.
     */
    val uiState: StateFlow<AlarmListUiState> =
        alarmListUiStates(
            alarms = repo.all,
            periods = repo.allPeriods,
            overrides = repo.allOverrides,
            ceSkipped = repo.allSkipped,
            deSkipped = DirectBootAlarmStore.skippedMarkers,
        ).stateIn(
            viewModelScope,
            SharingStarted.WhileSubscribed(5_000),
            AlarmListUiState()
        )

    private val saveCoordinator = AlarmSaveCoordinator(
        persist = { alarm, periods, overrides ->
            repo.saveWithChildren(alarm, periods, overrides)
        },
        reschedule = { savedAlarm ->
            AlarmScheduler.reschedule(
                context = context(),
                repo = repo,
                alarm = savedAlarm
            )
        },
        onError = { stage, error ->
            val message = when (stage) {
                AlarmSaveStage.DATA ->
                    "Не удалось сохранить данные будильника"

                AlarmSaveStage.SCHEDULING ->
                    "Данные сохранены, но системный сигнал не перепланирован"
            }

            Log.e(TAG, message, error)
        }
    )

    private val _saveState =
        MutableStateFlow<AlarmSaveState>(AlarmSaveState.Idle)

    val saveState: StateFlow<AlarmSaveState> =
        _saveState.asStateFlow()

    /**
     * Одноразовые сообщения пользователю (Snackbar) об ошибках операций вне редактора:
     * включение/выключение, удаление, открытие. Технические подробности идут в журнал.
     */
    private val _userMessages = Channel<String>(Channel.BUFFERED)

    val userMessages: Flow<String> = _userMessages.receiveAsFlow()

    private val restoredEditorSession: AlarmEditorSession? =
        savedStateHandle.get<String>(EDITOR_SESSION_KEY)
            ?.let { AlarmEditorSessionSnapshotCodec.decodeOrNull(it) }
            ?.let { AlarmEditorSession.fromSnapshot(it) }

    private val _editorSession =
        MutableStateFlow(restoredEditorSession)

    val editorSession: StateFlow<AlarmEditorSession?> =
        _editorSession.asStateFlow()

    private var openEditorJob: Job? = null

    private var editorPersistenceJob: Job? = null

    init {
        // Начальный снимок DE-маркеров и reconciliation после process restart.
        refreshSkippedMarkers()

        val encoded =
            savedStateHandle.get<String>(EDITOR_SESSION_KEY)

        when {
            restoredEditorSession != null ->
                observeEditorSession(restoredEditorSession)

            encoded != null -> {
                // Повреждённый или устаревший снимок не пытаемся восстановить повторно.
                savedStateHandle.remove<String>(EDITOR_SESSION_KEY)

                Log.w(
                    TAG,
                    "Сохранённый черновик редактора повреждён и был удалён"
                )
            }
        }
    }

    /**
     * Перечитать DE skip-маркеры с диска (старт процесса, возврат на экран) и опубликовать
     * подтверждённый снимок. Файловое чтение — только в IO: не блокируем main thread.
     */
    fun refreshSkippedMarkers() = viewModelScope.launch(Dispatchers.IO) {
        try {
            directBootStore.refreshSkippedSnapshot()
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            // Снимок остаётся прежним (Loading/Unavailable): UI не покажет старое T как достоверное.
            Log.w(TAG, "Не удалось перечитать DE skip-маркеры", error)
        }
    }

    /** Периоды и правки будильника для открытия редактора. */
    suspend fun childrenFor(
        alarm: AlarmEntity
    ): Pair<List<AlarmPeriod>, List<AlarmOverride>> {
        return repo.periodsList(alarm.id) to
            repo.overridesList(alarm.id)
    }

    /**
     * Включить или выключить будильник и перепланировать сигнал.
     *
     * Датированный разовый при ручном выключении УДАЛЯЕТСЯ (D2): истёкших выключенных
     * датированных записей не существует. Удаление идёт той же безопасной границей, что и
     * кнопка «Удалить» ([AlarmScheduler.deleteAlarm]), а не простым enabled=false.
     */
    fun setEnabled(
        alarm: AlarmEntity,
        enabled: Boolean
    ) = viewModelScope.launch {
        try {
            if (!enabled && AlarmTimes.isDated(alarm)) {
                if (!deleteConfirmed(alarm, reason = "датированный выключен — удалён")) return@launch
                _userMessages.send("Датированный будильник удалён")
                return@launch
            }

            val updated = alarm.copy(enabled = enabled)
            val id = repo.upsert(updated)

            AlarmScheduler.reschedule(
                context = context(),
                repo = repo,
                alarm = updated.copy(id = id)
            )

            // Выключение будильника закрывает активную сессию звонка (снимает снуз).
            if (!enabled) {
                RingSessionController.onCancelled(context(), id)
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            Log.e(TAG, "Не удалось переключить будильник id=${alarm.id}", error)
            _userMessages.send("Не удалось изменить будильник")
        }
    }

    /**
     * Удалить запись безопасной границей D5.3 (DE-план → сигналы → CE). false — удаление
     * отклонено, сообщение пользователю уже отправлено; вызывающий слой не продолжает.
     */
    private suspend fun deleteConfirmed(alarm: AlarmEntity, reason: String): Boolean {
        if (!AlarmScheduler.deleteAlarm(context(), repo, alarm)) {
            AlarmEventLog(context()).record(
                AlarmEventType.ERROR,
                "id=${alarm.id}: удаление не выполнено — DE-план не подтвердил снятие",
                System.currentTimeMillis()
            )
            _userMessages.send("Не удалось удалить будильник — попробуйте ещё раз")
            return false
        }

        RingSessionController.onCancelled(context(), alarm.id)
        AlarmEventLog(context()).record(
            AlarmEventType.CANCELLED,
            "id=${alarm.id} ($reason)",
            System.currentTimeMillis()
        )
        return true
    }

    /**
     * P2 (1.2.0): пропустить ровно следующий звонок по подтверждённой паре `(id, T)`.
     *
     * Тело действия живёт в app-layer ([AlarmScheduler.skipNextOccurrence]) под RESCHEDULE_MUTEX:
     * DE-маркер → CE-зеркало → перепланирование. Здесь только запуск и исход в сообщение;
     * `enabled` не меняется, Switch остаётся включённым, а «след:» обновляется через снимок
     * DE-маркеров без пересоздания Activity.
     */
    fun skipNextOccurrence(
        alarm: AlarmEntity,
        triggerAtMillis: Long
    ) = viewModelScope.launch {
        try {
            val result = AlarmScheduler.skipNextOccurrence(
                context = context(),
                repo = repo,
                request = SkipNextRequest(
                    alarmId = alarm.id,
                    triggerAtMillis = triggerAtMillis
                )
            )
            skipNextMessage(result)?.let { _userMessages.send(it) }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            Log.e(TAG, "Не удалось пропустить звонок id=${alarm.id}", error)
            _userMessages.send("Не удалось пропустить звонок")
        }
    }

    /**
     * Сохранить будильник с периодами и правками.
     *
     * Повторный вызов во время активного сохранения игнорируется.
     */
    fun save(
        alarm: AlarmEntity,
        periods: List<AlarmPeriod>,
        overrides: List<AlarmOverride>
    ) {
        if (_saveState.value is AlarmSaveState.Saving) {
            return
        }

        _saveState.value = AlarmSaveState.Saving

        viewModelScope.launch {
            performSave(alarm, periods, overrides)
        }
    }

    /**
     * D5/P3.5: сохранить период вместе с удалением датированных будильников, чьи даты он накрыл.
     *
     * Пользователь выбрал «Убрать датированные» в предупреждении редактора. Удаление идёт той же
     * безопасной границей, что и кнопка «Удалить» ([deleteConfirmed] → `AlarmScheduler.deleteAlarm`:
     * DE-план → системные сигналы → CE). Период сохраняется только после успешного удаления всех
     * перечисленных записей: отказ хотя бы одной = период не записан, ошибка видна в редакторе,
     * выбор можно повторить. Молчаливого удаления или «частичного успеха» не бывает.
     */
    fun saveRemovingDated(
        alarm: AlarmEntity,
        periods: List<AlarmPeriod>,
        overrides: List<AlarmOverride>,
        dated: List<AlarmEntity>
    ) {
        if (_saveState.value is AlarmSaveState.Saving) {
            return
        }

        _saveState.value = AlarmSaveState.Saving

        viewModelScope.launch {
            when (
                val removal = removeDatedAlarms(dated) { victim ->
                    deleteConfirmed(victim, reason = "датированный удалён при сохранении периода")
                }
            ) {
                is DatedRemovalResult.Rejected -> {
                    _saveState.value = AlarmSaveState.Failed(
                        message = "Период не сохранён: удалить датированный будильник не удалось"
                    )
                    return@launch
                }

                DatedRemovalResult.AllRemoved -> Unit
            }

            if (dated.isNotEmpty()) {
                _userMessages.send("Датированные будильники удалены: ${dated.size}")
            }

            performSave(alarm, periods, overrides)
        }
    }

    /** Одна попытка сохранения: результат конвертируется в [AlarmSaveState] для экрана. */
    private suspend fun performSave(
        alarm: AlarmEntity,
        periods: List<AlarmPeriod>,
        overrides: List<AlarmOverride>
    ) {
        _saveState.value = when (
            val result = saveCoordinator.save(
                alarm = alarm,
                periods = periods,
                overrides = overrides
            )
        ) {
            is AlarmSaveResult.Saved -> {
                // Сохранение правок закрывает активную сессию звонка этого будильника.
                RingSessionController.onCancelled(context(), result.alarmId)
                AlarmSaveState.Saved(
                    alarmId = result.alarmId,
                    warningMessage = result.warningMessage
                )
            }

            is AlarmSaveResult.Failed ->
                AlarmSaveState.Failed(
                    message = result.message
                )
        }
    }

    /** Открыть чистую сессию создания нового будильника. */
    fun openNewEditor(alarm: AlarmEntity) {
        if (_saveState.value is AlarmSaveState.Saving) {
            return
        }

        openEditorJob?.cancel()
        openEditorJob = null

        setEditorSession(
            AlarmEditorSession(
                initialAlarm = alarm,
                initialPeriods = emptyList(),
                initialOverrides = emptyList()
            )
        )
    }

    /**
     * Загрузить дочерние данные и открыть сессию существующего будильника.
     *
     * Работа идёт в viewModelScope, поэтому поворот Activity не отменяет загрузку.
     */
    fun openEditor(alarm: AlarmEntity) {
        if (_saveState.value is AlarmSaveState.Saving) {
            return
        }

        openEditorJob?.cancel()

        openEditorJob = viewModelScope.launch {
            try {
                val periods = repo.periodsList(alarm.id)
                val overrides = repo.overridesList(alarm.id)

                setEditorSession(
                    AlarmEditorSession(
                        initialAlarm = alarm,
                        initialPeriods = periods,
                        initialOverrides = overrides
                    )
                )
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                Log.e(TAG, "Не удалось открыть будильник id=${alarm.id}", error)
                _userMessages.send("Не удалось открыть будильник")
            }
        }
    }

    /** Закрыть редактор, если сейчас не идёт сохранение. */
    fun closeEditor() {
        if (_saveState.value is AlarmSaveState.Saving) {
            return
        }

        openEditorJob?.cancel()
        openEditorJob = null

        editorPersistenceJob?.cancel()
        editorPersistenceJob = null

        savedStateHandle.remove<String>(EDITOR_SESSION_KEY)

        _editorSession.value = null
    }

    /**
     * Установить активную сессию редактора: сохранить снимок и начать наблюдение
     * за изменениями черновика для восстановления после уничтожения процесса.
     */
    private fun setEditorSession(session: AlarmEditorSession) {
        editorPersistenceJob?.cancel()

        _editorSession.value = session

        persistEditorSnapshot(session.toSnapshot())

        observeEditorSession(session)
    }

    /** Писать снимок сессии в SavedStateHandle при каждом изменении черновика. */
    private fun observeEditorSession(session: AlarmEditorSession) {
        editorPersistenceJob?.cancel()

        editorPersistenceJob = viewModelScope.launch {
            snapshotFlow { session.toSnapshot() }
                .distinctUntilChanged()
                .collect { snapshot ->
                    // Пишем, только пока наблюдается всё ещё текущая (не закрытая) сессия.
                    if (_editorSession.value === session) {
                        persistEditorSnapshot(snapshot)
                    }
                }
        }
    }

    /** Записать снимок; повреждённый или слишком большой снимок безопасно игнорируется. */
    private fun persistEditorSnapshot(snapshot: AlarmEditorSessionSnapshot) {
        val encoded =
            AlarmEditorSessionSnapshotCodec.encodeOrNull(snapshot)

        if (encoded == null) {
            savedStateHandle.remove<String>(EDITOR_SESSION_KEY)

            Log.w(
                TAG,
                "Черновик редактора слишком велик или повреждён; " +
                    "восстановление после process death отключено"
            )

            return
        }

        savedStateHandle[EDITOR_SESSION_KEY] = encoded
    }

    /**
     * Самотест звонка: создаёт разовый будильник примерно через минуту и планирует его боевым путём
     * (тот же Scheduler → Receiver → Service → экран). Удаляется после срабатывания (deleteAfterFiring),
     * поэтому в списке не копится. Пользователь может заблокировать экран и проверить полный путь.
     */
    fun runSelfTest() = viewModelScope.launch {
        try {
            val fireAt = java.time.LocalDateTime.now().plusMinutes(1)
            val test = AlarmEntity(
                label = "Проверка будильника",
                enabled = true,
                hour = fireAt.hour,
                minute = fireAt.minute,
                mode = AlarmEntity.MODE_WEEKLY,
                daysMask = 0,
                deleteAfterFiring = true
            )

            val id = repo.upsert(test)
            AlarmScheduler.reschedule(context(), repo, test.copy(id = id))

            _userMessages.send("Тестовый будильник зазвонит примерно через минуту — можно заблокировать экран")
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            Log.e(TAG, "Не удалось запустить самотест звонка", error)
            _userMessages.send("Не удалось запустить проверку")
        }
    }

    /**
     * TD10: ручное обновление праздничного календаря — в обход суточного throttling, текущий и
     * следующий год (поиск звонка уходит за границу года). Если данные обновились —
     * перепланировать будильники. Ответ источника валидирует парсер (TD09): плейсхолдер
     * неопубликованного года обновлением не считается. Результат — через [_userMessages],
     * как у самотеста звонка.
     */
    fun refreshHolidays() = viewModelScope.launch {
        try {
            val holidays = HolidayCalendarRepository(context())
            val year = java.time.LocalDate.now().year
            val current = holidays.refresh("RU", year)
            val next = holidays.refresh("RU", year + 1)
            if (current || next) {
                AlarmScheduler.rescheduleAll(context(), repo)
            }
            _userMessages.send(
                when {
                    current && next -> "Календарь: обновлены $year и ${year + 1}"
                    current -> "Календарь: $year обновлён; на ${year + 1} год данных у источника ещё нет"
                    next -> "Календарь: ${year + 1} обновлён; $year обновить не удалось"
                    else -> "Календарь: не удалось обновить — источник недоступен или данные ещё не опубликованы"
                }
            )
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            Log.e(TAG, "Не удалось обновить праздничный календарь", error)
            _userMessages.send("Не удалось обновить календарь")
        }
    }

    /**
     * Сохранить глобальную рабочую неделю (фаза C, Q1=1а) и перепланировать будильники:
     * настройка влияет на следующий звонок, поэтому записи мало — нужно обновить AlarmManager.
     * Путь массовый (как [AlarmScheduler.rescheduleAll] при старте), периоды и правки
     * перечитываются из БД.
     *
     * A5: сообщение об успехе — только после подтверждённого перепланирования; ошибка сохранения
     * или перепланирования видна пользователю и не превращается в «сохранено/успешно».
     */
    fun applyWorkWeek(preset: WorkWeekPreset, customMask: Int) = viewModelScope.launch {
        val message = updateWorkWeek(
            title = preset.title,
            save = { withContext(Dispatchers.IO) { SettingsStore(context()).setWorkWeek(preset, customMask) } },
            reschedule = { AlarmScheduler.rescheduleAll(context(), repo).failedCount },
            onError = { Log.e(TAG, "Не удалось применить рабочую неделю", it) },
        )
        _userMessages.send(message)
    }

    /**
     * Перепланировать все включённые будильники (NF1: тумблер плашки за час до звонка).
     * A5: отказ не глотается — пользователю сообщается, какие будильники не перепланированы.
     */
    fun rescheduleAll() = viewModelScope.launch {
        val failedCount = try {
            AlarmScheduler.rescheduleAll(context(), repo).failedCount
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            Log.e(TAG, "Не удалось перепланировать будильники", error)
            null
        }

        if (failedCount != 0) {
            _userMessages.send(rescheduleFailureMessage(failedCount))
        }
    }

    /**
     * Сбросить завершённый результат перед новой сессией редактора
     * или после обработки сообщения.
     */
    fun resetSaveState() {
        if (_saveState.value !is AlarmSaveState.Saving) {
            _saveState.value = AlarmSaveState.Idle
        }
    }

    /**
     * Дублировать будильник. Разовый / по дням недели — копия со сдвигом времени +5 мин, суффиксом в
     * имени, включённая и с теми же периодами без будильника (отпуск глушит звонок и у копии).
     * Сменный — точная копия с периодами/правками, но ВЫКЛЮЧЕННАЯ (чтобы не
     * задвоить звонки молча). Каскадов не строим — серия покрывается снузом.
     */
    fun duplicate(alarm: AlarmEntity) = viewModelScope.launch {
        // D3 (1.2.0): датированный разовый не дублируется — копия на ту же дату дала бы второй
        // звонок или выключенную запись с прошедшей датой. UI также скрывает действие.
        if (AlarmTimes.isDated(alarm)) return@launch
        try {
            if (alarm.mode == AlarmEntity.MODE_SHIFT) {
                val periods = repo.periodsList(alarm.id)
                val overrides = repo.overridesList(alarm.id)
                repo.saveWithChildren(alarm.copy(id = 0, enabled = false), periods, overrides)
                // Копия выключена — в систему не ставим (включит пользователь).
            } else {
                val total = (alarm.hour * 60 + alarm.minute + DUPLICATE_SHIFT_MINUTES) % (24 * 60)
                val copy = alarm.copy(
                    id = 0,
                    hour = total / 60,
                    minute = total % 60,
                    label = alarm.label.ifBlank { "Будильник" } + " +$DUPLICATE_SHIFT_MINUTES"
                )
                // Периоды без будильника применимы и режиму «по дням недели» (движок глушит звонок
                // coveredByPeriod), поэтому копируем их вместе с записью — иначе копия зазвонит
                // в отпуск оригинала. Правки календаря — только сменным: они про подмены смен.
                val periods = repo.periodsList(alarm.id)
                val id = repo.saveWithChildren(copy, periods, emptyList())
                AlarmScheduler.reschedule(context(), repo, copy.copy(id = id))
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            Log.e(TAG, "Не удалось дублировать будильник id=${alarm.id}", error)
            _userMessages.send("Не удалось дублировать будильник")
        }
    }

    /** Удалить будильник, снять сигналы и записать событие в журнал. */
    fun delete(alarm: AlarmEntity) = viewModelScope.launch {
        try {
            /*
             * D5.3: удаление идёт под той же границей построения DE-плана, что и
             * `refreshDirectBootCache`; отказ DE-записи = отказ удаления (иначе после reboot до
             * unlock locked-путь мог бы перевыставить звонок удалённого будильника). Ошибка не
             * маскируется: журнал + сообщение пользователю.
             */
            deleteConfirmed(alarm, reason = "удалён")

        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            Log.e(TAG, "Не удалось удалить будильник id=${alarm.id}", error)
            _userMessages.send("Не удалось удалить будильник")
        }
    }

    private fun context(): Application =
        getApplication()

    private companion object {
        const val TAG = "AlarmListViewModel"

        const val EDITOR_SESSION_KEY = "alarm_editor_session_v1"

        /** Сдвиг времени копии для разового/недельного будильника. */
        const val DUPLICATE_SHIFT_MINUTES = 5
    }
}
