package ru.titeha.shiftalarm.data

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

/**
 * База приложения (Room).
 *
 * Версии схемы экспортируются в `app/schemas/` (`exportSchema = true`) — по ним пишутся
 * миграции и тест миграции. Переходы регистрируются через [addMigrations]; пересоздания
 * БД (`fallbackToDestructiveMigration`) нет — данные пользователя сохраняются при апгрейде.
 *
 * История версий:
 *  - v1 — таблица `alarms`.
 *  - v2 — фича «отпуск»: колонка `alarms.freezeCycleDuringOff` + таблица `alarm_periods`
 *    (см. [MIGRATION_1_2]).
 *  - v3 — редактор смен: колонка `alarms.cycleSpec` (произвольный цикл, см. [MIGRATION_2_3]).
 *  - v4 — интерактивный календарь: таблица `alarm_overrides` (пер-дневные правки/подмены,
 *    см. [MIGRATION_3_4]).
 *  - v5 — праздничный модуль: колонки `alarms.honorHolidays` + `alarms.polarity`
 *    (см. [MIGRATION_4_5]).
 *  - v6 — учебный профиль: колонка `alarms.isStudy` (явный флаг «учебный будильник»,
 *    см. [MIGRATION_5_6]).
 *  - v7 — «по календарю страны»: режим [AlarmEntity.MODE_CALENDAR] вынесен в собственное
 *    значение `mode` (см. [MIGRATION_6_7]); `honorHolidays` остаётся включённым.
 *  - v8 — пропуск текущего звонка из плашки PreRing: таблица `skipped_alarm_occurrences`
 *    (см. [MIGRATION_7_8]).
 *  - v9 — датированный разовый будильник: nullable-колонка `alarms.targetEpochDay` (местная
 *    календарная дата; NULL = прежнее поведение, см. [MIGRATION_8_9]).
 */
@Database(
  entities = [
    AlarmEntity::class,
    AlarmPeriod::class,
    AlarmOverride::class,
    SkippedAlarmOccurrence::class
  ],
  version = 9,
  exportSchema = true
)
abstract class AppDatabase : RoomDatabase() {

  abstract fun alarmDao(): AlarmDao
  abstract fun alarmPeriodDao(): AlarmPeriodDao
  abstract fun alarmOverrideDao(): AlarmOverrideDao
  abstract fun skippedAlarmOccurrenceDao(): SkippedAlarmOccurrenceDao

  companion object {
    @Volatile private var instance: AppDatabase? = null

    /**
     * Миграция 1→2 (фича «отпуск»): добавлена колонка цикла и таблица периодов.
     *
     * SQL таблицы/индекса скопирован дословно из эталонной схемы Room
     * (`app/schemas/.../2.json`, поле `createSql`) — иначе хэш схемы разойдётся
     * и Room упадёт на старте. Проверяется инструментальным тестом
     * `AppDatabaseMigrationTest` через `MigrationTestHelper.runMigrationsAndValidate`.
     */
    val MIGRATION_1_2 = object : Migration(1, 2) {
      override fun migrate(db: SupportSQLiteDatabase) {
        // alarms: новая колонка режима цикла во время периодов без будильника.
        // DEFAULT 0 нужен только для существующих строк при ALTER; в схеме Room
        // колонка без default — на валидацию это не влияет (проверяются тип/NOT NULL).
        db.execSQL(
          "ALTER TABLE `alarms` ADD COLUMN `freezeCycleDuringOff` INTEGER NOT NULL DEFAULT 0"
        )
        // Новая таблица периодов отпуска + индекс по alarmId (FK на alarms, CASCADE).
        db.execSQL(
          "CREATE TABLE IF NOT EXISTS `alarm_periods` (" +
            "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
            "`alarmId` INTEGER NOT NULL, " +
            "`fromEpochDay` INTEGER NOT NULL, " +
            "`toEpochDay` INTEGER NOT NULL, " +
            "`reason` TEXT NOT NULL, " +
            "FOREIGN KEY(`alarmId`) REFERENCES `alarms`(`id`) " +
            "ON UPDATE NO ACTION ON DELETE CASCADE )"
        )
        db.execSQL(
          "CREATE INDEX IF NOT EXISTS `index_alarm_periods_alarmId` " +
            "ON `alarm_periods` (`alarmId`)"
        )
      }
    }

    /**
     * Миграция 2→3 (редактор смен): добавлена nullable-колонка `cycleSpec` для произвольного
     * цикла. Простой ALTER без дефолта (колонка допускает NULL = «использовать пресет»).
     * Проверяется в `AppDatabaseMigrationTest`.
     */
    val MIGRATION_2_3 = object : Migration(2, 3) {
      override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE `alarms` ADD COLUMN `cycleSpec` TEXT")
      }
    }

