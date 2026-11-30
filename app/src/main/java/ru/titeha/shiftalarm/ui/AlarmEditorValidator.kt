package ru.titeha.shiftalarm.ui

import ru.titeha.shiftalarm.data.AlarmEntity
import ru.titeha.shiftalarm.schedule.AlarmInstant
import ru.titeha.shiftalarm.schedule.AlarmTimes
import ru.titeha.shiftalarm.schedule.ShiftCategory
import ru.titeha.shiftalarm.schedule.ShiftPresets
import ru.titeha.shiftalarm.schedule.ShiftCycleCodec
import ru.titeha.shiftalarm.schedule.ShiftType
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId

/** Код проблемы, найденной перед сохранением редактора. */
enum class AlarmEditorIssueCode {
    WEEKLY_DAYS_REQUIRED,
    CUSTOM_CYCLE_INVALID,
    CUSTOM_CYCLE_EMPTY,
    CUSTOM_CYCLE_TOO_LONG,
    CUSTOM_CYCLE_RING_CONFLICT,
    SHIFT_GRAPH_NOT_SELECTED,
    DATED_TIME_IN_PAST
}

/** Одна понятная пользователю проблема настроек будильника. */
data class AlarmEditorIssue(
    val code: AlarmEditorIssueCode,
    val message: String
)

/** Результат проверки текущего черновика редактора. */
data class AlarmEditorValidation(
    val issues: List<AlarmEditorIssue>
) {
    /** Сохранение разрешено только при отсутствии блокирующих проблем. */
    val canSave: Boolean
        get() = issues.isEmpty()
}

/**
 * Чистая проверка настроек редактора перед сохранением.
 *
 * Валидатор не зависит от Compose и Android API, поэтому его правила проверяются
 * обычными unit-тестами. UI остаётся последним рубежом: даже если отдельный контрол
 * временно позволит собрать некорректный черновик, сохранить его нельзя.
 */
object AlarmEditorValidator {
    /** Максимальная длина пользовательского сменного цикла после развёртки блоков. */
    const val MAX_CUSTOM_CYCLE_DAYS = 60

    /**
     * Разовый будильник: для датированного дата/время должны быть в будущем (D2). Прошедшее время
     * не переносится на завтра автоматически — сохранение блокируется с объяснением. Legacy-разовый
     * без даты (ближайшее время) дополнительных правил не требует.
     */
    fun validateOnce(
        alarm: AlarmEntity,
        now: LocalDateTime = LocalDateTime.now(),
        zone: ZoneId = ZoneId.systemDefault(),
    ): AlarmEditorValidation {
        if (!AlarmTimes.isDated(alarm)) {
            return AlarmEditorValidation(emptyList())
        }

        val epochDay = alarm.targetEpochDay ?: return AlarmEditorValidation(emptyList())
        val date = try {
            LocalDate.ofEpochDay(epochDay)
        } catch (_: Exception) {
            return AlarmEditorValidation(
                listOf(
                    AlarmEditorIssue(
                        code = AlarmEditorIssueCode.DATED_TIME_IN_PAST,
                        message = "Не удалось прочитать выбранную дату. Выберите дату и время заново."
                    )
                )
            )
        }
        val target = date.atTime(alarm.hour, alarm.minute)

        if (AlarmInstant.epochMilli(target, zone) <= AlarmInstant.epochMilli(now, zone)) {
            return AlarmEditorValidation(
                listOf(
                    AlarmEditorIssue(
                        code = AlarmEditorIssueCode.DATED_TIME_IN_PAST,
                        message = "Дата и время уже прошли. Выберите будущие дату и время."
                    )
                )
            )
        }

        return AlarmEditorValidation(emptyList())
    }

    /**
     * Режиму «По выходным и праздникам» достаточно времени, выбранного в базовом
     * редакторе: дни повтора не требуются (маска в этом режиме на расчёт не влияет).
     */
    fun validateCalendar(alarm: AlarmEntity): AlarmEditorValidation {
        return AlarmEditorValidation(emptyList())
    }

    /** В режиме повтора должен быть выбран хотя бы один день недели. */
    fun validateWeekly(alarm: AlarmEntity): AlarmEditorValidation {
        if (alarm.daysMask != 0) {
            return AlarmEditorValidation(emptyList())
        }

        return AlarmEditorValidation(
            listOf(
                AlarmEditorIssue(
                    code = AlarmEditorIssueCode.WEEKLY_DAYS_REQUIRED,
                    message = "Для повтора выберите хотя бы один день недели."
                )
            )
        )
    }

