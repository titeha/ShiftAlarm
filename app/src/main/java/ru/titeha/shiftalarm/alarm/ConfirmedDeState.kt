package ru.titeha.shiftalarm.alarm

/**
 * A3.4 (R-C4-1/R-C4-2): подтверждённое состояние device-protected prefs в памяти процесса.
 *
 * SharedPreferences применяет изменения в памяти **до** записи на диск: при `commit() == false`
 * значение в памяти уже новое, а на диске — прежнее. Поэтому «прочитать из prefs» ≠ «прочитать
 * подтверждённое», и по одному лишь чтению нельзя решать ни про уборку маркеров (план), ни про
 * throttle (отметка уборки). Эти два маленьких держателя фиксируют только подтверждённые значения;
 * начальное значение загружается из prefs (после перезапуска память = диск).
 *
 * Чистые (без Android) — покрыты unit-тестами на модели «память изменена / диск старый».
 */

/**
 * Подтверждённость DE-плана, лежащего в памяти prefs.
 *
 * `null` (в этом процессе план ещё не писали) означает «память = диск» — план подтверждён.
 * После успешной записи — подтверждён; после неуспешной — НЕТ, пока запись не удастся снова:
 * иначе уборка маркеров могла бы опереться на план, которого на диске нет (после ребута он вернётся).
 */
internal class PlanWriteState {
    private var lastWriteConfirmed: Boolean? = null

    fun onWrite(saved: Boolean) {
        lastWriteConfirmed = saved
    }

    /** Можно ли доверять плану в памяти как подтверждённому. */
    val isConfirmed: Boolean
        get() = lastWriteConfirmed != false
}

/**
 * Подтверждённая отметка последней успешной уборки маркеров.
 *
 * [read] отдаёт подтверждённое значение: до первой загрузки — то, что лежит в prefs (после
 * перезапуска это состояние диска), дальше — только успешно записанные отметки. Неуспешный
 * `commit()` оставляет «грязную» память prefs, но не двигает подтверждённую отметку, поэтому
 * следующий запуск снова due (безопасный повтор вместо ложного throttle).
 */
internal class ConfirmedStamp {
    private var loaded = false
    private var confirmed: Long? = null

    fun read(loadPersisted: () -> Long?): Long? {
        if (!loaded) {
            confirmed = loadPersisted()
            loaded = true
        }
        return confirmed
    }

    fun onWrite(saved: Boolean, atMillis: Long) {
        if (saved) confirmed = atMillis
    }
}
