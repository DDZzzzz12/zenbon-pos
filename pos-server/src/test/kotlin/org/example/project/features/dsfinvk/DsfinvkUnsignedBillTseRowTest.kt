package org.example.project.features.dsfinvk

import kotlinx.coroutines.runBlocking
import org.example.project.core.domain.dto.dsfinvk.DsfinvkExportDto
import org.example.project.core.domain.enums.bill.PaymentStatus
import org.example.project.core.domain.enums.setup.TseMode
import org.example.project.core.domain.enums.tse.TseSigningStatus
import org.example.project.testutils.seed.FiscalTestDb
import org.example.project.testutils.seed.dsfinvkExportService
import org.example.project.testutils.seed.firstShopOrNull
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
 * Guards DSFinV-K compliance item C4: every bill that appears in `transactions.csv` must
 * have a matching row in `transactions_tse.csv`, even when the bill was committed while
 * the TSE was unavailable (`tseTransaction == null`, `tseSigningStatus = FAILED`). Dropping
 * such bills from `transactions_tse.csv` silently loses the fiscal-outage record, which is
 * a §146a AO violation: a fiscally-relevant Beleg would carry no TSE signature and no
 * documented reason why.
 */
@Tag("testdb")
@DisplayName("DSFinV-K transactions_tse.csv — unsigned/failed bills still get a row with TSE_TA_FEHLER")
class DsfinvkUnsignedBillTseRowTest {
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
    fun `unsigned bill with FAILED tseSigningStatus appears in transactions_tse csv with a populated TSE_TA_FEHLER`() {
        var bonId = ""
        var signedBonId = ""

        val admin = db.seed.admin()
        val shop = db.seed.firstShopOrNull() ?: db.seed.shop()
        val cash = db.seed.paymentType("Cash", isCash = true)
        val tws = db.seed.tableSession("TSEFAIL1")
        val now = currentTimeStamp()

        db.fiscal.terminal(
            deviceId = "unknown",
            clientId = "TERM-TSE-FAIL-TEST",
            registeredAt = now,
            lastSeenAt = now,
        )

        val zBon =
            db.fiscal.zBon(
                shopId = shop.shopId,
                employeeId = admin.id,
                startTime = now,
                endTime = now,
                cancelledAmount = BigDecimal.ZERO,
                totalDiscounts = BigDecimal.ZERO,
                totalPosRevenue = BigDecimal.ZERO,
                adminTip = BigDecimal.ZERO,
                openingBalance = BigDecimal.ZERO,
                expenses = BigDecimal.ZERO,
                cashRevenue = BigDecimal.ZERO,
                closingBalance = BigDecimal.ZERO,
                createdAt = now,
                trainingRevenue = BigDecimal.ZERO,
                trainingBillCount = 0,
                refundAmount = BigDecimal.ZERO,
                stornoBillCount = 0,
                zbonNummer = 1L,
            )
        val session = tws.sessionId

        // Bill committed while the TSE was unavailable: no TseTransaction, terminal
        // signing status FAILED (TseFailureBehavior.FAIL path).
        val sale =
            db.fiscal.bill(
                employeeId = admin.id,
                tableSessionId = session,
                billNumber = "TSE-FAIL-A",
                billAmount = BigDecimal("10.00"),
                paidAmount = BigDecimal("10.00"),
                tips = BigDecimal.ZERO,
                startTime = now,
                endTime = now,
                zBonId = zBon,
                tseTransactionId = null,
                tseSigningStatus = TseSigningStatus.FAILED,
            )
        db.fiscal.payment(
            billId = sale,
            paymentTypeId = cash.id,
            amount = BigDecimal("10.00"),
            currency = "EUR",
            paymentStatus = PaymentStatus.COMPLETED,
            paymentTime = now,
        )

        // BON_ID is namespaced per source (audit finding C5): bills use the "B-" prefix.
        bonId = "B-$sale"

        // Control bill: genuinely TSE-signed. Pins the tse != null -> null branch so a
        // future change can't start flagging valid signatures with a TSE_TA_FEHLER.
        val signedTse =
            db.fiscal.tseTransaction(
                tseSerialNumber = "TSE-TEST-SERIAL",
                transactionNumber = 99L,
                processType = "Kassenbeleg-V1",
                processDataHash = "hash",
                signature = "signature-bytes",
                signatureCounter = 3L,
                signatureAlgorithm = "ecdsa-plain-SHA384",
                startTime = now,
                endTime = now,
                tseMode = TseMode.NORMAL, // a REAL device: SIMULATION is no longer genuine Absicherung (H8)
            )
        val signedSale =
            db.fiscal.bill(
                employeeId = admin.id,
                tableSessionId = session,
                billNumber = "TSE-OK-A",
                billAmount = BigDecimal("5.00"),
                paidAmount = BigDecimal("5.00"),
                tips = BigDecimal.ZERO,
                startTime = now,
                endTime = now,
                zBonId = zBon,
                tseTransactionId = signedTse,
                tseSigningStatus = TseSigningStatus.SIGNED,
            )
        db.fiscal.payment(
            billId = signedSale,
            paymentTypeId = cash.id,
            amount = BigDecimal("5.00"),
            currency = "EUR",
            paymentStatus = PaymentStatus.COMPLETED,
            paymentTime = now,
        )
        signedBonId = "B-$signedSale"

        val zip =
            runBlocking {
                service.generateExport(
                    DsfinvkExportDto.ExportRequestDto(startDate = "2000-01-01", endDate = "2100-01-01"),
                )
            }

        assertTrue(zip.isNotEmpty(), "export ZIP must not be empty")

        val transactionsCsv = readZipEntry(zip, "transactions.csv")
        assertNotNull(transactionsCsv, "transactions.csv must be present in the export")
        // BON_ID is column index 3 in both transactions.csv and transactions_tse.csv.
        assertNotNull(
            findRowByBonId(transactionsCsv, bonId),
            "unsigned bill's BON_ID must appear in transactions.csv",
        )

        val transactionsTseCsv = readZipEntry(zip, "transactions_tse.csv")
        assertNotNull(transactionsTseCsv, "transactions_tse.csv must be present in the export")

        val row = findRowByBonId(transactionsTseCsv, bonId)
        assertNotNull(row, "unsigned bill's BON_ID must have a matching row in transactions_tse.csv")

        val columns = row.trimEnd().split(";").map { it.trim('"') }
        val tseTaFehler = columns.getOrNull(11)
        assertTrue(
            tseTaFehler?.isNotBlank() == true,
            "unsigned bill must have a transactions_tse row with TSE_TA_FEHLER populated (was '$tseTaFehler')",
        )

        // TSE signature fields must be empty for an unsigned bill; TSE_TANR carries the 0
        // sentinel (real transaction numbers start at 1).
        val tseTanr = columns.getOrNull(5)
        assertEquals("", tseTanr, "unsigned bill has no transaction — TSE_TANR must be empty (STAM-4)")
        val tseTaSig = columns.getOrNull(10)
        assertTrue(tseTaSig.isNullOrBlank(), "unsigned bill must not carry a TSE_TA_SIG (was '$tseTaSig')")

        // The genuinely-signed control bill must have an EMPTY TSE_TA_FEHLER: a valid
        // signature is never an error.
        val signedRow = findRowByBonId(transactionsTseCsv, signedBonId)
        assertNotNull(signedRow, "signed bill's BON_ID must have a matching row in transactions_tse.csv")
        val signedColumns = signedRow.trimEnd().split(";").map { it.trim('"') }
        val signedTseTaFehler = signedColumns.getOrNull(11)
        assertTrue(
            signedTseTaFehler.isNullOrBlank(),
            "genuinely signed bill must have an EMPTY TSE_TA_FEHLER (was '$signedTseTaFehler')",
        )
    }

    /**
     * Finds the CSV data row whose BON_ID (column index 3) exactly equals [bonId]. Matching the
     * parsed column instead of a substring avoids false hits from small integer IDs colliding
     * with Z_NR or amount fields.
     */
    private fun findRowByBonId(
        csv: String,
        bonId: String,
    ): String? =
        csv.lineSequence().drop(1).firstOrNull { line ->
            line
                .trimEnd()
                .split(";")
                .getOrNull(3)
                ?.trim('"') == bonId
        }

    private fun readZipEntry(
        zip: ByteArray,
        name: String,
    ): String? {
        ZipInputStream(ByteArrayInputStream(zip)).use { zis ->
            var entry = zis.nextEntry
            while (entry != null) {
                if (entry.name.substringAfterLast('/') == name) return zis.readBytes().decodeToString()
                entry = zis.nextEntry
            }
        }
        return null
    }
}
