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
import org.example.project.testutils.seed.createProduct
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
 * Regression test for `Z_START_ID`/`Z_ENDE_ID` in cashpointclosing.csv (Task 19 / M7).
 *
 * Pre-fix, [DsfinvkExportServiceImpl.generateStammAbschluss] derived `Z_START_ID`/`Z_ENDE_ID`
 * solely from the closing's Bills (sorted by `endTime`), even though a Kassenabschluss can also
 * contain Order (`O-`), Cancellation (`C-`) and Kassenbuch (`KB-`) transactions with their own
 * namespaced `BON_ID`s (see [org.example.project.export.dsfinvk.builder.BonIdNamespace]). Per
 * spec, `Z_START_ID`/`Z_ENDE_ID` = "Erste/Letzte BON_ID im Abschluss" — across ALL transactions,
 * not just bills. Two consequences of the bug:
 *  1. If a non-bill transaction is chronologically first or last, it was silently excluded.
 *  2. A closing with only Kassenbuch entries and no bills exported EMPTY `Z_START_ID`/`Z_ENDE_ID`.
 */
@Tag("testdb")
@DisplayName("DSFinV-K export — Z_START_ID/Z_ENDE_ID span all transaction types")
class DsfinvkZStartEndTest {
    private lateinit var db: FiscalTestDb

    private val service by lazy { db.seed.dsfinvkExportService() }

    @BeforeEach
    fun setup() {
        db = FiscalTestDb.open()
    }

    @AfterEach
    fun teardown() {
        db.close()
    }

    @Test
    fun `Z_START_ID and Z_ENDE_ID reflect the chronological first-last transaction across bill, order and cancellation`() {
        val admin = db.seed.admin()
        val shop = db.seed.firstShopOrNull() ?: db.seed.shop()
        val tws = db.seed.tableSession("ZSE1")

        db.fiscal.terminal(
            deviceId = "unknown",
            clientId = "TERM-ZSE-TEST",
            registeredAt = currentTimeStamp(),
            lastSeenAt = currentTimeStamp(),
        )

        val zBon =
            db.fiscal.zBon(
                shopId = shop.shopId,
                employeeId = admin.id,
                startTime = LocalDateTime(2000, 1, 1, 0, 0),
                endTime = LocalDateTime(2100, 1, 1, 0, 0),
                cancelledAmount = BigDecimal.ZERO,
                totalDiscounts = BigDecimal.ZERO,
                totalPosRevenue = BigDecimal.ZERO,
                adminTip = BigDecimal.ZERO,
                openingBalance = BigDecimal.ZERO,
                expenses = BigDecimal.ZERO,
                cashRevenue = BigDecimal.ZERO,
                closingBalance = BigDecimal.ZERO,
                createdAt = LocalDateTime(2026, 7, 9, 12, 0),
                trainingRevenue = BigDecimal.ZERO,
                trainingBillCount = 0,
                refundAmount = BigDecimal.ZERO,
                stornoBillCount = 0,
                zbonNummer = 1L,
            )
        val session = tws.sessionId

        // Chronological order within the closing: Order (08:00) -> Bill (09:00) -> Cancellation (10:00).
        // A naive lexicographic sort of the namespaced BON_IDs ("B-" < "C-" < "O-") would wrongly
        // pick the bill as first and the order as last; neither is correct here.
        val orderTime = LocalDateTime(2026, 7, 9, 8, 0)
        val billTime = LocalDateTime(2026, 7, 9, 9, 0)
        val cancellationTime = LocalDateTime(2026, 7, 9, 10, 0)

        val order =
            db.fiscal.order(
                orderNumber = "ORD-1",
                employeeId = admin.id,
                tableSessionId = session,
                orderStatus = OrderStatus.CONFIRMED,
                orderTime = orderTime,
                orderTotal = BigDecimal("5.00"),
                tseSigningStatus = TseSigningStatus.PENDING,
                isTraining = false,
            )

        val bill =
            db.fiscal.bill(
                employeeId = admin.id,
                tableSessionId = session,
                billNumber = "BILL-1",
                billAmount = BigDecimal("10.00"),
                paidAmount = BigDecimal("10.00"),
                tips = BigDecimal.ZERO,
                startTime = billTime,
                endTime = billTime,
                zBonId = zBon,
            )

        val cancelledItem =
            db.fiscal.orderItem(
                sessionId = session,
                productId = db.seed.createProduct(db.seed.category("ZSE Cat").id, "Tea", "TEA").id,
                unitPrice = BigDecimal("3.00"),
                finalPrice = BigDecimal("3.00"),
                vatId = db.seed.defaultVatRates()[0],
                itemStatus = ItemStatus.CANCELLED,
                takeAway = false,
            )
        val cancellation =
            db.fiscal.cancellation(
                orderItemId = cancelledItem,
                reason = "test storno",
                employeeId = admin.id,
                createdAt = cancellationTime,
                zBonId = zBon,
                tseSigningStatus = TseSigningStatus.PENDING,
                isTraining = false,
            )

        val expectedFirstBonId = "O-$order"
        val expectedLastBonId = "C-$cancellation"
        // Sanity: prove the naive lexicographic prefix sort would NOT produce this ordering.
        val billBonId = "B-$bill"
        assertTrue(
            listOf(billBonId, expectedFirstBonId, expectedLastBonId).sorted() != listOf(expectedFirstBonId, billBonId, expectedLastBonId),
            "fixture must NOT already be lexicographically ordered — otherwise this test can't distinguish chronological from lexicographic ordering",
        )

        val zip =
            runBlocking {
                service.generateExport(
                    DsfinvkExportDto.ExportRequestDto(startDate = "2000-01-01", endDate = "2100-01-01"),
                )
            }

        val closingCsv = readZipEntry(zip, "cashpointclosing.csv")
        assertNotNull(closingCsv, "cashpointclosing.csv must be present in the export ZIP")
        val closingRow = dataRows(closingCsv).single().split(";").map { it.trim('"') }

        // Columns per StammAbschlussRowDto: Z_KASSE_ID, Z_ERSTELLUNG, Z_NR, Z_BUCHUNGSTAG,
        // TAXONOMIE_VERSION, Z_START_ID(5), Z_ENDE_ID(6), ...
        val zStartId = closingRow[5]
        val zEndeId = closingRow[6]

        assertEquals(expectedFirstBonId, zStartId, "Z_START_ID must be the chronologically first transaction's BON_ID (the order), not the bill")
        assertEquals(expectedLastBonId, zEndeId, "Z_ENDE_ID must be the chronologically last transaction's BON_ID (the cancellation), not the bill")

        // Cross-check against transactions.csv: Z_START_ID/Z_ENDE_ID must line up with BON_NR=1 / BON_NR=N
        // for the same closing. Since BON_NR carries the PRINTED bill number (audit BKOPF-5),
        // it is no longer a chronological sequence — the linkage is BON_START, then BON_ENDE, then
        // BON_ID, exactly how generateStammAbschluss orders the closing.
        //
        // BON_ENDE joined the key when BON_START became the Vorgang's first ORDER time (M9): a
        // Kassenbeleg and the Bestellung it grew out of then start at the same instant, and
        // lexical BON_ID would put "B-…" ahead of the "O-…" that preceded it.
        val transactionsCsv = readZipEntry(zip, "transactions.csv")
        assertNotNull(transactionsCsv)
        val txRows = dataRows(transactionsCsv).map { it.split(";").map { c -> c.trim('"') } }
        // Columns: Z_KASSE_ID(0), Z_ERSTELLUNG(1), Z_NR(2), BON_ID(3), BON_NR(4), ...,
        // BON_START(9), BON_ENDE(10)
        val chronological = txRows.sortedWith(compareBy({ it[9] }, { it[10] }, { it[3] }))
        assertEquals(zStartId, chronological.first()[3], "Z_START_ID must equal the chronologically first row's BON_ID")
        assertEquals(zEndeId, chronological.last()[3], "Z_ENDE_ID must equal the chronologically last row's BON_ID")
    }

