package ru.titeha.shiftalarm.alarm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * A4: публикация подтверждённого снимка DE-маркеров для UI.
 *
 * Проверяется реальный файловый store (без fake): снимок появляется при первичной загрузке,
 * меняется только подтверждённой записью, переживает «перезапуск» (новый экземпляр), обновляется
 * после уборки/удаления и восстанавливается `reload()` при resume.
 */
class SkipSnapshotPublicationTest {

  @get:Rule
  val tmpFolder = TemporaryFolder()

  private val snapshots = mutableListOf<SkippedMarkersSnapshot>()

  private fun store(
    maxMarkers: Int = 10,
    legacy: List<SkippedMarker> = emptyList(),
  ): DirectBootSkipStore = DirectBootSkipStore(
    directory = tmpFolder.root,
    maxMarkers = maxMarkers,
    legacy = legacy,
    onSnapshot = { snapshots += it },
  )

  private fun marker(alarmId: Long, at: Long) = SkippedMarker(alarmId, at)

  private fun tmpFile(): File = File(tmpFolder.root, "skipped_v1.tmp")

  private fun last(): SkippedMarkersSnapshot = snapshots.last()

  @Test
  fun `первичная загрузка публикует маркеры с диска`() {
    assertEquals(MarkerAddResult.Added, store().add(marker(1, 100)))
    snapshots.clear()

    // «Перезапуск процесса»: новый экземпляр на той же директории.
    val restarted = store()
    assertEquals(listOf(marker(1, 100)), restarted.read())
    assertEquals(SkippedMarkersSnapshot.Loaded(listOf(marker(1, 100))), last())
  }

  @Test
  fun `успешное добавление публикует новый снимок`() {
    val store = store()
    assertEquals(MarkerAddResult.Added, store.add(marker(1, 100)))
    assertEquals(SkippedMarkersSnapshot.Loaded(listOf(marker(1, 100))), last())

    assertEquals(MarkerAddResult.Added, store.add(marker(2, 200)))
    assertEquals(
      SkippedMarkersSnapshot.Loaded(listOf(marker(1, 100), marker(2, 200))),
      last()
    )
  }

  @Test
  fun `идемпотентный повтор не меняет снимок`() {
    val store = store()
    store.add(marker(1, 100))
    val countAfterAdd = snapshots.size

    assertEquals(MarkerAddResult.Added, store.add(marker(1, 100)))
    assertEquals(countAfterAdd, snapshots.size)
  }

  @Test
  fun `отказ записи не публикует ложный успешный skip`() {
    val store = store()
    assertEquals(MarkerAddResult.Added, store.add(marker(1, 100)))
    snapshots.clear()

    // Имитируем отказ записи: путь временного файла занят директорией.
    tmpFile().mkdirs()
    assertEquals(MarkerAddResult.WriteFailed, store.add(marker(2, 200)))
    tmpFile().delete()

    assertTrue(snapshots.isEmpty())
    assertEquals(listOf(marker(1, 100)), store.read())
  }

  @Test
  fun `отказ удаления и записи целиком не публикует изменение`() {
    val store = store()
    store.add(marker(1, 100))
    store.add(marker(1, 200))
    snapshots.clear()

    tmpFile().mkdirs()
    assertFalse(store.remove(1L, 100L))
    // После неудачной записи temp-путь мог быть очищен — блокируем его снова.
    tmpFile().mkdirs()
    assertFalse(store.write(listOf(marker(9, 900))))
    tmpFile().delete()

    assertTrue(snapshots.isEmpty())
    assertEquals(listOf(marker(1, 100), marker(1, 200)), store.read())
  }

  @Test
  fun `уборка прошедших маркеров публикует актуальный снимок`() {
    val store = store()
    store.add(marker(1, 100))
    store.add(marker(1, 500))
    snapshots.clear()

    // Так же, как prune после успешной записи DE-плана: удаление прошедших маркеров.
    assertTrue(store.removeOlderThan(300))

    assertEquals(SkippedMarkersSnapshot.Loaded(listOf(marker(1, 500))), last())
  }

  @Test
  fun `reload восстанавливает снимок с диска при resume`() {
    val store = store()
    store.add(marker(1, 100))
    snapshots.clear()

    // Другой экземпляр (как reconcile/уборка в другом месте процесса) пишет файл.
    val other = DirectBootSkipStore(tmpFolder.root, maxMarkers = 10)
    assertTrue(other.write(listOf(marker(4, 400))))

    store.reload()
    assertEquals(SkippedMarkersSnapshot.Loaded(listOf(marker(4, 400))), last())
    assertEquals(listOf(marker(4, 400)), store.read())
  }

  @Test
  fun `legacy маркеры без файла публикуются как подтверждённые`() {
    store(legacy = listOf(marker(3, 300))).read()
    assertEquals(SkippedMarkersSnapshot.Loaded(listOf(marker(3, 300))), last())
  }

  @Test
  fun `повреждённый файл публикует недоступность а не пустой набор`() {
    assertEquals(MarkerAddResult.Added, store().add(marker(1, 100)))
    File(tmpFolder.root, "skipped_v1").writeText("повреждённые данные")
    File(tmpFolder.root, "skipped_v1.bak").delete()
    snapshots.clear()

    store().read()
    assertTrue(last() is SkippedMarkersSnapshot.Unavailable)
  }

  @Test
  fun `повреждённый файл с backup тоже недоступен для достоверного превью`() {
    val store = store()
    store.add(marker(1, 100))
    store.add(marker(1, 200))
    File(tmpFolder.root, "skipped_v1").writeText("повреждённые данные")
    snapshots.clear()

    // Backup читается и защита сохраняется, но выдавать его за достоверный снимок нельзя.
    assertEquals(listOf(marker(1, 100), marker(1, 200)), store().read())
    assertTrue(last() is SkippedMarkersSnapshot.Unavailable)
  }
}
