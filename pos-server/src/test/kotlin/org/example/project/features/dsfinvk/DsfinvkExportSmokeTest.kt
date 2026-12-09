package org.example.project.features.dsfinvk

import kotlinx.coroutines.runBlocking
import org.example.project.core.domain.dto.dsfinvk.DsfinvkExportDto
import org.example.project.core.domain.enums.bill.PaymentStatus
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
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * End-to-end smoke test for the full DSFinV-K ZIP export (`generateExport`): the exporter must
 * represent a storno's tender correctly in `datapayment.csv`. Complements the focused [DsfinvkDataPaymentsStornoTest]; this one drives
 * the whole ~25-generator pipeline so a regression in any of them surfaces here.
 */
@Tag("testdb")
@DisplayName("DSFinV-K generateExport — smoke")
class DsfinvkExportSmokeTest {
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
    fun `full export with a storno succeeds and negates storno tender`() {
        val admin = db.seed.admin()
        val shop = db.seed.firstShopOrNull() ?: db.seed.shop()
        val cash = db.seed.paymentType("Cash", isCash = true)
        val card = db.seed.paymentType("Card", isCash = false)
        val tws = db.seed.tableSession("SMK1")
        val now = currentTimeStamp()

        db.fiscal.terminal(
            deviceId = "unknown",
            clientId = "TERM-TEST",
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

        // (a) A normal sale then its storno — exercises the negated datapayment line.
        val saleA =
            db.fiscal.bill(
                employeeId = admin.id,
                tableSessionId = session,
                billNumber = "SMK-A",
                billAmount = BigDecimal("30.00"),
                paidAmount = BigDecimal("30.00"),
                tips = BigDecimal.ZERO,
                startTime = now,
                endTime = now,
                zBonId = zBon,
            )
        val reverseA =
            db.fiscal.bill(
                employeeId = admin.id,
                tableSessionId = session,
                billNumber = "SMK-A-REV",
                billAmount = BigDecimal("-30.00"),
                paidAmount = BigDecimal("-30.00"),
                tips = BigDecimal.ZERO,
                deletedBillId = saleA,
                startTime = now,
                endTime = now,
                zBonId = zBon,
            )
        db.fiscal.payment(
            billId = saleA,
            paymentTypeId = card.id,
            amount = BigDecimal("30.00"),
            currency = "EUR",
            paymentStatus = PaymentStatus.REFUNDED,
            paymentTime = now,
            refundedBillId = reverseA,
        )

        val zip =
            runBlocking {
                service.generateExport(
                    DsfinvkExportDto.ExportRequestDto(startDate = "2000-01-01", endDate = "2100-01-01"),
                )
            }

        assertTrue(zip.isNotEmpty(), "export ZIP must not be empty")

        val dataPayment = readZipEntry(zip, "datapayment.csv")
        assertNotNull(dataPayment, "datapayment.csv must be present in the export")
        // The storno reverse bill (SMK-A-REV) must carry a negated card tender line.
        assertTrue(
            dataPayment.lineSequence().any { it.contains("-30,00") },
            "datapayment.csv must contain the negated storno tender (-30,00); got:\n$dataPayment",
        )
    }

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
