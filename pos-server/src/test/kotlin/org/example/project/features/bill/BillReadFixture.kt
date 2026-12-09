package org.example.project.features.bill

import io.ktor.client.HttpClient
import kotlinx.datetime.LocalDateTime
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.example.project.core.domain.constants.WellKnownLocationTypes
import org.example.project.core.domain.enums.order.OrderStatus
import org.example.project.core.domain.enums.setup.TseMode
import org.example.project.core.domain.enums.tse.TseSigningStatus
import org.example.project.features.employee.domain.models.EmployeeRecord
import org.example.project.features.setup.domain.repository.ShopInfoRepository
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.long
import org.example.project.testutils.seed.sales.BillRow
import org.example.project.testutils.seed.sales.SeededBillPayloadScenarios
import org.example.project.testutils.seed.sales.TseTransactionRow
import org.example.project.testutils.seed.sales.historicBill
import org.example.project.testutils.seed.sales.historicOrder
import org.example.project.testutils.seed.sales.historicPayment
import org.example.project.testutils.seed.sales.historicSalesInvoice
import org.example.project.testutils.seed.sales.tableWithSessionAt
import org.example.project.testutils.seed.sales.tseTransactionRow
import org.example.project.testutils.seed.uuid
import org.example.project.utils.formatter.currentTimeStamp

/**
 * The bills [BillReadParityTest] and [BillViewParityTest] read, seeded inside [SeededBillPayloadScenarios.app] through
 * the real routes where a route exists: a two-rate sale with two promotions; a voucher-redeeming sale, signed (TSE
 * transaction 4711) and invoiced; an EMPLOYEE-tip sale on a signed order, reversed by a Storno with re-open; a partial
 * bill of one line the Storno handed back (it re-bills the original); a card sale rebooked to cash (Storno and
 * Neubuchung); a training sale; and a receivable clearing on a virtual (VOUCHER) table. Every bill closes at its own
 * time.
 *
 * On TestDb (step 5 S4e): what no route writes (the two fiscal TSE rows, the order with a fixed time, the invoice, the
 * clearing bill and its payment, the sale's TSE link and the lines' order) goes through the row builder, in the same
 * order as the H2 fixture.
 */
