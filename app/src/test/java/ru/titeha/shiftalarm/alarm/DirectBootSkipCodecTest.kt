package ru.titeha.shiftalarm.alarm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * A3: кодек DE skip-маркеров — точная пара `(alarmId, triggerAtMillis)`, версионированный формат,
 * устойчивость к повреждённым данным.
 */
class DirectBootSkipCodecTest {

  @Test
  fun `round trip списка маркеров`() {
    val markers = listOf(
      SkippedMarker(alarmId = 1L, triggerAtMillis = 1_700_000_000_000L),
      SkippedMarker(alarmId = 42L, triggerAtMillis = 1_700_003_600_000L),
    )
    val decoded = DirectBootSkipCodec.decodeOrNull(DirectBootSkipCodec.encode(markers))
    assertEquals(markers, decoded)
  }

  @Test
  fun `пустой список`() {
    val encoded = DirectBootSkipCodec.encode(emptyList())
    assertEquals("v1", encoded)
    assertEquals(emptyList<SkippedMarker>(), DirectBootSkipCodec.decodeOrNull(encoded))
  }

  @Test
  fun `повреждённые данные не декодируются`() {
    assertNull(DirectBootSkipCodec.decodeOrNull("это не наш формат"))
    assertNull(DirectBootSkipCodec.decodeOrNull("v1\n1|нечисло"))
    assertNull(DirectBootSkipCodec.decodeOrNull("v1\n1|100|extra"))
    assertNull(DirectBootSkipCodec.decodeOrNull("v2\n1|100")) // неизвестная версия
    assertNull(DirectBootSkipCodec.decodeOrNull("v1\n1")) // неполная запись
  }
}
