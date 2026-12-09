package org.example.project.testutils.seed.invoicing

import org.example.project.core.domain.enums.order.ItemStatus
import org.example.project.core.domain.enums.setup.TseMode
import org.example.project.features.table.domain.repository.TableSessionRepository
import org.example.project.testutils.seed.TestSeed
import org.example.project.utils.formatter.currentTimeStamp
import java.math.BigDecimal
import java.math.RoundingMode

/** What [settledBillForInvoicing] wrote: the bill, its session and table, and its TSE transaction. */
data class SettledBill(
    val billId: Long,
    val sessionId: Long,
    val tableId: Long,
    val tseTransactionId: Long,
)

/**
 * `TestData.createSettledBillForInvoicing` on TestDb (step 5 S4j): a shop, VAT `A`/`B`, category "Speisen" with
 * "Wiener Schnitzel" (23.80) and "Apfelschorle" (4.50), table `INV1` with an open session, and one closed bill
 * `RE-260816-7` over both lines (28.30 at 19 %) with its TSE transaction (serial `TSE-TEST-0001`, TANR 4711, counter
 * 99) and one VAT row. Master data goes through the repositories; the bill, its TSE transaction, the two PAID lines'
 * bill link and the VAT row are rows (a closed, signed bill with chosen values, which no service writes), with the
 * values the entity fixture set and every other column at its table default (the bill's signing state stays PENDING,
 * the TSE row's mode SIMULATION, as the entities left them).
 */
fun TestSeed.settledBillForInvoicing(isTraining: Boolean = false): SettledBill {
    shop()
    val vat = defaultVatRates().first() // A, 0.1900
    val category = category(name = "Speisen")
    val schnitzel = product(category.id, name = "Wiener Schnitzel", productNumber = "INV_PRD001", price = "23.8000")
    val schorle = product(category.id, name = "Apfelschorle", productNumber = "INV_PRD002", price = "4.5000")
    val tws = tableWithSession(tableNumber = "INV1")
    val session = read { repository<TableSessionRepository>().findById(tws.sessionId) } ?: error("no session ${tws.sessionId}")

    val grossOne = BigDecimal("23.8000")
    val grossTwo = BigDecimal("4.5000")
    val total = grossOne.add(grossTwo)
    val net = total.divide(BigDecimal("1.19"), 4, RoundingMode.HALF_UP)

    val tx =
        rows.insert(
            "tse_transaction",
            "tse_serial_number" to "TSE-TEST-0001",
            "transaction_number" to 4711L,
            "process_type" to "Kassenbeleg-V1",
            "signature" to "MEUCIQDtest",
            "signature_counter" to 99L,
            "signature_algorithm" to "ecdsa-plain-SHA256",
            "log_time_format" to "unixTime",
            "start_time" to currentTimeStamp(),
            "end_time" to currentTimeStamp(),
            "tse_timestamp" to 1_755_000_000L,
            "tse_start_timestamp" to 1_754_999_000L,
            "tse_mode" to TseMode.SIMULATION,
        )
    val bill =
        rows.insert(
            "bill",
            "employee_id" to session.employeeId,
            "table_session" to tws.sessionId,
            "bill_amount" to total,
            "paid_amount" to total,
            "tips" to BigDecimal.ZERO,
            "start_time" to session.startTime,
            "end_time" to currentTimeStamp(),
            "bill_number" to "RE-260816-7",
            "is_training" to isTraining,
            "tse_transaction_id" to tx,
        )
    listOf(schnitzel to grossOne, schorle to grossTwo).forEach { (item, gross) ->
        val line = orderItem(tws.sessionId, item.id, gross.toPlainString(), vat, ItemStatus.PAID)
        rows.update("t_order_item", mapOf("bill_id" to bill), mapOf("id" to line))
    }
    rows.insert(
        "bill_vat_detail",
        "bill_id" to bill,
        "vat_id" to vat,
        "net_amount" to net,
        "vat_amount" to total.subtract(net),
        "total_amount" to total,
    )
    return SettledBill(bill, tws.sessionId, tws.tableId, tx)
}
