package org.example.project.features.statistics

import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.atTime
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.example.project.core.domain.dto.statistics.StatisticsDto
import org.example.project.core.domain.enums.bill.StornoReason
import org.example.project.core.domain.enums.bill.TipRecipient
import org.example.project.core.domain.enums.promotion.DiscountType
import org.example.project.core.domain.enums.promotion.PromotionScope
import org.example.project.core.domain.enums.rTable.TableStatus
import org.example.project.core.domain.enums.salesinvoice.RevenueOrigin
import org.example.project.core.domain.enums.salesinvoice.SalesInvoiceStatus
import org.example.project.features.statistics.data.repository.StatisticsRepositoryImpl
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.platform.TableWithSessionRef
import org.example.project.testutils.seed.platform.linkedEmployeeInfo
import org.example.project.testutils.seed.platform.row
import org.example.project.testutils.seed.platform.statisticsRepository
import org.example.project.testutils.seed.platform.tableWithSessionRef
import org.example.project.testutils.seed.sales.BillRow
import org.example.project.testutils.seed.sales.historicBill
import org.example.project.testutils.seed.sales.historicPayment
import org.example.project.testutils.seed.sales.historicSalesInvoice
import org.example.project.testutils.seed.sales.promotion
import org.example.project.testutils.seed.sales.receivablePaymentType
import org.example.project.testutils.seed.testDbApp
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.util.UUID
import kotlin.test.assertEquals

/**
 * Pins the serialised JSON of the bill summaries the statistics repository builds
 * ([StatisticsRepositoryImpl.getPaginatedBills], `getSessionSummariesForTable`,
 * `getPaginatedEmployeeGroups` with `hrNames` false and true), so moving their construction behind an
 * ecr port cannot change a byte of the wire. The sessions leg (`getPaginatedSessions`) is in
 * [StatisticsSessionSummaryCharacterisationTest].
 *
 * Session A (operator with a personnel record "Kern"): a sale carrying a bill promotion, a
 * voucher-tender sale, and the Storno of the voucher sale. Session B (operator without one): a sale
 * "auf Rechnung" and the receivable-clearing bill that settles its invoice.
 *
 * Written green on the pre-port code; must never be edited by the refactor. On TestDb since step 5
 * S4r: the same day as rows (chosen bills, tenders and an ISSUED invoice no service writes this way)
 * on top of repository master data; the goldens are the H2 run's, unchanged.
 */
@Tag("testdb")
@DisplayName("Statistics bill summaries serialise byte-for-byte as before")
class StatisticsSummaryCharacterisationTest {
    private lateinit var db: TestDbScope

    private val repo by lazy { db.statisticsRepository() }
    private val json = Json
    private val start = LocalDate(2026, 3, 1).atTime(0, 0, 0)
    private val end = LocalDate(2026, 3, 31).atTime(23, 59, 59)

    private var tableIdA: Long = 0L

    @Test
    fun `paginated bills`() =
        testDbApp(setupData = { scope -> seed(scope) }) { _, _ ->
            val actual = db.seed.read { json.encodeToString(repo.getPaginatedBills(start, end, null, 0, 50)) }
            assertEquals(EXPECTED_BILLS, actual)
        }

    @Test
    fun `table session summaries`() =
        testDbApp(setupData = { scope -> seed(scope) }) { _, _ ->
            val actual = db.seed.read { json.encodeToString(repo.getSessionSummariesForTable(tableIdA, start, end)) }
            assertEquals(EXPECTED_TABLE_SESSIONS, actual)
        }

    @Test
    fun `employee groups without hr names`() = employeeGroups(false, EXPECTED_GROUPS_PLAIN)

    @Test
    fun `employee groups with hr names`() = employeeGroups(true, EXPECTED_GROUPS_HR)

    private fun employeeGroups(
        hrNames: Boolean,
        expected: String,
    ) = testDbApp(setupData = { scope -> seed(scope) }) { _, _ ->
        val actual =
            db.seed.read {
                json
                    .encodeToString(
                        repo.getPaginatedEmployeeGroups(
                            start,
                            end,
                            null,
                            0,
                            50,
                            StatisticsDto.StatisticsSortOption.RECENT,
                            false,
                            null,
                            hrNames,
                        ),
                    ).withoutUuids()
            }
        assertEquals(expected, actual)
    }

    /** Employee ids are random UUIDs; everything else in the JSON is deterministic. */
    private fun String.withoutUuids(): String = replace(Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}"), "<uuid>")

