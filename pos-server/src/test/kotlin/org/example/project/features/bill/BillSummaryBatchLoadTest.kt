package org.example.project.features.bill

import kotlinx.datetime.LocalDate
import kotlinx.datetime.atTime
import org.example.project.features.bill.data.repository.BillPromotionRepositoryImpl
import org.example.project.features.bill.data.repository.BillRepositoryImpl
import org.example.project.features.bill.data.repository.BillVatDetailRepositoryImpl
import org.example.project.features.bill.data.service.MapperBillSummaries
import org.example.project.features.bill.mapper.BillRelationLoader
import org.example.project.features.bill.mapper.BillViews
import org.example.project.features.employee.data.repository.EmployeeRepositoryImpl
import org.example.project.features.order.data.repository.OrderItemRepositoryImpl
import org.example.project.features.order.data.repository.OrderRepositoryImpl
import org.example.project.features.order.domain.repository.OrderItemRepository
import org.example.project.features.payment.data.repository.PaymentRepositoryImpl
import org.example.project.features.salesinvoice.data.repository.SalesInvoiceRecordRepositoryImpl
import org.example.project.features.salesinvoice.data.service.SalesInvoiceBillInvoiceLink
import org.example.project.features.salesinvoice.domain.service.BillNumberLookup
import org.example.project.features.table.data.repository.RTableRepositoryImpl
import org.example.project.features.table.data.repository.TableSessionRepositoryImpl
import org.example.project.features.voucher.data.repository.VoucherRedeemRepositoryImpl
import org.example.project.features.voucher.data.repository.VoucherRepositoryImpl
import org.example.project.testutils.countingEngine
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.sales.BillRow
import org.example.project.testutils.seed.sales.historicBill
import org.example.project.testutils.seed.sales.historicPayment
import org.example.project.testutils.seed.sales.orderLine
import org.example.project.testutils.seed.testDbApp
import org.example.project.utils.formatter.currentTimeStamp
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals

/**
 * The backoffice statistics summarise bills ([MapperBillSummaries.summariesOfIds], and through it every session
 * summary). Those rows come from batched reads over records, a fixed number of queries whatever the number of bills:
 * no record query per bill (counted on the engine's driver). The batched rows equal the rows of each bill loaded alone.
 *
 * On TestDb (step 5 S4e): the H2 version summarised Exposed entities (`summariesOf(List<Bill>)`, the entity overload)
 * and compared with `Bill.toBillView()`; both are Exposed artefacts. It now drives the id path the statistics use, and
 * one counting engine sees every query, the accounting invoice link's included (on H2 those ran on Exposed and were
 * counted by `QueryCounter`).
 */
@Tag("testdb")
@DisplayName("Bill summaries load in a fixed number of queries, whatever the number of bills")
class BillSummaryBatchLoadTest {
    private val at = LocalDate(2026, 11, 9).atTime(12, 0, 0)

    @Test
    fun `summaries of many bills cost what summaries of two cost, and equal each bill's own rows`() =
        testDbApp(setupData = { it.seedBills() }) { _, db ->
            val queries = AtomicInteger()
            val summaries = db.summariesCounting(queries)
            db.seed.read {
                val bills = db.sql.longs("SELECT id FROM bill ORDER BY id")
                check(bills.size == BILLS)
                // Warm up: a fresh JVM can run one-off metadata queries on the first read.
                summaries.summariesOfIds(bills)

                val twoBills = bills.take(2)
                queries.set(0)
                summaries.summariesOfIds(twoBills)
                val small = queries.getAndSet(0)
                summaries.summariesOfIds(bills)
                val all = queries.get()

                assertEquals(small, all, "no record query per bill")

                assertEquals(
                    bills.map { summaries.summariesOfIds(listOf(it)).single() },
                    summaries.summariesOfIds(bills),
                    "the batched rows equal each bill's own, in the given order",
                )
                assertEquals(bills.reversed(), summaries.summariesOfIds(bills.reversed()).map { it.billId })
            }
        }

    /** [MapperBillSummaries] over repositories on the engine, wrapped so its driver counts the queries it runs into [count]. */
    private fun TestDbScope.summariesCounting(count: AtomicInteger): MapperBillSummaries {
        val engine = countingEngine(engine, count)
        val bills = BillRepositoryImpl(engine)
        val orderItems = OrderItemRepositoryImpl(engine, ::currentTimeStamp)
        val orders = OrderRepositoryImpl(engine, ::currentTimeStamp)
        val sessions = TableSessionRepositoryImpl(engine)
        val employees = EmployeeRepositoryImpl(engine)
        val views =
            BillViews(
                bills = bills,
                vatDetails = BillVatDetailRepositoryImpl(engine),
                payments = PaymentRepositoryImpl(engine),
                billPromotions = BillPromotionRepositoryImpl(engine),
                orderItems = orderItems,
                orders = orders,
                sessions = sessions,
                tables = RTableRepositoryImpl(engine, ::currentTimeStamp),
                employees = employees,
                redeems = VoucherRedeemRepositoryImpl(engine),
                vouchers = VoucherRepositoryImpl(engine),
            )
        val invoices =
            SalesInvoiceBillInvoiceLink(
                SalesInvoiceRecordRepositoryImpl(engine, ::currentTimeStamp, seed.repository()),
                BillNumberLookup { ids -> bills.numbersOf(ids) },
            )
        return MapperBillSummaries(invoices, BillRelationLoader(bills, orderItems), views, bills, sessions, employees, orders, orderItems)
    }

    /** [BILLS] bills on one session, each with two PAID lines and a cash payment. */
    private fun TestDbScope.seedBills() {
        val cashier = seed.cashier(employeeNumber = "SBL", username = "sbl")
        val session = seed.tableWithSession("SBL")
        val cash = seed.paymentType("BAR SBL", isCash = true)
        val vat = seed.defaultVatRates().first()
        val product = seed.product(seed.category("SBL Cat").id, "SBL Product", "SBL_P", "5.0000")
        repeat(BILLS) { i ->
            val bill = seed.historicBill(BillRow(cashier.id, session.sessionId, "SBL-$i", "10.00", "10.00", at, at))
            val lines = List(2) { seed.orderLine(session.sessionId, product.id, vat, "5.00") }
            seed.write { seed.repository<OrderItemRepository>().markPaid(lines, bill) }
            seed.historicPayment(bill, cash.id, "10.00", at)
        }
    }

    private companion object {
        const val BILLS = 8
    }
}
