package ru.titeha.shiftalarm.alarm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * A3.2a: атомарное файловое хранилище DE skip-маркеров — детерминированные тесты на реальных
 * файлах (JVM, без fake). Проверяют именно выбранный persistence-контракт: temp + fsync + rename +
 * backup, старый подтверждённый snapshot остаётся при неудачной записи, повреждение основного
 * файла восстанавливается из backup, новый экземпляр читает только подтверждённый snapshot.
 */
class DirectBootSkipFileTest {

  @get:Rule
  val tmpFolder = TemporaryFolder()

  private fun file(): DirectBootSkipFile = DirectBootSkipFile.inDirectory(tmpFolder.root, "skipped_v1")

  private fun tmpFile(): File = File(tmpFolder.root, "skipped_v1.tmp")

  private fun marker(alarmId: Long, at: Long) = SkippedMarker(alarmId, at)

  @Test
  fun `успешная запись и чтение после создания нового store`() {
    val file = file()
    assertTrue(file.write(listOf(marker(1, 100))))
    assertEquals(SkipFileRead(listOf(marker(1, 100)), corrupted = false), file.read())
  }

  @Test
  fun `ошибка временного файла - старый snapshot остаётся подтверждённым`() {
    val file = file()
    assertTrue(file.write(listOf(marker(1, 100))))

    // Имитируем отказ создания temp-файла: путь занят директорией.
    tmpFile().mkdirs()
    assertFalse(file.write(listOf(marker(1, 100), marker(2, 200))))

    // Старый подтверждённый snapshot остаётся читаемым; новый не становится подтверждённым.
    assertEquals(SkipFileRead(listOf(marker(1, 100)), corrupted = false), file.read())
  }

  @Test
  fun `новый экземпляр читает только подтверждённый snapshot как перезапуск`() {
    val file = file()
    assertTrue(file.write(listOf(marker(1, 100))))

    tmpFile().mkdirs()
    file.write(listOf(marker(1, 100), marker(2, 200))) // не подтверждено
    tmpFile().delete()

    // «Перезапуск»: новый экземпляр на той же директории.
    val restarted = DirectBootSkipFile.inDirectory(tmpFolder.root, "skipped_v1")
    assertEquals(SkipFileRead(listOf(marker(1, 100)), corrupted = false), restarted.read())
  }

  @Test
  fun `повреждённый основной файл восстанавливается из backup`() {
    val file = file()
    assertTrue(file.write(listOf(marker(1, 100))))
    assertTrue(file.write(listOf(marker(1, 100), marker(2, 200))))

    // Повреждаем основной файл; backup содержит последний подтверждённый snapshot.
    File(tmpFolder.root, "skipped_v1").writeText("повреждённые данные")

    assertEquals(
      SkipFileRead(listOf(marker(1, 100), marker(2, 200)), corrupted = true),
      file.read(),
    )
  }
}

/**
 * A3.2a: политика поверх атомарного файла — идемпотентность, лимит без произвольного вытеснения,
 * точечное удаление и отказ удаления не меняют подтверждённое состояние.
 */
class DirectBootSkipStoreTest {

  @get:Rule
  val tmpFolder = TemporaryFolder()

  private fun store(maxMarkers: Int = 10): DirectBootSkipStore =
    DirectBootSkipStore(tmpFolder.root, maxMarkers)

  private fun tmpFile(): File = File(tmpFolder.root, "skipped_v1.tmp")

  private fun marker(alarmId: Long, at: Long) = SkippedMarker(alarmId, at)

  @Test
  fun `повторная запись той же пары идемпотентна`() {
    val store = store()
    assertEquals(MarkerAddResult.Added, store.add(marker(1, 100)))
    assertEquals(MarkerAddResult.Added, store.add(marker(1, 100)))
    assertEquals(listOf(marker(1, 100)), store.read())
  }

  @Test
  fun `запись второго marker сохраняет оба`() {
    val store = store()
    assertEquals(MarkerAddResult.Added, store.add(marker(1, 100)))
    assertEquals(MarkerAddResult.Added, store.add(marker(2, 200)))
    assertEquals(listOf(marker(1, 100), marker(2, 200)), store.read())
  }

  @Test
  fun `удаление ровно одной пары`() {
    val store = store()
    store.add(marker(1, 100))
    store.add(marker(1, 200))
    assertTrue(store.remove(1L, 100L))
    assertEquals(listOf(marker(1, 200)), store.read())
  }

  @Test
  fun `отказ удаления не меняет подтверждённое состояние`() {
    val store = store()
    store.add(marker(1, 100))
    store.add(marker(1, 200))

    tmpFile().mkdirs() // следующая запись (после удаления) не подтвердится
    assertFalse(store.remove(1L, 100L))
    tmpFile().delete()

    assertEquals(listOf(marker(1, 100), marker(1, 200)), store.read())
  }

  @Test
  fun `лимит отклоняет новую операцию без вытеснения живых маркеров`() {
    val store = store(maxMarkers = 2)
    assertEquals(MarkerAddResult.Added, store.add(marker(1, 100)))
    assertEquals(MarkerAddResult.Added, store.add(marker(2, 200)))
    assertEquals(MarkerAddResult.LimitReached, store.add(marker(3, 300)))
    assertEquals(listOf(marker(1, 100), marker(2, 200)), store.read())
  }

  // --- legacy-импорт (SharedPreferences → файл): неудачный перенос не теряет защиту ---

  @Test
  fun `legacy маркеры видны пока файла нет - защита не теряется`() {
    val store = DirectBootSkipStore(
      tmpFolder.root,
      maxMarkers = 10,
      legacy = listOf(marker(1, 100)),
    )
    assertEquals(listOf(marker(1, 100)), store.read())
    assertFalse(store.exists()) // файл ещё не создан — legacy живёт in-memory
  }

  @Test
  fun `первая успешная запись переносит legacy в файл`() {
    val store = DirectBootSkipStore(
      tmpFolder.root,
      maxMarkers = 10,
      legacy = listOf(marker(1, 100)),
    )
    assertEquals(MarkerAddResult.Added, store.add(marker(2, 200)))

    // «Перезапуск» без legacy: файл содержит и legacy, и новый маркер.
    val restarted = DirectBootSkipStore(tmpFolder.root, maxMarkers = 10)
    assertEquals(listOf(marker(1, 100), marker(2, 200)), restarted.read())
  }
}
