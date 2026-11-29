package ru.titeha.shiftalarm.alarm

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * Результат чтения skip-файла: маркеры и признак повреждения (для диагностики; повреждение не
 * должно молча выглядеть как успешный пустой skip).
 */
data class SkipFileRead(
    val markers: List<SkippedMarker>,
    val corrupted: Boolean,
)

/**
 * Атомарное device-protected хранилище skip-маркеров на чистом `java.io` (без `android.*`) —
 * эквивалент `AtomicFile` с явным результатом записи.
 *
 * `android.util.AtomicFile.finishWrite` возвращает `void` и при отказе `renameTo` только пишет
 * `Log.e`, не сообщая вызывающему (проверено по исходнику AOSP `main`); это «неоднозначный исход»,
 * неприемлемый для контракта `commit=false`. Здесь вместо этого:
 *
 * 1. новый список сериализуется во временный файл `.tmp` и синхронизируется на диск;
 * 2. `.tmp` заменяет основной файл через `Files.move(..., REPLACE_EXISTING, ATOMIC_MOVE)`;
 *    неатомарного fallback нет — если ФС не поддерживает атомарную замену, возвращается `false`;
 * 3. при неудаче основной файл не меняется (атомарная замена либо целиком, либо никак), `.tmp`
 *    удаляется, возвращается `false` — старый подтверждённый snapshot остаётся читаемым;
 * 4. после успешной замены основной файл копируется в `.bak` (резерв на случай повреждения).
 *
 * Поддерживаемый контракт — **process death и reboot (без потери питания)**. Атомарный
 * `ATOMIC_MOVE` (POSIX `rename` на внутреннем DE-хранилище Android, ext4/f2fs) гарантирует, что
 * после завершения записи основной файл содержит либо старый, либо новый snapshot, никогда —
 * частичный. **Потеря питания не гарантируется**: `fsync` выполняется для файла, но синхронизация
 * каталога — best-effort. API `java.nio.file.Files.move` с `ATOMIC_MOVE` реализован в Libcore через
 * `rename(2)`; на устройстве это не перепроверялось (device-проверки не выполнялись).
 *
 * Чтение: основной файл → резервный `.bak` → безопасный пустой результат. Повреждённый основной
 * файл восстанавливается из резервного; признак повреждения возвращается вызывающему для
 * диагностики. Все экземпляры одного процесса должны сериализоваться внешним lock (см.
 * [DirectBootAlarmStore]), сам класс не синхронизирует файл между потоками.
 */
class DirectBootSkipFile private constructor(
    private val main: File,
    private val backup: File,
    private val tmp: File,
) {
    companion object {
        fun inDirectory(directory: File, name: String): DirectBootSkipFile =
            DirectBootSkipFile(
                main = File(directory, name),
                backup = File(directory, "$name.bak"),
                tmp = File(directory, "$name.tmp"),
            )
    }

    fun exists(): Boolean = main.exists() || backup.exists()

    /**
     * Прочитать последний подтверждённый snapshot. [SkipFileRead.corrupted] = true, если основной
     * (или резервный) файл существует, но не декодируется.
     */
    fun read(): SkipFileRead {
        val mainDecoded = decode(main)
        if (mainDecoded != null) return SkipFileRead(mainDecoded, corrupted = false)
        val backupDecoded = decode(backup)
        if (backupDecoded != null) return SkipFileRead(backupDecoded, corrupted = main.exists())
        return SkipFileRead(emptyList(), corrupted = main.exists() || backup.exists())
    }

    /**
     * Атомарно записать [markers]. Возвращает `true` только если новый snapshot подтверждён
     * (временный файл синхронизирован и заменил основной). При `false` основной файл не меняется.
     */
    fun write(markers: List<SkippedMarker>): Boolean {
        // 1. Записать во временный файл и синхронизировать (до замены).
        try {
            FileOutputStream(tmp).use { out ->
                out.write(DirectBootSkipCodec.encode(markers).toByteArray(Charsets.UTF_8))
                out.channel.force(true)
            }
        } catch (_: IOException) {
            tmp.delete()
            return false
        }

        // 2. Атомарная замена основного файла (при неудаче основной файл не меняется).
        if (!commitTmp()) {
            tmp.delete()
            return false
        }
        syncDirectory(main.parentFile)

        // 3. Резервная копия последнего подтверждённого snapshot (best-effort).
        try {
            main.copyTo(backup, overwrite = true)
        } catch (_: IOException) {
            // main валиден; backup остаётся прежним — контракт подтверждённого snapshot не нарушен.
        }
        return true
    }

    /**
     * Заменить основной файл временным ТОЛЬКО атомарно. Неатомарного fallback нет: при
     * `AtomicMoveNotSupportedException`/`IOException` возвращается `false`, и основной файл
     * не меняется (атомарная замена либо целиком, либо никак).
     */
    private fun commitTmp(): Boolean = try {
        Files.move(
            tmp.toPath(),
            main.toPath(),
            StandardCopyOption.REPLACE_EXISTING,
            StandardCopyOption.ATOMIC_MOVE,
        )
        true
    } catch (_: IOException) {
        false
    }

    private fun decode(file: File): List<SkippedMarker>? {
        if (!file.exists()) return null
        return try {
            DirectBootSkipCodec.decodeOrNull(file.readText(Charsets.UTF_8))
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Best-effort синхронизация каталога. Нужна только для устойчивости к потере питания, которая
     * НЕ входит в поддерживаемый контракт (process death/reboot не требуют directory fsync).
     */
    private fun syncDirectory(directory: File?) {
        if (directory == null) return
        try {
            java.nio.channels.FileChannel.open(
                directory.toPath(),
                java.nio.file.StandardOpenOption.READ,
            ).use { it.force(true) }
        } catch (_: Exception) {
            // Игнорируем: process-death/reboot контракт не зависит от durability каталога.
        }
    }
}
