package org.example.project.features.dsfinvk

import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.enums.bill.TipRecipient
import org.example.project.core.domain.enums.salesinvoice.RevenueOrigin
import org.example.project.core.domain.enums.salesinvoice.SalesInvoiceStatus
import org.example.project.features.employee.domain.models.EmployeeRecord
import org.example.project.features.setup.domain.models.ShopInfoRecord
import org.example.project.testutils.seed.FiscalTestDb
import org.example.project.testutils.seed.dsfinvkExportService
import org.example.project.testutils.seed.tableSession
import org.example.project.utils.formatter.currentTimeStamp
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import kotlin.test.assertEquals

/**
 * The pre-export "N bills are missing VAT breakdown details" warning counts only Belege that must
 * carry `bill_vat_detail` rows (`BillVatRowExpectation`): a sale stays checked.
 */
@Tag("testdb")
@DisplayName("DSFinV-K validate — which bills must carry a VAT breakdown")
class DsfinvkValidateVatBreakdownTest {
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

    /** What every seeded Beleg of one test shares: one closed day, one session, one 19 % rate. */
    private inner class Day(
        val admin: EmployeeRecord,
        val shop: ShopInfoRecord,
        val zBon: Long,
        val session: Long,
        val vat19: String,
    ) {
        private var nextNumber = 7000

        /** A closing of 1 January 2001, outside [LATER_START]'s range: a Storno in range reverses a bill of it. */
        val earlier: Long by lazy {
            db.fiscal.zBonFullDay(shop.shopId, admin.id, nummer = 0L).also { closing ->
                db.fiscal.updateZBon(
                    closing,
                    "start_time" to LocalDateTime(2001, 1, 1, 0, 0, 0),
                    "end_time" to LocalDateTime(2001, 1, 1, 23, 59, 59),
                    "created_at" to LocalDateTime(2001, 1, 1, 23, 59, 59),
                )
            }
        }

        fun bill(
            amount: String,
            tips: String = "0.00",
            recipient: TipRecipient = TipRecipient.EMPLOYEE,
            clearsSalesInvoiceId: Long? = null,
            deletedBillId: Long? = null,
            zBonId: Long? = null,
        ): Long {
            val now = currentTimeStamp()
            val day = this
            return db.fiscal.bill(
                employeeId = day.admin.id,
                tableSessionId = day.session,
                billNumber = (day.nextNumber++).toString(),
                billAmount = BigDecimal(amount),
                paidAmount = BigDecimal(amount) + BigDecimal(tips),
                tips = BigDecimal(tips),
                tipRecipient = recipient,
                startTime = now,
                endTime = now,
                zBonId = zBonId ?: day.zBon,
                clearsSalesInvoiceId = clearsSalesInvoiceId,
                deletedBillId = deletedBillId,
            )
        }

        fun vatRow(
            bill: Long,
            gross: String,
            net: String,
        ) {
            val day = this
            db.fiscal.billVatDetail(
                billId = bill,
                vatId = day.vat19,
                totalAmount = BigDecimal(gross),
                netAmount = BigDecimal(net),
                vatAmount = BigDecimal(gross) - BigDecimal(net),
            )
        }
    }

    private fun seed(block: Day.() -> Unit) =
        run {
            val admin = db.seed.admin()
            val shop = db.seed.shop()
            val zBon = db.fiscal.zBonFullDay(shop.shopId, admin.id, nummer = 1L)
            val tws = db.seed.tableSession("VAT1")
            val session = tws.sessionId
            val vat19 = db.seed.defaultVatRates().first()
            Day(admin, shop, zBon, session, vat19).block()
        }

    private fun vatWarnings(start: String = "2000-01-01"): List<String> =
        runBlocking { service.validateExportData(start, "2100-01-01") }
            .warnings
            .filter { it.contains("missing VAT breakdown") }

    /** The precondition of the earlier-closing cases: the range from [LATER_START] holds today's closing only. */
    private fun assertOnlyTodaysClosingInRange() {
        assertEquals(1, runBlocking { service.getExportStatistics(LATER_START, "2100-01-01") }.totalZBons)
    }

