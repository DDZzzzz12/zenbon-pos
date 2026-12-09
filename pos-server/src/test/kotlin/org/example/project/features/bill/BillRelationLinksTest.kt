package org.example.project.features.bill

import kotlinx.datetime.LocalDate
import kotlinx.datetime.atTime
import org.example.project.core.domain.dto.bill.BillDto
import org.example.project.core.domain.dto.payment.PaymentDto
import org.example.project.core.domain.dto.statistics.StatisticsDto
import org.example.project.core.domain.enums.bill.BillKind
import org.example.project.core.domain.enums.bill.TipRecipient
import org.example.project.features.bill.data.repository.BillRepositoryImpl
import org.example.project.features.bill.data.service.BillNumberTracker
import org.example.project.features.bill.mapper.BillRelationLoader
import org.example.project.features.order.data.repository.OrderItemRepositoryImpl
import org.example.project.features.statistics.domain.repository.StatisticsRepository
import org.example.project.testutils.countingEngine
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.long
import org.example.project.testutils.seed.sales.BillRow
import org.example.project.testutils.seed.sales.SeededRebookFixture
import org.example.project.testutils.seed.sales.billInvoiceLink
import org.example.project.testutils.seed.sales.billResponse
import org.example.project.testutils.seed.sales.historicBill
import org.example.project.testutils.seed.sales.historicPayment
import org.example.project.testutils.seed.sales.historicSalesInvoice
import org.example.project.testutils.seed.sales.zBon
import org.example.project.testutils.seed.testDbApp
import org.example.project.testutils.seed.uuid
import org.example.project.utils.formatter.currentTimeStamp
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.koin.core.context.GlobalContext
import java.math.BigDecimal
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The visible links between related bills (BillDto.BillRelationsDto), read from the foreign keys
 * that already exist: a Storno names what it reverses, the original names its Storno, a receivable
 * clearing names the bill whose invoice it settles.
 *
 * Chains are seeded exactly as BillServiceImpl writes them: a Storno points `deletedBill` at the
 * original, the original's payment is refunded onto it, and the original gets a `deletingReason`.
 * On TestDb (step 5 S4e): the historic chains are written by the row builder (chosen numbers and times).
 */
@Tag("testdb")
@DisplayName("Bill relations — Stornos and originals link to each other")
class BillRelationLinksTest {
    private val start = LocalDate(2026, 9, 1).atTime(0, 0, 0)
    private val end = LocalDate(2026, 9, 30).atTime(23, 59, 59)
    private val at = LocalDate(2026, 9, 27).atTime(12, 0, 0)

    private lateinit var db: TestDbScope
    private lateinit var cashier: UUID
    private var sessionId = 0L
    private var shopId = 0L
    private var bar = 0L
    private var ec = 0L

    private fun bill(
        number: String,
        amount: String,
        configure: (BillRow) -> BillRow = { it },
    ): Long = db.seed.historicBill(configure(BillRow(cashier, sessionId, number, amount, amount, at, at)))

    private fun pay(
        bill: Long,
        type: Long,
        amount: String,
    ): Long = db.seed.historicPayment(bill, type, amount, at)

    private fun TestDbScope.seedBase() {
        this@BillRelationLinksTest.db = this
        shopId = seed.shop().shopId
        bar = seed.paymentType("BAR", isCash = true).id
        ec = seed.paymentType("EC-KARTE", isCash = false).id
        cashier = seed.cashier(employeeNumber = "REL", username = "rel").id
        sessionId = seed.tableWithSession("REL").sessionId
    }

    /**
     * RE-0: cash → Storno (RE-S). RE-1: a standing cash sale. RE-9: a plain cash sale, invoiced and
     * cleared at the counter by RE-K.
     */
    private fun TestDbScope.seedFamilies() {
        seedBase()
        val re0 = bill("RE-0", "10.60")
        val re0Cash = pay(re0, bar, "10.60")
        seed.rows.update("bill", mapOf("deleting_reason" to "RE-S : Falsch gebucht"), mapOf("id" to re0))
        val storno = bill("RE-S", "-10.60") { it.copy(deletedBillId = re0) }
        seed.rows.update("payment", mapOf("refunded_bill_id" to storno, "payment_status" to "REFUNDED"), mapOf("id" to re0Cash))

        val re1 = bill("RE-1", "10.60")
        pay(re1, bar, "10.60")

        val re9 = bill("RE-9", "23.00")
        pay(re9, bar, "23.00")
        val invoice = seed.historicSalesInvoice(shopId, "POS_RECEIVABLE", "ISSUED", "Catering Nord GmbH", at, at, re9)
        val clearing = bill("RE-K", "23.00") { it.copy(clearsSalesInvoiceId = invoice) }
        pay(clearing, ec, "23.00")
    }

    private fun idOf(number: String): Long = db.sql.long("SELECT id FROM bill WHERE bill_number = ?", number)

    private fun link(number: String) = BillDto.BillLinkDto(idOf(number), number)

