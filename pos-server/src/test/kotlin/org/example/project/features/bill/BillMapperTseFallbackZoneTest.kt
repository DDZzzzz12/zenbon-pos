package org.example.project.features.bill

import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toInstant
import org.example.project.core.domain.enums.setup.TseMode
import org.example.project.features.tse.domain.repository.TseTransactionReader
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.sales.BillRow
import org.example.project.testutils.seed.sales.TseTransactionRow
import org.example.project.testutils.seed.sales.firstOrderTseStartTime
import org.example.project.testutils.seed.sales.historicBill
import org.example.project.testutils.seed.sales.historicOrder
import org.example.project.testutils.seed.sales.sessionOwner
import org.example.project.testutils.seed.sales.tseTransactionRow
import org.example.project.utils.builder.tse.toQrCodeDataDto
import org.example.project.utils.formatter.TimeProvider
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import java.util.TimeZone as JavaTimeZone

/**
 * STAM-2/TSER-10 (round 3), latent-bug guard the export-side test could not catch:
 * `TseTransaction.startTime`/`endTime` are shop-local wall times written via `currentTimeStamp()`
 * → `TimezoneConfig.getApplicationTimeZone()` (the SHOP zone, NOT the JVM default). The server-clock
 * fallbacks in `getFirstOrderTseStartTime` and `toQrCodeDataDto` must decode them with the SHOP zone
 * (`getTimeZone()`), not `TimeZone.currentSystemDefault()`.
 *
 * This test forces the two zones APART: JVM default = Asia/Tokyo (UTC+9), shop zone = Europe/Berlin
 * (UTC+2 in July). A 14:00 shop-local wall time resolves to 12:00Z under Berlin but 05:00Z under
 * Tokyo — the assertions pin the Berlin instant and reject the Tokyo one. With the old
 * `currentSystemDefault()` this went red (resolved via Tokyo).
 */
@Tag("testdb")
@DisplayName("Bill TSE server-clock fallback decodes with the shop zone, not the JVM default (STAM-2)")
class BillMapperTseFallbackZoneTest {
    private val berlin = TimeZone.of("Europe/Berlin")
    private val tokyo = TimeZone.of("Asia/Tokyo")
    private val wall = LocalDateTime(2026, 7, 15, 14, 0, 0) // shop-local start
    private val wallEnd = LocalDateTime(2026, 7, 15, 15, 0, 0) // shop-local end

    private var savedJvmDefault: JavaTimeZone? = null
    private lateinit var db: TestDbScope

    @BeforeEach
    fun setup() {
        savedJvmDefault = JavaTimeZone.getDefault()
        // JVM default deliberately DIFFERENT from the shop zone, so currentSystemDefault() != getTimeZone().
        JavaTimeZone.setDefault(JavaTimeZone.getTimeZone("Asia/Tokyo"))
        db = TestDbScope.open()
        // Shop zone = Europe/Berlin (the zone currentTimeStamp() would write startTime/endTime in).
        org.example.project.utils.formatter.registerTimeProvider(
            object : TimeProvider {
                // now() is irrelevant here — startTime/endTime are set to explicit wall times below.
                override fun now(): LocalDateTime = wall

                override fun getTimeZone(): TimeZone = berlin
            },
        )
    }

    @AfterEach
    fun teardown() {
        org.example.project.utils.formatter
            .registerTimeProvider(TimeProvider.SYSTEM_DEFAULT)
        db.close()
        savedJvmDefault?.let { JavaTimeZone.setDefault(it) }
    }

    private fun seedBillWithFirstOrder(): Long {
        val seed = db.seed
        val tws = seed.tableWithSession("FBZ-1")
        val employee = seed.sessionOwner(tws.sessionId)

        val orderTse =
            seed.tseTransactionRow(
                TseTransactionRow(
                    serial = "AB0912CD".repeat(8),
                    number = 42L,
                    processType = "Bestellung-V1",
                    mode = TseMode.NORMAL,
                    processDataHash = "hash",
                    signature = "c2ln",
                    signatureCounter = 7L,
                    signatureAlgorithm = "ecdsa-plain-SHA256",
                    publicKey = "cHVibGljLWtleQ==",
                    clientId = "POS-1",
                    startTime = wall,
                    endTime = wallEnd,
                    tseStartTimestamp = null, // force the server-clock fallback
                    tseTimestamp = null, // force the server-clock fallback
                ),
            )
        seed.historicOrder(tws.sessionId, employee, "ORD-FBZ-1", wall, "10.0000", tseTransactionId = orderTse)
        return seed.historicBill(BillRow(employee, tws.sessionId, "BILL-FBZ-1", "10.0000", "10.0000", wall, wallEnd))
    }

    @Test
    fun `getFirstOrderTseStartTime and QR fallback resolve via the shop zone, not the JVM default`() {
        val berlinStartEpoch = wall.toInstant(berlin).epochSeconds
        val tokyoStartEpoch = wall.toInstant(tokyo).epochSeconds
        val berlinEndEpoch = wallEnd.toInstant(berlin).epochSeconds
        // Sanity: the two zones genuinely diverge (7h offset difference in July).
        assertNotEquals(berlinStartEpoch, tokyoStartEpoch)

        val billId = seedBillWithFirstOrder()

        val firstOrderStart = db.seed.firstOrderTseStartTime(billId)
        assertEquals(
            berlinStartEpoch,
            firstOrderStart,
            "getFirstOrderTseStartTime must decode the shop-local startTime in the SHOP zone (Berlin)",
        )
        assertNotEquals(
            tokyoStartEpoch,
            firstOrderStart,
            "must NOT decode via the JVM default (Tokyo) — that was the latent STAM-2 bug",
        )

        val firstOrderTse =
            db.sql.long(
                "SELECT o.tse_transaction_id FROM t_order o JOIN bill b ON b.table_session = o.table_session_id " +
                    "WHERE b.id = ? AND o.tse_transaction_id IS NOT NULL ORDER BY o.order_time, o.id LIMIT 1",
                billId,
            )
        val qr = db.seed.read { db.seed.repository<TseTransactionReader>().findById(firstOrderTse) }!!.toQrCodeDataDto()!!

        assertEquals(
            berlinStartEpoch,
            qr.startTimeSeconds,
            "QR start-time fallback must decode startTime in the SHOP zone (Berlin)",
        )
        assertNotEquals(
            tokyoStartEpoch,
            qr.startTimeSeconds,
            "QR start-time fallback must NOT decode via the JVM default (Tokyo)",
        )
        assertEquals(
            berlinEndEpoch,
            qr.logTimeSeconds,
            "QR log-time fallback must decode endTime in the SHOP zone (Berlin)",
        )
    }
}