    private fun seed(scope: TestDbScope) {
        db = scope
        val seed = scope.seed
        val admin = seed.admin()
        val shop = seed.shop()
        val vat19 = seed.defaultVatRates()[0]
        val cash = seed.paymentType("Bar", isCash = true)
        val voucherTender = seed.paymentType("Gutschein", isCash = false, isVoucher = true)
        val onAccount = seed.receivablePaymentType("Rechnung")
        val card = seed.paymentType("Karte", isCash = false)
        val twsA = seed.tableWithSessionRef("SA")
        val twsB = seed.tableWithSessionRef("SB")
        tableIdA = twsA.table.id

        closed(twsA, T_0900, T_1300)
        closed(twsB, T_0930, T_1330)
        val sessionA = twsA.session
        val sessionB = twsB.session
        val operatorA = sessionA.employeeId
        val operatorB = sessionB.employeeId
        seed.linkedEmployeeInfo(operatorA, "Klara", "Kern", T_0900)

        fun sale(
            employee: UUID,
            sessionId: Long,
            number: String,
            amount: String,
            at: LocalDateTime,
            tenderId: Long,
            createsReceivable: Boolean = false,
            deletingReason: String? = null,
        ): Long {
            val bill =
                seed.historicBill(
                    BillRow(
                        employeeId = employee,
                        sessionId = sessionId,
                        billNumber = number,
                        billAmount = amount,
                        paidAmount = amount,
                        startTime = at,
                        endTime = at,
                        tipRecipient = TipRecipient.OWNER.name,
                        deletingReason = deletingReason,
                    ),
                )
            seed.row(
                "bill_vat_detail",
                "bill_id" to bill,
                "vat_id" to vat19,
                "net_amount" to BigDecimal(amount),
                "vat_amount" to BigDecimal.ZERO,
                "total_amount" to BigDecimal(amount),
            )
            seed.historicPayment(bill, tenderId, amount, at, createsReceivable = createsReceivable)
            return bill
        }

        // Session A: a promoted sale, a voucher-tender sale and its Storno.
        val promoted = sale(operatorA, sessionA.id, "SUM-PROMO", "80.00", T_1000, cash.id)
        val promo =
            seed.promotion(
                name = "Happy Hour",
                discountType = DiscountType.FIXED_AMOUNT,
                discountValue = "20.00",
                scope = PromotionScope.BILL_WIDE,
                createdBy = admin.id,
                validFrom = T_0900,
            )
        seed.row(
            "bill_promotion",
            "bill_id" to promoted,
            "promotion_id" to promo,
            "deducted_amount" to BigDecimal("20.00"),
            "applied_by" to admin.id,
            "applied_at" to T_1000,
        )
        val voucherSale = sale(operatorA, sessionA.id, "SUM-VOUCHER", "40.00", T_1100, voucherTender.id, deletingReason = "Falsch gebucht")
        val storno =
            seed.historicBill(
                BillRow(
                    employeeId = operatorA,
                    sessionId = sessionA.id,
                    billNumber = "SUM-STORNO",
                    billAmount = "-40.00",
                    paidAmount = "-40.00",
                    startTime = T_1200,
                    endTime = T_1200,
                    deletedBillId = voucherSale,
                    deletingReason = "Falsch gebucht",
                    stornoReason = StornoReason.ZAHLARTWECHSEL.name,
                ),
            )
        seed.historicPayment(voucherSale, voucherTender.id, "-40.00", T_1200, refundedBillId = storno)

        // Session B: a sale on account and the clearing bill that settles its invoice.
        val accountBill = sale(operatorB, sessionB.id, "SUM-ACC", "50.00", T_1030, onAccount, createsReceivable = true)
        val invoice =
            seed.historicSalesInvoice(
                shopId = shop.shopId,
                revenueOrigin = RevenueOrigin.POS_RECEIVABLE.name,
                status = SalesInvoiceStatus.ISSUED.name,
                buyerName = "Catering Nord GmbH",
                issueDate = T_1030,
                serviceDate = T_1030,
                billId = accountBill,
            )
        val clearing =
            seed.historicBill(
                BillRow(
                    employeeId = operatorB,
                    sessionId = sessionB.id,
                    billNumber = "SUM-CLR",
                    billAmount = "50.00",
                    paidAmount = "50.00",
                    startTime = T_1300,
                    endTime = T_1300,
                    clearsSalesInvoiceId = invoice,
                ),
            )
        seed.historicPayment(clearing, card.id, "50.00", T_1300)
    }