    private fun relationsOf(ids: List<Long>): Map<Long, BillDto.BillRelationsDto> =
        db.seed.read { db.seed.repository<BillRelationLoader>().load(ids, db.seed.billInvoiceLink()) }

    private fun List<PaymentDto.PaymentSummary>.render(): List<String> = map { "${it.paymentTypeDE} ${BigDecimal(it.amount).toPlainString()}" }

    @Test
    fun `each bill in a family names the bills it is linked to`() =
        testDbApp(setupData = { it.seedFamilies() }) { _, _ ->
            val numbers = listOf("RE-0", "RE-S", "RE-1", "RE-9", "RE-K")
            val relations = relationsOf(numbers.map(::idOf))

            fun of(number: String) = relations.getValue(idOf(number))

            // The cancelled original: the Storno that reversed it.
            with(of("RE-0")) {
                assertEquals(BillKind.SALE, kind)
                assertTrue(isCancelled, "RE-0 was storno'd")
                assertEquals(link("RE-S"), reversedBy)
                assertNull(reversesBill)
            }
            with(of("RE-S")) {
                assertEquals(BillKind.STORNO, kind)
                assertEquals(link("RE-0"), reversesBill)
                // The Storno carries a deleting reason too, but it is not itself "cancelled".
                assertFalse(isCancelled, "a Storno bill is never flagged cancelled")
            }
            assertEquals(BillDto.BillRelationsDto(), of("RE-1"), "a standing sale carries no links")
            // A receivable clearing names the bill whose invoice it settles.
            with(of("RE-K")) {
                assertEquals(BillKind.RECEIVABLE_CLEARING, kind)
                assertEquals(link("RE-9"), clearsBill)
            }
            assertEquals(BillDto.BillRelationsDto(), of("RE-9"), "a plain sale carries no links")
        }

    @Test
    fun `the single-bill detail carries the same relations`() =
        testDbApp(setupData = { it.seedFamilies() }) { _, _ ->
            val original = db.seed.billResponse(idOf("RE-0"))
            assertTrue(original.relations.isCancelled)
            assertEquals(link("RE-S"), original.relations.reversedBy)

            val storno = db.seed.billResponse(idOf("RE-S"))
            assertEquals(BillKind.STORNO, storno.relations.kind)
            assertEquals(link("RE-0"), storno.relations.reversesBill)
        }

    @Test
    fun `the list shows each bill's own tender`() =
        testDbApp(setupData = { it.seedFamilies() }) { _, _ ->
            val page =
                db.seed.read {
                    // The app's binding: StatisticsRepositoryImpl needs BillSummaries, a service reposModuleOn lacks.
                    GlobalContext
                        .get()
                        .get<StatisticsRepository>()
                        .getPaginatedBills(start, end, null, 0, 50, StatisticsDto.StatisticsSortOption.RECENT, false, null)
                }
            val rows = page.bills.associateBy { it.billNumber }

            assertEquals(listOf("BAR 10.60"), rows.getValue("RE-1").paymentType.render())
            // A cancelled original shows its tender, the one its Storno refunded.
            assertEquals(listOf("BAR 10.60"), rows.getValue("RE-0").paymentType.render())
            assertTrue(rows.getValue("RE-0").relations.isCancelled)
            assertEquals(listOf("BAR 10.60"), rows.getValue("RE-S").paymentType.render())
            assertEquals(link("RE-0"), rows.getValue("RE-S").relations.reversesBill)
            // An untouched sale keeps its own payment.
            assertEquals(listOf("BAR 23.00"), rows.getValue("RE-9").paymentType.render())
        }

    /**
     * On H2 the invoice link ran on Exposed (counted by `QueryCounter`) and the loader on the bridge's driver (counted
     * by a counting engine). On TestDb both run on the engine, so one counting engine over the loader's repositories
     * and the invoice link's sees every query of the load.
     */
    @Test
    fun `relations load in a fixed number of queries, whatever the page size`() =
        testDbApp(setupData = { it.seedFamilies() }) { _, _ ->
            val familyIds = listOf("RE-0", "RE-S", "RE-1", "RE-9", "RE-K").map(::idOf)
            val queries = AtomicInteger()
            val engine = countingEngine(db.engine, queries)
            val bills = BillRepositoryImpl(engine)
            val loader = BillRelationLoader(bills, OrderItemRepositoryImpl(engine, ::currentTimeStamp))
            val invoices =
                org.example.project.features.salesinvoice.data.service.SalesInvoiceBillInvoiceLink(
                    org.example.project.features.salesinvoice.data.repository
                        .SalesInvoiceRecordRepositoryImpl(engine, ::currentTimeStamp, db.seed.repository()),
                    org.example.project.features.salesinvoice.domain.service
                        .BillNumberLookup { ids -> bills.numbersOf(ids) },
                )

            fun queriesFor(ids: List<Long>): Int =
                db.seed.read {
                    queries.set(0)
                    loader.load(ids, invoices)
                    queries.get()
                }
            // Warm up once: the first load in a fresh JVM can run one-off metadata queries, which
            // would land in whichever count runs first and make the comparison depend on test order.
            queriesFor(familyIds)
            val smallCount = queriesFor(familyIds.take(2))
            val fullCount = queriesFor(familyIds)
            // own links + parent numbers + reversals + rebookings + cleared invoices + the items' re-bill sources (one
            // grouped query) + the invoice link's bill-number lookup — never one per bill. On H2 the bound was 6: the
            // link ran on the bridge's raw JDBC, which neither the counting engine nor QueryCounter saw (step 5 S4e).
            assertTrue(fullCount in 1..7, "relation load for ${familyIds.size} bills took $fullCount queries")
            assertTrue(smallCount <= fullCount, "the count does not grow with the batch")
        }