class BillReadFixture(
    private val scenarios: SeededBillPayloadScenarios,
) {
    /** The seeded bills by name, and who may read them. */
    class Seed(
        val reader: EmployeeRecord,
        val ids: Map<String, Long>,
        val empSessionId: Long,
        val voucherNumber: String,
    )

    suspend fun seed(
        client: HttpClient,
        db: TestDbScope,
    ): Seed {
        val mixed = scenarios.mixedSale(client)
        scenarios.resetCurrency()
        val voucher = scenarios.voucherSale(client)
        val emp = scenarios.employeeTipSale(client)
        val empSessionId = emp.response["tableSessionId"]!!.jsonPrimitive.long
        db.attachSignedOrder(emp.billId)
        scenarios.storno(client, emp)
        val partial = scenarios.billOpenLine(client, db, emp.closer, empSessionId, "4.50")
        val card = scenarios.cardSale(client)
        val rebooked = scenarios.rebookToCashWithTip(client, card)["billId"]!!.jsonPrimitive.long
        val training = scenarios.trainingSale(client)
        val clearing = db.seedSignatureInvoiceAndClearing(voucher.billId, voucher.closer)
        return Seed(
            reader = mixed.closer,
            ids =
                mapOf(
                    "mixed" to mixed.billId,
                    "voucher" to voucher.billId,
                    "emp" to emp.billId,
                    "empStorno" to db.stornoOf(emp.billId),
                    "partial" to partial.billId,
                    "card" to card.billId,
                    "cardStorno" to db.stornoOf(card.billId),
                    "rebooked" to rebooked,
                    "training" to training.billId,
                    "clearing" to clearing,
                ),
            empSessionId = empSessionId,
            voucherNumber = db.sql.string("SELECT bill_number FROM bill WHERE id = ?", voucher.billId)!!,
        )
    }

    /** Signs the voucher sale (TSE transaction 4711), issues an invoice for it and clears that invoice on a virtual table. */
    private fun TestDbScope.seedSignatureInvoiceAndClearing(
        voucherBillId: Long,
        clerk: EmployeeRecord,
    ): Long {
        val session = seed.tableWithSessionAt("BRP_VOU", WellKnownLocationTypes.VOUCHER)
        val ec = seed.paymentType("EC BRP", isCash = false)
        val fixed = LocalDateTime(2026, 11, 9, 12, 0, 0)
        val signature =
            seed.tseTransactionRow(
                TseTransactionRow(
                    serial = "SN-BRP",
                    number = 4711L,
                    processType = "Kassenbeleg-V1",
                    mode = TseMode.NORMAL,
                    processDataHash = "Beleg^25.00_0.00_0.00_0.00_-10.00^15.00:Bar",
                    signature = "c2ln",
                    signatureCounter = 9L,
                    signatureAlgorithm = "ecdsa-plain-SHA384",
                    publicKey = "cHVi",
                    clientId = "TERM-BRP",
                    startTime = fixed,
                    endTime = fixed,
                    tseStartTimestamp = 1_762_689_600L,
                    tseTimestamp = 1_762_689_601L,
                ),
            )
        seed.rows.update("bill", mapOf("tse_transaction_id" to signature), mapOf("id" to voucherBillId))
        val shopId = seed.read { seed.repository<ShopInfoRepository>().findAll() }.minOf { it.shopId }
        val invoice = seed.historicSalesInvoice(shopId, "POS_RECEIVABLE", "ISSUED", "Catering Nord GmbH", fixed, fixed, voucherBillId)
        val now = currentTimeStamp()
        val clearing =
            seed.historicBill(
                BillRow(
                    employeeId = clerk.id,
                    sessionId = session.sessionId,
                    billNumber = "RE-K-BRP",
                    billAmount = "15.00",
                    paidAmount = "15.00",
                    startTime = now,
                    endTime = now,
                    clearsSalesInvoiceId = invoice,
                ),
            )
        seed.historicPayment(clearing, ec.id, "15.00", now)
        return clearing
    }

    /**
     * Puts [billId]'s lines on one signed order (TSE transaction 4712, fixed log times), so the Storno hands them back
     * for re-billing and the bill carries a first-order start time.
     */
    private fun TestDbScope.attachSignedOrder(billId: Long) {
        val bill = sql.rows("SELECT employee_id, table_session FROM bill WHERE id = ?", billId).single()
        val fixed = LocalDateTime(2026, 11, 9, 11, 30, 0)
        val signature =
            seed.tseTransactionRow(
                TseTransactionRow(
                    serial = "SN-BRP",
                    number = 4712L,
                    processType = "Bestellung-V1",
                    mode = TseMode.NORMAL,
                    processDataHash = "Beleg^order",
                    signature = "c2ln",
                    signatureCounter = 8L,
                    signatureAlgorithm = "ecdsa-plain-SHA384",
                    publicKey = "cHVi",
                    clientId = "TERM-BRP",
                    startTime = fixed,
                    endTime = fixed,
                    tseStartTimestamp = 1_762_687_800L,
                    tseTimestamp = 1_762_687_801L,
                ),
            )
        val order =
            seed.historicOrder(
                sessionId = bill.long("table_session"),
                employeeId = bill.uuid("employee_id"),
                orderNumber = "ORD-BRP-1",
                orderTime = fixed,
                orderTotal = "19.5000",
                status = OrderStatus.CONFIRMED,
                tseTransactionId = signature,
                signingStatus = TseSigningStatus.PENDING,
            )
        seed.rows.update("t_order_item", mapOf("orders_id" to order), mapOf("bill_id" to billId))
    }

    private fun TestDbScope.stornoOf(originalId: Long): Long = sql.long("SELECT id FROM bill WHERE deleted_bill_id = ?", originalId)
}