    /** The session ended and its table free again, as a till leaves it once the last bill is paid. */
    private fun closed(
        tws: TableWithSessionRef,
        startAt: LocalDateTime,
        endAt: LocalDateTime,
    ) {
        tws.session.startTime = startAt
        tws.session.endTime = endAt
        tws.session.completed = true
        tws.table.currentSession = null
        tws.table.tableStatus = TableStatus.FREE
    }

    private companion object {
        val T_0900: LocalDateTime = LocalDateTime.parse("2026-03-10T09:00")
        val T_0930: LocalDateTime = LocalDateTime.parse("2026-03-10T09:30")
        val T_1000: LocalDateTime = LocalDateTime.parse("2026-03-10T10:00")
        val T_1030: LocalDateTime = LocalDateTime.parse("2026-03-10T10:30")
        val T_1100: LocalDateTime = LocalDateTime.parse("2026-03-10T11:00")
        val T_1200: LocalDateTime = LocalDateTime.parse("2026-03-10T12:00")
        val T_1300: LocalDateTime = LocalDateTime.parse("2026-03-10T13:00")
        val T_1330: LocalDateTime = LocalDateTime.parse("2026-03-10T13:30")

        const val EXPECTED_BILLS =
            "{\"bills\":[{\"billId\":5,\"billNumber\":\"SUM-CLR\",\"billAmount\":\"50.00\",\"paidAmount\":\"50.00\",\"paymentType\":[{\"amount\":\"50.00\",\"paymentTypeDE\":\"Karte\"}],\"tips\":\"0.00\",\"endTime\":\"2026-03-10T13:00\",\"employeeNumber\":\"TBL_SB\",\"tableNumber\":\"SB\",\"relations\":{\"kind\":\"RECEIVABLE_CLEARING\",\"clearsBill\":{\"billId\":4,\"billNumber\":\"SUM-ACC\"}}},{\"billId\":3,\"billNumber\":\"SUM-STORNO\",\"billAmount\":\"-40.00\",\"paidAmount\":\"-40.00\",\"paymentType\":[{\"amount\":\"-40.00\",\"paymentTypeDE\":\"Gutschein\"}],\"tips\":\"0.00\",\"endTime\":\"2026-03-10T12:00\",\"employeeNumber\":\"TBL_SA\",\"tableNumber\":\"SA\",\"relations\":{\"kind\":\"STORNO\",\"reversesBill\":{\"billId\":2,\"billNumber\":\"SUM-VOUCHER\"},\"stornoReason\":\"ZAHLARTWECHSEL\"}},{\"billId\":2,\"billNumber\":\"SUM-VOUCHER\",\"billAmount\":\"40.00\",\"paidAmount\":\"40.00\",\"paymentType\":[{\"amount\":\"40.00\",\"paymentTypeDE\":\"Gutschein\"},{\"amount\":\"-40.00\",\"paymentTypeDE\":\"Gutschein\"}],\"tips\":\"0.00\",\"endTime\":\"2026-03-10T11:00\",\"employeeNumber\":\"TBL_SA\",\"tableNumber\":\"SA\",\"relations\":{\"isCancelled\":true,\"reversedBy\":{\"billId\":3,\"billNumber\":\"SUM-STORNO\"}}},{\"billId\":4,\"billNumber\":\"SUM-ACC\",\"billAmount\":\"50.00\",\"paidAmount\":\"50.00\",\"paymentType\":[{\"amount\":\"50.00\",\"paymentTypeDE\":\"Rechnung\"}],\"tips\":\"0.00\",\"endTime\":\"2026-03-10T10:30\",\"employeeNumber\":\"TBL_SB\",\"tableNumber\":\"SB\"},{\"billId\":1,\"billNumber\":\"SUM-PROMO\",\"billAmount\":\"80.00\",\"paidAmount\":\"80.00\",\"paymentType\":[{\"amount\":\"80.00\",\"paymentTypeDE\":\"Bar\"}],\"tips\":\"0.00\",\"endTime\":\"2026-03-10T10:00\",\"employeeNumber\":\"TBL_SA\",\"tableNumber\":\"SA\"}],\"totalAmount\":\"180.00\",\"totalTips\":\"0.00\",\"pagination\":{\"currentPage\":0,\"pageSize\":50,\"totalItems\":5,\"totalPages\":1,\"hasNext\":false,\"hasPrevious\":false}}"
        const val EXPECTED_TABLE_SESSIONS =
            "[{\"sessionId\":1,\"startTime\":\"2026-03-10T09:00\",\"endTime\":\"2026-03-10T13:00\",\"revenue\":\"80.00\",\"tips\":\"0.00\",\"billCount\":3,\"bills\":[{\"billId\":1,\"billNumber\":\"SUM-PROMO\",\"billAmount\":\"80.00\",\"paidAmount\":\"80.00\",\"paymentType\":[{\"amount\":\"80.00\",\"paymentTypeDE\":\"Bar\"}],\"tips\":\"0.00\",\"endTime\":\"2026-03-10T10:00\",\"employeeNumber\":\"TBL_SA\",\"tableNumber\":\"SA\"},{\"billId\":2,\"billNumber\":\"SUM-VOUCHER\",\"billAmount\":\"40.00\",\"paidAmount\":\"40.00\",\"paymentType\":[{\"amount\":\"40.00\",\"paymentTypeDE\":\"Gutschein\"},{\"amount\":\"-40.00\",\"paymentTypeDE\":\"Gutschein\"}],\"tips\":\"0.00\",\"endTime\":\"2026-03-10T11:00\",\"employeeNumber\":\"TBL_SA\",\"tableNumber\":\"SA\",\"relations\":{\"isCancelled\":true,\"reversedBy\":{\"billId\":3,\"billNumber\":\"SUM-STORNO\"}}},{\"billId\":3,\"billNumber\":\"SUM-STORNO\",\"billAmount\":\"-40.00\",\"paidAmount\":\"-40.00\",\"paymentType\":[{\"amount\":\"-40.00\",\"paymentTypeDE\":\"Gutschein\"}],\"tips\":\"0.00\",\"endTime\":\"2026-03-10T12:00\",\"employeeNumber\":\"TBL_SA\",\"tableNumber\":\"SA\",\"relations\":{\"kind\":\"STORNO\",\"reversesBill\":{\"billId\":2,\"billNumber\":\"SUM-VOUCHER\"},\"stornoReason\":\"ZAHLARTWECHSEL\"}}]}]"
        const val EXPECTED_GROUPS_PLAIN =
            "{\"employeeGroups\":[{\"employeeNumber\":\"TBL_SA\",\"employeeName\":\"tbl_SA\",\"totalRevenue\":\"80.00\",\"totalTips\":\"0.00\",\"billCount\":1,\"bills\":[{\"billId\":3,\"billNumber\":\"SUM-STORNO\",\"billAmount\":\"-40.00\",\"paidAmount\":\"-40.00\",\"paymentType\":[{\"amount\":\"-40.00\",\"paymentTypeDE\":\"Gutschein\"}],\"tips\":\"0.00\",\"endTime\":\"2026-03-10T12:00\",\"employeeNumber\":\"TBL_SA\",\"tableNumber\":\"SA\",\"relations\":{\"kind\":\"STORNO\",\"reversesBill\":{\"billId\":2,\"billNumber\":\"SUM-VOUCHER\"},\"stornoReason\":\"ZAHLARTWECHSEL\"}},{\"billId\":2,\"billNumber\":\"SUM-VOUCHER\",\"billAmount\":\"40.00\",\"paidAmount\":\"40.00\",\"paymentType\":[{\"amount\":\"40.00\",\"paymentTypeDE\":\"Gutschein\"},{\"amount\":\"-40.00\",\"paymentTypeDE\":\"Gutschein\"}],\"tips\":\"0.00\",\"endTime\":\"2026-03-10T11:00\",\"employeeNumber\":\"TBL_SA\",\"tableNumber\":\"SA\",\"relations\":{\"isCancelled\":true,\"reversedBy\":{\"billId\":3,\"billNumber\":\"SUM-STORNO\"}}},{\"billId\":1,\"billNumber\":\"SUM-PROMO\",\"billAmount\":\"80.00\",\"paidAmount\":\"80.00\",\"paymentType\":[{\"amount\":\"80.00\",\"paymentTypeDE\":\"Bar\"}],\"tips\":\"0.00\",\"endTime\":\"2026-03-10T10:00\",\"employeeNumber\":\"TBL_SA\",\"tableNumber\":\"SA\"}],\"displayName\":\"tbl_SA\"},{\"employeeNumber\":\"TBL_SB\",\"employeeName\":\"tbl_SB\",\"totalRevenue\":\"50.00\",\"totalTips\":\"0.00\",\"billCount\":1,\"bills\":[{\"billId\":5,\"billNumber\":\"SUM-CLR\",\"billAmount\":\"50.00\",\"paidAmount\":\"50.00\",\"paymentType\":[{\"amount\":\"50.00\",\"paymentTypeDE\":\"Karte\"}],\"tips\":\"0.00\",\"endTime\":\"2026-03-10T13:00\",\"employeeNumber\":\"TBL_SB\",\"tableNumber\":\"SB\",\"relations\":{\"kind\":\"RECEIVABLE_CLEARING\",\"clearsBill\":{\"billId\":4,\"billNumber\":\"SUM-ACC\"}}},{\"billId\":4,\"billNumber\":\"SUM-ACC\",\"billAmount\":\"50.00\",\"paidAmount\":\"50.00\",\"paymentType\":[{\"amount\":\"50.00\",\"paymentTypeDE\":\"Rechnung\"}],\"tips\":\"0.00\",\"endTime\":\"2026-03-10T10:30\",\"employeeNumber\":\"TBL_SB\",\"tableNumber\":\"SB\"}],\"displayName\":\"tbl_SB\"}],\"pagination\":{\"currentPage\":0,\"pageSize\":50,\"totalItems\":2,\"totalPages\":1,\"hasNext\":false,\"hasPrevious\":false}}"
        const val EXPECTED_GROUPS_HR =
            "{\"employeeGroups\":[{\"employeeNumber\":\"TBL_SA\",\"employeeName\":\"tbl_SA\",\"totalRevenue\":\"80.00\",\"totalTips\":\"0.00\",\"billCount\":1,\"bills\":[{\"billId\":3,\"billNumber\":\"SUM-STORNO\",\"billAmount\":\"-40.00\",\"paidAmount\":\"-40.00\",\"paymentType\":[{\"amount\":\"-40.00\",\"paymentTypeDE\":\"Gutschein\"}],\"tips\":\"0.00\",\"endTime\":\"2026-03-10T12:00\",\"employeeNumber\":\"TBL_SA\",\"tableNumber\":\"SA\",\"relations\":{\"kind\":\"STORNO\",\"reversesBill\":{\"billId\":2,\"billNumber\":\"SUM-VOUCHER\"},\"stornoReason\":\"ZAHLARTWECHSEL\"}},{\"billId\":2,\"billNumber\":\"SUM-VOUCHER\",\"billAmount\":\"40.00\",\"paidAmount\":\"40.00\",\"paymentType\":[{\"amount\":\"40.00\",\"paymentTypeDE\":\"Gutschein\"},{\"amount\":\"-40.00\",\"paymentTypeDE\":\"Gutschein\"}],\"tips\":\"0.00\",\"endTime\":\"2026-03-10T11:00\",\"employeeNumber\":\"TBL_SA\",\"tableNumber\":\"SA\",\"relations\":{\"isCancelled\":true,\"reversedBy\":{\"billId\":3,\"billNumber\":\"SUM-STORNO\"}}},{\"billId\":1,\"billNumber\":\"SUM-PROMO\",\"billAmount\":\"80.00\",\"paidAmount\":\"80.00\",\"paymentType\":[{\"amount\":\"80.00\",\"paymentTypeDE\":\"Bar\"}],\"tips\":\"0.00\",\"endTime\":\"2026-03-10T10:00\",\"employeeNumber\":\"TBL_SA\",\"tableNumber\":\"SA\"}],\"displayName\":\"Klara Kern\"},{\"employeeNumber\":\"TBL_SB\",\"employeeName\":\"tbl_SB\",\"totalRevenue\":\"50.00\",\"totalTips\":\"0.00\",\"billCount\":1,\"bills\":[{\"billId\":5,\"billNumber\":\"SUM-CLR\",\"billAmount\":\"50.00\",\"paidAmount\":\"50.00\",\"paymentType\":[{\"amount\":\"50.00\",\"paymentTypeDE\":\"Karte\"}],\"tips\":\"0.00\",\"endTime\":\"2026-03-10T13:00\",\"employeeNumber\":\"TBL_SB\",\"tableNumber\":\"SB\",\"relations\":{\"kind\":\"RECEIVABLE_CLEARING\",\"clearsBill\":{\"billId\":4,\"billNumber\":\"SUM-ACC\"}}},{\"billId\":4,\"billNumber\":\"SUM-ACC\",\"billAmount\":\"50.00\",\"paidAmount\":\"50.00\",\"paymentType\":[{\"amount\":\"50.00\",\"paymentTypeDE\":\"Rechnung\"}],\"tips\":\"0.00\",\"endTime\":\"2026-03-10T10:30\",\"employeeNumber\":\"TBL_SB\",\"tableNumber\":\"SB\"}],\"displayName\":\"tbl_SB\"}],\"pagination\":{\"currentPage\":0,\"pageSize\":50,\"totalItems\":2,\"totalPages\":1,\"hasNext\":false,\"hasPrevious\":false}}"
    }
}