    @Test
    fun `Z_START_ID and Z_ENDE_ID are non-empty for a closing with only a Kassenbuch entry and no bills`() {
        val admin = db.seed.admin()
        val shop = db.seed.firstShopOrNull() ?: db.seed.shop()

        val zBon =
            db.fiscal.zBon(
                shopId = shop.shopId,
                employeeId = admin.id,
                // Deliberately wide window: see DsfinvkBonNrUniquenessTest for why (the Kassenbuch
                // entry's createdAt is stamped by a table default, not this test's clock).
                startTime = LocalDateTime(2000, 1, 1, 0, 0),
                endTime = LocalDateTime(2100, 1, 1, 0, 0),
                cancelledAmount = BigDecimal.ZERO,
                totalDiscounts = BigDecimal.ZERO,
                totalPosRevenue = BigDecimal.ZERO,
                adminTip = BigDecimal.ZERO,
                openingBalance = BigDecimal.ZERO,
                expenses = BigDecimal.ZERO,
                cashRevenue = BigDecimal.ZERO,
                closingBalance = BigDecimal.ZERO,
                createdAt = LocalDateTime(2026, 7, 9, 12, 0),
                trainingRevenue = BigDecimal.ZERO,
                trainingBillCount = 0,
                refundAmount = BigDecimal.ZERO,
                stornoBillCount = 0,
                zbonNummer = 1L,
            )

        db.seed.kassenbuchEntry(
            shopId = shop.shopId,
            employeeId = admin.id,
            headerData =
                KassenbuchDto.KassenbuchData(
                    entryType = KassenbuchEntryType.CASH_EXPENSE,
                    belegNr = "2026-07-KB1",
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

        val closingCsv = readZipEntry(zip, "cashpointclosing.csv")
        assertNotNull(closingCsv, "cashpointclosing.csv must be present in the export ZIP")
        val closingRow = dataRows(closingCsv).single().split(";").map { it.trim('"') }
        val zStartId = closingRow[5]
        val zEndeId = closingRow[6]

        assertTrue(zStartId.isNotBlank(), "Z_START_ID must be non-empty for a closing with only a Kassenbuch entry; got '$zStartId'")
        assertTrue(zEndeId.isNotBlank(), "Z_ENDE_ID must be non-empty for a closing with only a Kassenbuch entry; got '$zEndeId'")
        assertTrue(zStartId.startsWith("KB-"), "expected the Kassenbuch BON_ID namespace; got '$zStartId'")
        assertEquals(zStartId, zEndeId, "with a single transaction in the closing, Z_START_ID and Z_ENDE_ID must be equal")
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
