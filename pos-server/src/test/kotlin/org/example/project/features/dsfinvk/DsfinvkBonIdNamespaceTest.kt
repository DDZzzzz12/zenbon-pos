package org.example.project.features.dsfinvk

import kotlinx.coroutines.runBlocking
import org.example.project.core.domain.dto.dsfinvk.DsfinvkExportDto
import org.example.project.core.domain.enums.bill.PaymentStatus
import org.example.project.core.domain.enums.order.ItemStatus
import org.example.project.core.domain.enums.order.OrderStatus
import org.example.project.core.domain.enums.tse.TseSigningStatus
import org.example.project.testutils.seed.FiscalTestDb
import org.example.project.testutils.seed.createProduct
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
 * Regression test for the BON_ID collision defect (audit finding C5).
 *
 * Bills, Orders and Cancellations are three separate `LongIdTable`s, each with its own
 * auto-increment sequence starting at 1. The exporter used to emit each entity's raw PK as
 * `BON_ID` (`bill.id.value.toString()`, `order.id.value.toString()`, …), so Bill#1 (a Beleg),
 * Order#1 (an AVBestellung) and Cancellation#1 (a Storno) all emitted `BON_ID="1"` — colliding
 * in transactions.csv and making every parent/child join (lines, lines_vat, datapayment,
 * transactions_tse, references, …) ambiguous / double-counted. Only Kassenbuch was namespaced
 * (`KB-`).
 *
 * The fix namespaces each source: bills → `B-<id>`, orders → `O-<id>`, cancellations → `C-<id>`
 * (Kassenbuch keeps `KB-<id>`). This test forces the collision (all three ids = 1) and asserts
 * (a) every transactions.csv `BON_ID` is globally unique and (b) a child row (a bill line in
 * lines.csv) still joins to exactly one transactions.csv header.
 */
@Tag("testdb")
@DisplayName("DSFinV-K export — BON_ID namespace")
class DsfinvkBonIdNamespaceTest {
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
    fun `bill, order and cancellation with colliding PKs get globally unique BON_IDs`() {
        var billId = 0L
        var orderId = 0L
        var cancellationId = 0L

        val admin = db.seed.admin()
        val shop = db.seed.firstShopOrNull() ?: db.seed.shop()
        val cash = db.seed.paymentType("Cash", isCash = true)
        val vats = db.seed.defaultVatRates() // [0]=19% Normal
        val vat19 = vats[0]
        val category = db.seed.category("NS Cat")
        val product = db.seed.createProduct(category.id, "Cola", "COLA")
        val tws = db.seed.tableSession("NS1")
        val now = currentTimeStamp()

        db.fiscal.terminal(
            deviceId = "unknown",
            clientId = "TERM-NS-TEST",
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

        // (1) A bill (Beleg) with one line item so lines.csv carries a child row for it.
        val sale =
            db.fiscal.bill(
                employeeId = admin.id,
                tableSessionId = session,
                billNumber = "NS-A",
                billAmount = BigDecimal("12.00"),
                paidAmount = BigDecimal("12.00"),
                tips = BigDecimal.ZERO,
                startTime = now,
                endTime = now,
                zBonId = zBon,
            )
        db.fiscal.billVatDetail(
            billId = sale,
            vatId = vat19,
            netAmount = BigDecimal("10.08"),
            vatAmount = BigDecimal("1.92"),
            totalAmount = BigDecimal("12.00"),
        )
        db.fiscal.orderItem(
            sessionId = session,
            billId = sale,
            productId = product.id,
            unitPrice = BigDecimal("12.00"),
            finalPrice = BigDecimal("12.00"),
            vatId = vat19,
            itemStatus = ItemStatus.PAID,
            takeAway = false,
        )
        db.fiscal.payment(
            billId = sale,
            paymentTypeId = cash.id,
            amount = BigDecimal("12.00"),
            currency = "EUR",
            paymentStatus = PaymentStatus.COMPLETED,
            paymentTime = now,
        )

        // (2) An order (AVBestellung) — picked up by orderTime being in range.
        val order =
            db.fiscal.order(
                orderNumber = "NS-ORD-1",
                employeeId = admin.id,
                tableSessionId = session,
                orderStatus = OrderStatus.CONFIRMED,
                orderTime = now,
                orderTotal = BigDecimal("5.00"),
                tseSigningStatus = TseSigningStatus.PENDING,
                isTraining = false,
            )

        // (3) A cancellation (Storno) — references a standalone order item; kept in this ZBon.
        val cancelledItem =
            db.fiscal.orderItem(
                sessionId = session,
                productId = product.id,
                unitPrice = BigDecimal("3.00"),
                finalPrice = BigDecimal("3.00"),
                vatId = vat19,
                itemStatus = ItemStatus.CANCELLED,
                takeAway = false,
            )
        val cancellation =
            db.fiscal.cancellation(
                orderItemId = cancelledItem,
                reason = "test storno",
                employeeId = admin.id,
                createdAt = now,
                zBonId = zBon,
                tseSigningStatus = TseSigningStatus.PENDING,
                isTraining = false,
            )

        billId = sale
        orderId = order
        cancellationId = cancellation

        // The collision precondition: all three live in separate tables, so each is the first
        // row of its table → id 1. Pre-fix, all three would emit BON_ID="1".
        assertEquals(1L, billId, "bill is the first row of its table")
        assertEquals(1L, orderId, "order is the first row of its table")
        assertEquals(1L, cancellationId, "cancellation is the first row of its table")

        val zip =
            runBlocking {
                service.generateExport(
                    DsfinvkExportDto.ExportRequestDto(startDate = "2000-01-01", endDate = "2100-01-01"),
                )
            }

        val transactionsCsv = readZipEntry(zip, "transactions.csv")
        assertNotNull(transactionsCsv, "transactions.csv must be present in the export ZIP")

        // BON_ID is column index 3 in transactions.csv.
        val bonIds =
            dataRows(transactionsCsv)
                .map { it.split(";")[3].trim('"') }
                .toList()

        assertTrue(bonIds.isNotEmpty(), "transactions.csv must have data rows; got:\n$transactionsCsv")
        assertEquals(
            bonIds.size,
            bonIds.distinct().size,
            "BON_ID must be globally unique across bills/orders/cancellations; got $bonIds",
        )

        // All three namespaced parents must be present and distinct despite colliding raw PKs.
        assertTrue("B-1" in bonIds, "bill header must use B- prefix; got $bonIds")
        assertTrue("O-1" in bonIds, "order header must use O- prefix; got $bonIds")
        assertTrue("C-1" in bonIds, "cancellation header must use C- prefix; got $bonIds")

        // Join integrity: the bill's line row(s) in lines.csv must carry the bill's BON_ID and
        // that BON_ID must match exactly one transactions.csv header row.
        val linesCsv = readZipEntry(zip, "lines.csv")
        assertNotNull(linesCsv, "lines.csv must be present in the export ZIP")
        val lineBonIds = dataRows(linesCsv).map { it.split(";")[3].trim('"') }.toList()
        assertTrue("B-1" in lineBonIds, "bill line must join to the bill header B-1; got $lineBonIds")
        assertEquals(
            1,
            bonIds.count { it == "B-1" },
            "the bill line's BON_ID must resolve to exactly one transactions.csv header",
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