    /**
     * Миграция 3→4 (интерактивный календарь): таблица `alarm_overrides` с пер-дневными правками
     * (подмены/исключения). SQL таблицы/индекса скопирован дословно из `app/schemas/.../4.json`
     * (поле `createSql`) — иначе хэш схемы разойдётся и Room упадёт на старте. Проверяется в
     * `AppDatabaseMigrationTest`.
     */
    val MIGRATION_3_4 = object : Migration(3, 4) {
      override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL(
          "CREATE TABLE IF NOT EXISTS `alarm_overrides` (" +
            "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
            "`alarmId` INTEGER NOT NULL, " +
            "`fromEpochDay` INTEGER NOT NULL, " +
            "`toEpochDay` INTEGER NOT NULL, " +
            "`category` TEXT NOT NULL, " +
            "`wakeMinutes` INTEGER, " +
            "`name` TEXT NOT NULL, " +
            "FOREIGN KEY(`alarmId`) REFERENCES `alarms`(`id`) " +
            "ON UPDATE NO ACTION ON DELETE CASCADE )"
        )
        db.execSQL(
          "CREATE INDEX IF NOT EXISTS `index_alarm_overrides_alarmId` " +
            "ON `alarm_overrides` (`alarmId`)"
        )
      }
    }

    /**
     * Миграция 4→5 (праздничный модуль): колонки `alarms.honorHolidays` (учитывать
     * производственный календарь) и `alarms.polarity` (буди по рабочим/выходным). Простые ALTER
     * с дефолтами (0 и 'WORK') — старые будильники ведут себя как раньше. Проверяется в
     * `AppDatabaseMigrationTest`.
     */
    val MIGRATION_4_5 = object : Migration(4, 5) {
      override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE `alarms` ADD COLUMN `honorHolidays` INTEGER NOT NULL DEFAULT 0")
        db.execSQL("ALTER TABLE `alarms` ADD COLUMN `polarity` TEXT NOT NULL DEFAULT 'WORK'")
      }
    }

    /**
     * Миграция 5→6 (учебный профиль): колонка `alarms.isStudy` — явный флаг «учебный будильник»
     * вместо эвристики по форме цикла. Простой ALTER с дефолтом 0 (старые будильники — не учебные).
     * Проверяется в `AppDatabaseMigrationTest`.
     */
    val MIGRATION_5_6 = object : Migration(5, 6) {
      override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE `alarms` ADD COLUMN `isStudy` INTEGER NOT NULL DEFAULT 0")
      }
    }

    /**
     * Миграция 6→7 (TD02, инвариант D-5): режим «по календарю страны» стал собственным
     * значением `mode` (см. [AlarmEntity.MODE_CALENDAR]). Переносим записи, которые выражали
     * его прежней комбинацией полей: `weekly` + включённый календарь + полярность REST.
     * Условие `honorHolidays = 1` обязательно: при выключенном тумблере REST не действовал,
     * запись фактически была weekly-WORK, и перенос изменил бы поведение.
     * `daysMask` не трогаем — в новом режиме она не участвует в расчёте, но остаётся данными
     * пользователя на случай возврата в weekly. Проверяется в `AppDatabaseMigrationTest`.
     */
    val MIGRATION_6_7 = object : Migration(6, 7) {
      override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL(
          "UPDATE alarms SET mode = 'calendar', honorHolidays = 1 " +
            "WHERE mode = 'weekly' AND polarity = 'REST' AND honorHolidays = 1"
        )
      }
    }

    /**
     * Миграция 7→8 (пропуск текущего звонка из плашки PreRing): таблица пропущенных срабатываний.
     * SQL таблицы/индекса скопирован дословно из `app/schemas/.../8.json` (поле `createSql`) —
     * иначе хэш схемы разойдётся и Room упадёт на старте. Проверяется в `AppDatabaseMigrationTest`.
     */
    val MIGRATION_7_8 = object : Migration(7, 8) {
      override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL(
          "CREATE TABLE IF NOT EXISTS `skipped_alarm_occurrences` (" +
            "`alarmId` INTEGER NOT NULL, " +
            "`triggerAtMillis` INTEGER NOT NULL, " +
            "PRIMARY KEY(`alarmId`, `triggerAtMillis`), " +
            "FOREIGN KEY(`alarmId`) REFERENCES `alarms`(`id`) " +
            "ON UPDATE NO ACTION ON DELETE CASCADE )"
        )
        db.execSQL(
          "CREATE INDEX IF NOT EXISTS `index_skipped_alarm_occurrences_alarmId` " +
            "ON `skipped_alarm_occurrences` (`alarmId`)"
        )
      }
    }

    /**
     * Миграция 8→9 (1.2.0, датированный разовый): nullable-колонка `alarms.targetEpochDay`.
     * NULL — все существующие записи: legacy-разовые и повторяющиеся сохраняют прежнее поведение.
     * Простой ALTER без дефолта. Проверяется в `AppDatabaseMigrationTest`.
     */
    val MIGRATION_8_9 = object : Migration(8, 9) {
      override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE `alarms` ADD COLUMN `targetEpochDay` INTEGER")
      }
    }

    fun get(context: Context): AppDatabase =
      instance ?: synchronized(this) {
        instance ?: Room.databaseBuilder(
          context.applicationContext,
          AppDatabase::class.java,
          "shiftalarm.db"
        )
          .addMigrations(
            MIGRATION_1_2,
            MIGRATION_2_3,
            MIGRATION_3_4,
            MIGRATION_4_5,
            MIGRATION_5_6,
            MIGRATION_6_7,
            MIGRATION_7_8,
            MIGRATION_8_9
          )
          .build().also { instance = it }
      }
  }
}