    @Test
    fun `a sales bill without VAT rows still warns`() {
        seed {
            bill("12.00")
        }

        assertEquals(listOf("1 bills are missing VAT breakdown details"), vatWarnings())
    }

    @Test
    fun `a storno of a Forderungsausgleich carries no VAT rows and is not warned about`() {
        seed {
            val sale = bill("23.00")
            vatRow(sale, gross = "23.00", net = "19.33")
            val invoice =
                db.fiscal.salesInvoice(
                    shopId = this@seed.shop.shopId,
                    revenueOrigin = RevenueOrigin.POS_RECEIVABLE,
                    status = SalesInvoiceStatus.ISSUED,
                    buyerName = "Catering Nord GmbH",
                    issueDate = currentTimeStamp(),
                    serviceDate = currentTimeStamp(),
                    billId = sale,
                )
            val clearing = bill("23.00", clearsSalesInvoiceId = invoice)
            bill("-23.00", deletedBillId = clearing)
        }

        assertEquals(emptyList(), vatWarnings())
    }

    @Test
    fun `a storno of a sale must carry the sale's negated VAT rows`() {
        seed {
            val sale = bill("23.00")
            vatRow(sale, gross = "23.00", net = "19.33")
            val reverse = bill("-23.00", deletedBillId = sale)
            vatRow(reverse, gross = "-23.00", net = "-19.33")
            val sale2 = bill("10.00")
            vatRow(sale2, gross = "10.00", net = "8.40")
            bill("-10.00", deletedBillId = sale2) // rows missing: must be reported
        }

        assertEquals(listOf("1 bills are missing VAT breakdown details"), vatWarnings())
    }

    @Test
    fun `a storno whose Forderungsausgleich lies in an earlier closing outside the range is not warned about`() {
        seed {
            val clearing =
                bill("23.00", clearsSalesInvoiceId = clearingInvoice(), zBonId = earlier)
            bill("-23.00", deletedBillId = clearing)
        }
        assertOnlyTodaysClosingInRange()

        assertEquals(emptyList(), vatWarnings(LATER_START))
    }

    @Test
    fun `a storno without VAT rows whose sale lies in an earlier closing outside the range warns`() {
        seed {
            val sale = bill("10.00", zBonId = earlier)
            vatRow(sale, gross = "10.00", net = "8.40")
            bill("-10.00", deletedBillId = sale)
        }
        assertOnlyTodaysClosingInRange()

        assertEquals(listOf("1 bills are missing VAT breakdown details"), vatWarnings(LATER_START))
    }

    @Test
    fun `a two-hop storno chain is followed to the clearing in the earlier closing`() {
        seed {
            val clearing =
                bill("23.00", clearsSalesInvoiceId = clearingInvoice(), zBonId = earlier)
            val reverse =
                bill("-23.00", deletedBillId = clearing, zBonId = earlier)
            bill("23.00", deletedBillId = reverse) // reverses the reversal: still a clearing's chain, no rows due
            val sale = bill("10.00", zBonId = earlier)
            vatRow(sale, gross = "10.00", net = "8.40")
            val saleReverse =
                bill("-10.00", deletedBillId = sale, zBonId = earlier)
            vatRow(saleReverse, gross = "-10.00", net = "-8.40")
            bill("10.00", deletedBillId = saleReverse) // a sale's chain: rows due, none written
        }
        assertOnlyTodaysClosingInRange()

        assertEquals(listOf("1 bills are missing VAT breakdown details"), vatWarnings(LATER_START))
    }

    /** An issued POS-receivable invoice a till clearing settles (no sale behind it is needed for the check). */
    private fun Day.clearingInvoice() =
        db.fiscal.salesInvoice(
            shopId = this@clearingInvoice.shop.shopId,
            revenueOrigin = RevenueOrigin.POS_RECEIVABLE,
            status = SalesInvoiceStatus.ISSUED,
            buyerName = "Catering Nord GmbH",
            issueDate = currentTimeStamp(),
            serviceDate = currentTimeStamp(),
        )

    private companion object {
        /** A range start after [Day.earlier]'s closing, before today's. */
        const val LATER_START = "2002-01-01"
    }
}
