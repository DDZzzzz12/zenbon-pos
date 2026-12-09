package org.example.project.db.adapters

import kotlinx.datetime.LocalDateTime
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import org.example.project.money.Decimal
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

@OptIn(ExperimentalUuidApi::class)
class AdapterTest {
    @Test
    fun decimalEncodePadsToScale() {
        assertEquals("1.20000", DecimalTextAdapter(5).encode(Decimal.parse("1.2")))
    }

    @Test
    fun decimalDecodeNormalisesToColumnScale() {
        assertTrue(DecimalTextAdapter(4).decode("0.3000").equalsExact(Decimal.parse("0.3000")))
        assertTrue(DecimalTextAdapter(4).decode("0.30").equalsExact(Decimal.parse("0.3000")))
    }

    @Test
    fun decimalDecodeNeverRounds() {
        assertFailsWith<IllegalArgumentException> { DecimalTextAdapter(5).decode("1.234567") }
    }

    @Test
    fun localDateTimeEncodeIsFixedWidth() {
        assertEquals("2026-11-04T09:15:00.120000", LocalDateTimeTextAdapter.encode(LocalDateTime(2026, 11, 4, 9, 15, 0, 120_000_000)))
        assertEquals("2026-11-04T09:15:00.123456", LocalDateTimeTextAdapter.encode(LocalDateTime(2026, 11, 4, 9, 15, 0, 123_456_789)))
    }

    @Test
    fun localDateTimeDecodeAcceptsBothEngines() {
        val expected = LocalDateTime(2026, 11, 4, 9, 15, 0, 120_000_000)
        listOf("2026-11-04T09:15:00.120000", "2026-11-04 09:15:00.12", "2026-11-04 09:15:00.120000").forEach {
            assertEquals(expected, LocalDateTimeTextAdapter.decode(it), it)
        }
        assertEquals(LocalDateTime(2026, 11, 4, 9, 15, 0, 0), LocalDateTimeTextAdapter.decode("2026-11-04 09:15:00"))
    }

    @Test
    fun instantRoundTripsBothForms() {
        val instant = Instant.parse("2026-11-04T08:15:00.12Z")
        assertEquals("2026-11-04T08:15:00.120000Z", InstantTextAdapter.encode(instant))
        assertEquals(instant, InstantTextAdapter.decode("2026-11-04T08:15:00.120000Z"))
        assertEquals(instant, InstantTextAdapter.decode("2026-11-04 08:15:00.12+00"))
    }

    @Test
    fun uuidRoundTripsAsLowerCaseCanonicalText() {
        val uuid = Uuid.parse("6F9619FF-8B86-D011-B42D-00C04FC964FF")
        assertEquals("6f9619ff-8b86-d011-b42d-00c04fc964ff", UuidTextAdapter.encode(uuid))
        assertEquals(uuid, UuidTextAdapter.decode("6f9619ff-8b86-d011-b42d-00c04fc964ff"))
    }

    @Test
    fun uuidDecodeRejectsGarbage() {
        assertFailsWith<IllegalArgumentException> { UuidTextAdapter.decode("not-a-uuid") }
    }

    @Test
    fun jsonEncodesCompactAndDecodesPostgresSpacing() {
        val adapter = JsonTextAdapter(ListSerializer(String.serializer()))
        assertEquals("""["a","b"]""", adapter.encode(listOf("a", "b")))
        assertEquals(listOf("a", "b"), adapter.decode("[\"a\", \"b\"]"))
    }
}
