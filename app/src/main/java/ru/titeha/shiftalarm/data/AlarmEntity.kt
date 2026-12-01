package ru.titeha.shiftalarm.data

import androidx.room.Entity
import androidx.room.PrimaryKey

/**
 * Один будильник в списке.
 *
 * Режимы (mode):
 *  - [MODE_WEEKLY] — по дням недели через [daysMask]. Пустая маска (0) = разовый: сработает
 *    в ближайшее подходящее время и затем отключится (или удалится при [deleteAfterFiring]).
 *    Если задан [targetEpochDay] — датированный разовый: ровно один звонок в выбранную местную
 *    календарную дату и время; после срабатывания или ручного выключения запись удаляется.
 *  - [MODE_SHIFT]  — по графику смен ([presetId] + [anchorEpochDay]).
 *  - [MODE_CALENDAR] — по производственному календарю страны (точка расширения
 *    [ru.titeha.shiftalarm.schedule.ProductionCalendars.DEFAULT_COUNTRY], сейчас «RU»):
 *    звонит в официальные нерабочие дни (Сб, Вс, праздники, перенесённые выходные); маска
 *    [daysMask] в этом режиме в расчёте не участвует (инвариант D-2 фазы D).
 *    Полярность [polarity] для этого режима не используется.
 */
@Entity(tableName = "alarms")
data class AlarmEntity(
  @PrimaryKey(autoGenerate = true) val id: Long = 0,
  val label: String = "",
  val enabled: Boolean = true,
  val hour: Int = 7,
  val minute: Int = 0,
  val mode: String = MODE_WEEKLY,
  /** Биты дней недели: бит 0 = Пн … бит 6 = Вс. 0 = разовый. */
  val daysMask: Int = 0,
  val presetId: String = "2x2",
  val anchorEpochDay: Long = 0L,
  /**
   * Произвольный цикл смен, сериализованный [ru.titeha.shiftalarm.schedule.ShiftCycleCodec].
   * null — использовать встроенный пресет [presetId] (старое поведение); иначе цикл берётся отсюда.
   */
  val cycleSpec: String? = null,
  /** Удалить запись после срабатывания (для разовых «выстрелил и забыл»). */
  val deleteAfterFiring: Boolean = false,
  /**
   * Режим цикла смен во время периодов без будильника (отпуск/больничный/отгул):
   *  - false — цикл «крутится» по календарю (отпуск лишь глушит звонок);
   *  - true — цикл «замораживается» (отпускные дни не считаются, фаза возобновляется с места ухода).
   */
  val freezeCycleDuringOff: Boolean = false,
  /**
   * Учитывать производственный календарь (праздники/переносы). false — как раньше (календарь не
   * влияет). true — звонок сверяется с календарём по [polarity] (см. `ShiftEngine`/`PersonalDayResolver`).
   */
  val honorHolidays: Boolean = false,
  /**
   * Полярность будильника относительно календаря ([ru.titeha.shiftalarm.schedule.AlarmPolarity]):
   * [POLARITY_WORK] — буди по рабочим (нерабочие глушатся); [POLARITY_REST] — буди по выходным.
   * Действует только при [honorHolidays] = true и [mode] = [MODE_WEEKLY].
   *
   * **Legacy (TD02):** после миграции 6→7 будильники в режиме MODE_CALENDAR больше не используют
   * эту колонку (движок берёт решение из режима). Колонка сохраняется — удаление и очистка
   * в отдельной будущей миграции (инвариант D-5).
   */
  val polarity: String = POLARITY_WORK,
  /**
   * Учебный будильник (собран мастером «Учёба»). Явный флаг вместо эвристики по форме цикла:
   * цикл «14 дней + якорь-понедельник» неотличим от вахты неделя/неделя. Управляет учебными
   * типами периодов (Каникулы/Сессия), скрытием «+блок» и бейджем чётной/нечётной недели.
   * Сбрасывается в false при выборе пресета или «Свой цикл».
   */
  val isStudy: Boolean = false,
  /**
   * Явная местная календарная дата (epoch day) датированного разового будильника.
   *
   * Действует только для weekly с пустой маской ([daysMask] = 0). null — legacy-разовый
   * («ближайшее время») или повторяющаяся запись. Для датированного [deleteAfterFiring] не
   * используется: запись удаляется после срабатывания и при ручном выключении (D2).
   */
  val targetEpochDay: Long? = null
) {
  companion object {
    const val MODE_WEEKLY = "weekly"
    const val MODE_SHIFT = "shift"

    /**
     * Режим «по производственному календарю страны»: звонит в официальные нерабочие дни.
     * Собственное значение режима вместо прежней комбинации `weekly + honorHolidays + REST`.
     */
    const val MODE_CALENDAR = "calendar"
    const val POLARITY_WORK = "WORK"
    const val POLARITY_REST = "REST"
  }
}