    /** RE-4: a plain standing sale later replaced by RE-5, a Zahlartwechsel Neubuchung. */
    private fun TestDbScope.seedRebookChain() {
        seedBase()
        val re4 = bill("RE-4", "12.00")
        pay(re4, bar, "12.00")
        val re5 = bill("RE-5", "12.00") { it.copy(rebooksBillId = re4) }
        pay(re5, ec, "12.00")
    }

    @Test
    fun `a Neubuchung names the bill it replaces and the original names its Neubuchung`() =
        testDbApp(setupData = { it.seedRebookChain() }) { _, _ ->
            val relations = relationsOf(listOf(idOf("RE-4"), idOf("RE-5")))

            with(relations.getValue(idOf("RE-4"))) {
                assertEquals(BillKind.SALE, kind)
                assertEquals(link("RE-5"), rebookedBy)
                assertNull(rebooksBill)
            }
            with(relations.getValue(idOf("RE-5"))) {
                assertEquals(BillKind.REBOOKING, kind)
                assertEquals(link("RE-4"), rebooksBill)
                assertNull(rebookedBy)
            }
        }

    @Test
    fun `a rebook through the service links original, Storno and Neubuchung`() =
        testDbApp { _, scope ->
            db = scope
            val fixture = SeededRebookFixture(scope.seed, "rel-rebook-device")
            try {
                val sale = fixture.closeSale(TipRecipient.EMPLOYEE)
                val rebooked =
                    fixture.rebook(
                        sale,
                        BillDto.RebookRequestDto(payments = listOf(PaymentDto.PaymentRequest(amount = "23.00", paymentTypeId = sale.cashTypeId))),
                    )

                val stornoId = db.sql.long("SELECT id FROM bill WHERE deleted_bill_id = ?", sale.billId)
                val originalLink = BillDto.BillLinkDto(sale.billId, db.sql.string("SELECT bill_number FROM bill WHERE id = ?", sale.billId)!!)
                val stornoLink = BillDto.BillLinkDto(stornoId, db.sql.string("SELECT bill_number FROM bill WHERE id = ?", stornoId)!!)
                val newLink = BillDto.BillLinkDto(rebooked.billId, rebooked.billNumber)

                with(db.seed.billResponse(sale.billId).relations) {
                    assertTrue(isCancelled, "the original is cancelled")
                    assertEquals(stornoLink, reversedBy)
                    assertEquals(newLink, rebookedBy)
                }
                assertEquals(
                    originalLink,
                    db.seed
                        .billResponse(stornoId)
                        .relations.reversesBill,
                )
                val neubuchung = db.seed.billResponse(rebooked.billId)
                assertEquals(BillKind.REBOOKING, neubuchung.relations.kind)
                assertEquals(originalLink, neubuchung.relations.rebooksBill)
                assertTrue(neubuchung.isRebookable, "a Neubuchung can be rebooked again")
            } finally {
                BillNumberTracker.clearAll()
            }
        }

    /** Closes bill [billId]'s day: a zero Z-Bon (start = end = now) of the first shop by the bill's employee, stamped on the bill. */
    private fun closeBusinessDay(billId: Long) {
        val now = currentTimeStamp()
        val employee =
            db.sql
                .rows("SELECT employee_id FROM bill WHERE id = ?", billId)
                .single()
                .uuid("employee_id")
        val zBon = db.seed.zBon(db.sql.long("SELECT min(shop_id) FROM shop_info"), employee, start = now, end = now, nummer = 1L)
        db.seed.rows.update("bill", mapOf("zbon_id" to zBon), mapOf("id" to billId))
    }

    @Test
    fun `isRebookable is true for a plain standing sale, false for a Storno and false once the day is closed`() =
        testDbApp(setupData = { it.seedFamilies() }) { _, _ ->
            val plainSale = db.seed.billResponse(idOf("RE-1"))
            assertTrue(plainSale.isRebookable, "a plain standing sale is rebookable")

            val storno = db.seed.billResponse(idOf("RE-S"))
            assertFalse(storno.isRebookable, "a Storno bill is not rebookable")

            val closedDayBillId = idOf("RE-1")
            closeBusinessDay(closedDayBillId)
            val onClosedDay = db.seed.billResponse(closedDayBillId)
            assertFalse(onClosedDay.isRebookable, "a bill on a closed day is not rebookable")
        }
}