    /**
     * Проверить сменный график.
     *
     * Встроенный пресет (`cycleSpec == null`) считается корректным, если он существует и
     * выбран: пустой/неизвестный `presetId` без своего цикла — проблема (с такой записью
     * будильник просто не звонил бы). Для своего цикла проверяются формат, непустой список,
     * общий лимит и конфликт разных звонков, которые одному циклу пришлось бы поставить
     * в один календарный день.
     */
    fun validateShift(alarm: AlarmEntity): AlarmEditorValidation {
        if (alarm.cycleSpec == null && ShiftPresets.byId(alarm.presetId) == null) {
            return AlarmEditorValidation(
                listOf(
                    AlarmEditorIssue(
                        code = AlarmEditorIssueCode.SHIFT_GRAPH_NOT_SELECTED,
                        message = "Выберите шаблон графика или соберите свой цикл."
                    )
                )
            )
        }
        val spec = alarm.cycleSpec ?: return AlarmEditorValidation(emptyList())
        val slots = ShiftCycleCodec.decodeOrNull(spec)
            ?: return AlarmEditorValidation(
                listOf(
                    AlarmEditorIssue(
                        code = AlarmEditorIssueCode.CUSTOM_CYCLE_INVALID,
                        message = "Пользовательский цикл повреждён. Выберите шаблон или создайте цикл заново."
                    )
                )
            )

        if (slots.isEmpty()) {
            return AlarmEditorValidation(
                listOf(
                    AlarmEditorIssue(
                        code = AlarmEditorIssueCode.CUSTOM_CYCLE_EMPTY,
                        message = "Добавьте в пользовательский цикл хотя бы один блок."
                    )
                )
            )
        }

        val issues = mutableListOf<AlarmEditorIssue>()

        if (slots.size > MAX_CUSTOM_CYCLE_DAYS) {
            issues += AlarmEditorIssue(
                code = AlarmEditorIssueCode.CUSTOM_CYCLE_TOO_LONG,
                message = "Пользовательский цикл содержит ${slots.size} дн. Максимум — $MAX_CUSTOM_CYCLE_DAYS."
            )
        }

        findFirstNightRingConflict(slots)?.let { conflict ->
            issues += AlarmEditorIssue(
                code = AlarmEditorIssueCode.CUSTOM_CYCLE_RING_CONFLICT,
                message = buildConflictMessage(conflict)
            )
        }

        return AlarmEditorValidation(issues)
    }

    /**
     * Найти первый случай, когда ночной звонок нельзя перенести накануне.
     *
     * Ночные слоты обрабатываются в том же порядке, что и нормализация в `AlarmTimes`:
     * если предыдущий день свободен, звонок переносится туда, а текущий слот очищается.
     * Если в предыдущем дне уже есть звонок на другое время, одному циклу понадобились бы
     * два разных звонка в одни сутки — текущая модель этого не поддерживает.
     *
     * Совпадающее время конфликтом не считается: один физический сигнал может выполнить
     * обе причины звонка. Это также сохраняет совместимость с нормализованными шаблонами.
     */
    private fun findFirstNightRingConflict(slots: List<ShiftType>): NightRingConflict? {
        val normalized = slots.toMutableList()

        for (index in slots.indices) {
            val sourceSlot = slots[index]
            val nightTime = sourceSlot.wakeTime ?: continue

            if (sourceSlot.category != ShiftCategory.NIGHT) {
                continue
            }

            val previousIndex = if (index == 0) slots.lastIndex else index - 1
            val previousSlot = normalized[previousIndex]
            val existingTime = previousSlot.wakeTime

            if (existingTime == null) {
                normalized[previousIndex] = previousSlot.copy(wakeTime = nightTime)
                normalized[index] = normalized[index].copy(wakeTime = null)
                continue
            }

            if (existingTime != nightTime) {
                return NightRingConflict(
                    nightName = sourceSlot.name,
                    nightTime = nightTime,
                    previousDayIndex = previousIndex,
                    existingTime = existingTime
                )
            }
        }

        return null
    }

    private fun buildConflictMessage(conflict: NightRingConflict): String {
        val nightName = conflict.nightName.ifBlank { "Ночная смена" }

        return "${nightName}: звонок ${conflict.nightTime.asClock()} должен быть накануне, " +
            "но в дне ${conflict.previousDayIndex + 1} цикла уже есть звонок " +
            "${conflict.existingTime.asClock()}. Один цикл пока не поддерживает " +
            "два разных звонка в одни сутки."
    }

    private fun LocalTime.asClock(): String {
        return "%02d:%02d".format(hour, minute)
    }

    private data class NightRingConflict(
        val nightName: String,
        val nightTime: LocalTime,
        val previousDayIndex: Int,
        val existingTime: LocalTime
    )
}
