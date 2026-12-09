package org.example.project.features.dsfinvk

import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.dto.dsfinvk.DsfinvkExportDto
import org.example.project.core.domain.dto.kassenbuch.KassenbuchDto
import org.example.project.core.domain.enums.kassenbuch.KassenbuchEntryType
import org.example.project.core.domain.enums.order.ItemStatus
import org.example.project.core.domain.enums.order.OrderStatus
import org.example.project.core.domain.enums.tse.TseSigningStatus
import org.example.project.features.dsfinvk.data.service.DsfinvkExportServiceImpl
import org.example.project.testutils.seed.FiscalTestDb
import org.example.project.testutils.seed.dsfinvkExportService
import org.example.project.testutils.seed.firstShopOrNull
import org.example.project.testutils.seed.kassenbuchEntry
import org.example.project.testutils.seed.tableSession
import org.example.project.utils.formatter.currentTimeStamp
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream
import java.math.BigDecimal
import java.util.zip.ZipInputStream
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Regression test for BON_NR collisions/zeros within a single Kassenabschluss (Task 18 / M6).
 *
 * Pre-fix, `BON_NR` was derived independently per source from unrelated numbering spaces:
 * - bills/orders: [DsfinvkExportServiceImpl.parseBillNumber] strips non-digits with a `?: 0L`
 *   fallback, so a non-numeric bill/order number (e.g. "DPS-ORIG") emits `BON_NR=0`, and two
 *   different numbers that happen to contain the same digit substring collide (e.g. "X-1" and
 *   "O-1" both parse to `1`).
 * - cancellations: `cancellation.id.value` (the Cancellation table's own PK sequence).
 * - kassenbuch: `belegNr.substringAfterLast('-')` parsed as Long, falling back to
 *   `entry.id.value` (the KassenbuchHeader table's own PK sequence) when unparsable.
 *
 * Because bills/orders/cancellations/kassenbuch entries are four independent `LongIdTable`s each
 * starting their own PK sequence at 1, the fallback/PK-derived values collide across sources
 * within the same Z-Bon (closing) — this test forces exactly that by making the first row of
 * every table have PK/number `1`. DSFinV-K requires `BON_NR` to be unique (and meaningful/non-zero)
 * within one Kassenabschluss.
 */
@Tag("testdb")
@DisplayName("DSFinV-K export — BON_NR uniqueness within a closing")
class DsfinvkBonNrUniquenessTest {
    private lateinit var db: FiscalTestDb

    @BeforeEach
    fun setup() {
        db = FiscalTestDb.open()
    }

    @AfterEach
    fun teardown() {
        db.close()
    }

    @Test
    fun `bills, order, cancellation and kassenbuch entry in one closing get unique non-zero BON_NR`() {
        val service = db.seed.dsfinvkExportService()
        val fiscal = db.fiscal
        val admin = db.seed.admin()
        val shop = db.seed.firstShopOrNull() ?: db.seed.shop()
        val tws = db.seed.tableSession("BN1")
        val now = currentTimeStamp()

        fiscal.terminal(deviceId = "unknown", clientId = "TERM-BN-TEST", registeredAt = now, lastSeenAt = now)

        val zBon =
            fiscal.zBon(
                shopId = shop.shopId,
                employeeId = admin.id,
                // Deliberately wide (not `now`..`now`): the Kassenbuch entry below is created through the
                // production writer at its own clock reading, which need not equal this test's captured
                // `now`. generateKassenbuchTransactions() falls back to a startTime<=createdAt<=endTime
                // scan when the entry has no zbon_id (it never has here) — a zero-width window would make
                // that scan miss and silently place the entry in its own phantom Z_NR=0 "closing",
                // defeating the point of this test (all 5 rows must be the SAME closing).
                startTime = LocalDateTime(2000, 1, 1, 0, 0),
                endTime = LocalDateTime(2100, 1, 1, 0, 0),
                createdAt = now,
                zbonNummer = 1L,
                totalDiscounts = BigDecimal.ZERO,
                adminTip = BigDecimal.ZERO,
                trainingRevenue = BigDecimal.ZERO,
                trainingBillCount = 0,
                refundAmount = BigDecimal.ZERO,
                stornoBillCount = 0,
            )

        // Bill #1: a non-numeric bill number — pre-fix parseBillNumber(..) ?: 0L → BON_NR=0.
        fiscal.bill(
            employeeId = admin.id,
            tableSessionId = tws.sessionId,
            billNumber = "DPS-ORIG",
            billAmount = BigDecimal("10.00"),
            paidAmount = BigDecimal("10.00"),
            tips = BigDecimal.ZERO,
            startTime = now,
            endTime = now,
            zBonId = zBon,
        )

        // Bill #2: number containing digit "1" — pre-fix parseBillNumber(..) → 1.
        fiscal.bill(
            employeeId = admin.id,
            tableSessionId = tws.sessionId,
            billNumber = "X-1",
            billAmount = BigDecimal("12.00"),
            paidAmount = BigDecimal("12.00"),
            tips = BigDecimal.ZERO,
            startTime = now,
            endTime = now,
            zBonId = zBon,
        )

        // Order #1: number containing digit "1" — pre-fix parseBillNumber(..) → 1, colliding
        // with Bill #2 above.
        fiscal.order(
            orderNumber = "O-1",
            employeeId = admin.id,
            tableSessionId = tws.sessionId,
            orderStatus = OrderStatus.CONFIRMED,
            orderTime = now,
            orderTotal = BigDecimal("5.00"),
            tseSigningStatus = TseSigningStatus.PENDING,
            isTraining = false,
        )

        // Cancellation #1: pre-fix bonNr = cancellation.id.value = 1, colliding with the two
        // rows above.
        val product = db.seed.product(db.seed.category("BN Cat").id, "Tea", "TEA")
        val cancelledItem =
            fiscal.orderItem(
                sessionId = tws.sessionId,
                productId = product.id,
                unitPrice = BigDecimal("3.00"),
                finalPrice = BigDecimal("3.00"),
                vatId = db.seed.defaultVatRates()[0],
                itemStatus = ItemStatus.CANCELLED,
                takeAway = false,
            )
        fiscal.cancellation(
            orderItemId = cancelledItem,
            reason = "test storno",
            employeeId = admin.id,
            createdAt = now,
            zBonId = zBon,
            tseSigningStatus = TseSigningStatus.PENDING,
            isTraining = false,
        )

        // Kassenbuch entry #1 with a non-numeric belegNr suffix — pre-fix
        // belegNr.substringAfterLast('-').toLongOrNull() is null → fallback to entry.id.value
        // = 1, colliding with the three rows above.
        db.seed.kassenbuchEntry(
            shopId = shop.shopId,
            employeeId = admin.id,
            headerData =
                KassenbuchDto.KassenbuchData(
                    entryType = KassenbuchEntryType.CASH_EXPENSE,
                    belegNr = "2026-07-XYZ",
                    vorzBetrag = "-4.0",
                    belegDatum = "09.07.2026",
                    belegtext = "Barausgabe",
                ),
            lineItemsData = listOf(KassenbuchDto.LineItemData(vorzBetrag = "-4.0", ustSatz = "19")),
        )

        val zip =
            runBlocking {
                service.generateExport(
                    DsfinvkExportDto.ExportRequestDto(startDate = "2000-01-01", endDate = "2100-01-01"),
                )
            }

        val transactionsCsv = readZipEntry(zip, "transactions.csv")
        assertNotNull(transactionsCsv, "transactions.csv must be present in the export ZIP")

        // BON_NR is column index 4 in transactions.csv (Z_KASSE_ID, Z_ERSTELLUNG, Z_NR, BON_ID,
        // BON_NR, ...).
        val rows = dataRows(transactionsCsv)
        val bonNrs = rows.map { it.split(";")[4].trim('"') }

        assertEquals(5, bonNrs.size, "expected 5 transaction header rows (2 bills + order + cancellation + kassenbuch); got:\n$transactionsCsv")

        assertTrue(bonNrs.none { it == "0" }, "BON_NR must never be 0 (meaningless); got $bonNrs")
        assertEquals(
            bonNrs.size,
            bonNrs.distinct().size,
            "BON_NR must be unique within the closing; got $bonNrs",
        )
    }

    /** Data rows (skip header) of a `\r\n`-terminated DSFinV-K CSV. */
    private fun dataRows(csv: String): List<String> = csv.split("\r\n").filter { it.isNotBlank() }.drop(1)

    /** Reads a single CSV entry (by filename suffix) out of the export ZIP as text, or null. */
    private fun readZipEntry(
        zip: ByteArray,
        name: String,
    ): String? {
        ZipInputStream(ByteArrayInputStream(zip)).use { zis ->
            var entry = zis.nextEntry
            while (entry != null) {
                if (entry.name.endsWith(name)) return zis.readBytes().decodeToString()
                entry = zis.nextEntry
            }
        }
        return null
    }
}
