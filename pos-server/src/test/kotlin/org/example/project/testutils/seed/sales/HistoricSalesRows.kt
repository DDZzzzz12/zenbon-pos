package org.example.project.testutils.seed.sales

import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.enums.order.OrderStatus
import org.example.project.core.domain.enums.setup.TseMode
import org.example.project.core.domain.enums.tse.TseSigningStatus
import org.example.project.testutils.seed.TestSeed
import java.util.UUID

// Sales rows with chosen times, totals and states (step 5 S4e), written through the row builder (decision D4: no
// repository takes a chosen timestamp or a historic shape). Column names are the fresh-install schema's. Each returns
// the generated id.

/** A `t_order` row as an entity seed wrote it: chosen number, time, total and status, no till (terminal) unless given. */
fun TestSeed.historicOrder(
    sessionId: Long,
    employeeId: UUID,
    orderNumber: String,
    orderTime: LocalDateTime,
    orderTotal: String,
    status: OrderStatus = OrderStatus.CONFIRMED,
    tseTransactionId: Long? = null,
    signingStatus: TseSigningStatus = TseSigningStatus.PENDING,
    training: Boolean = false,
    terminalId: Long? = null,
): Long =
    rows.insert(
        "t_order",
        "order_number" to orderNumber,
        "employee_id" to employeeId,
        "table_session_id" to sessionId,
        "order_status" to status,
        "order_time" to orderTime,
        "order_total" to java.math.BigDecimal(orderTotal),
        "tse_transaction_id" to tseTransactionId,
        "tse_signing_status" to signingStatus,
        "is_training" to training,
        "terminal_id" to terminalId,
    )

/** The columns of a `bill` row an entity seed set; the rest take their defaults (EMPLOYEE tip recipient, PENDING). */
data class BillRow(
    val employeeId: UUID,
    val sessionId: Long,
    val billNumber: String,
    val billAmount: String,
    val paidAmount: String,
    val startTime: LocalDateTime,
    val endTime: LocalDateTime,
    val tips: String = "0",
    val promotionAmount: String = "0",
    val discountAmount: String = "0",
    val training: Boolean = false,
    val tipRecipient: String? = null,
    val signingStatus: TseSigningStatus? = null,
    val tseTransactionId: Long? = null,
    val deletedBillId: Long? = null,
    val rebooksBillId: Long? = null,
    val stornoReason: String? = null,
    val deletingReason: String? = null,
    val zBonId: Long? = null,
    val terminalId: Long? = null,
    val clearsSalesInvoiceId: Long? = null,
)

/** A `bill` row with chosen number, amounts and times — a historic or out-of-band bill no service writes as such. */
fun TestSeed.historicBill(row: BillRow): Long {
    val values =
        mutableListOf<Pair<String, Any?>>(
            "employee_id" to row.employeeId,
            "table_session" to row.sessionId,
            "bill_number" to row.billNumber,
            "bill_amount" to java.math.BigDecimal(row.billAmount),
            "paid_amount" to java.math.BigDecimal(row.paidAmount),
            "tips" to java.math.BigDecimal(row.tips),
            "promotion_amount" to java.math.BigDecimal(row.promotionAmount),
            "discount_amount" to java.math.BigDecimal(row.discountAmount),
            "start_time" to row.startTime,
            "end_time" to row.endTime,
            "is_training" to row.training,
            "tse_transaction_id" to row.tseTransactionId,
            "deleted_bill_id" to row.deletedBillId,
            "rebooks_bill_id" to row.rebooksBillId,
            "storno_reason" to row.stornoReason,
            "deleting_reason" to row.deletingReason,
            "zbon_id" to row.zBonId,
            "terminal_id" to row.terminalId,
            "clears_sales_invoice_id" to row.clearsSalesInvoiceId,
        )
    row.tipRecipient?.let { values += "tip_recipient" to it }
    row.signingStatus?.let { values += "tse_signing_status" to it }
    return rows.insert("bill", *values.toTypedArray())
}

/** A COMPLETED `payment` row of bill [billId], at [time], in [currency]. */
fun TestSeed.historicPayment(
    billId: Long,
    paymentTypeId: Long,
    amount: String,
    time: LocalDateTime,
    currency: String = "EUR",
    status: String = "COMPLETED",
    refundedBillId: Long? = null,
    createsReceivable: Boolean = false,
): Long =
    rows.insert(
        "payment",
        "bill_id" to billId,
        "payment_type_id" to paymentTypeId,
        "amount" to java.math.BigDecimal(amount),
        "payment_status" to status,
        "payment_time" to time,
        "currency" to currency,
        "refunded_bill_id" to refundedBillId,
        "creates_receivable" to createsReceivable,
    )

/** An ISSUED-or-other `sales_invoice` row of shop [shopId] for bill [billId], stamped now (as the table's client default). */
fun TestSeed.historicSalesInvoice(
    shopId: Long,
    revenueOrigin: String,
    status: String,
    buyerName: String,
    issueDate: LocalDateTime,
    serviceDate: LocalDateTime,
    billId: Long?,
): Long =
    rows.insert(
        "sales_invoice",
        "shop_id" to shopId,
        "revenue_origin" to revenueOrigin,
        "status" to status,
        "buyer_name" to buyerName,
        "issue_date" to issueDate,
        "service_date" to serviceDate,
        "bill_id" to billId,
        "created_at" to
            org.example.project.utils.formatter
                .currentTimeStamp(),
    )

/** A `cancellation` row with a chosen time and signing state. */
fun TestSeed.historicCancellation(
    orderItemId: Long,
    reason: String?,
    employeeId: UUID,
    createdAt: LocalDateTime,
    signingStatus: TseSigningStatus = TseSigningStatus.SIGNED,
    training: Boolean = false,
    batchId: String? = null,
    tseTransactionId: Long? = null,
): Long =
    rows.insert(
        "cancellation",
        "order_item_id" to orderItemId,
        "reason" to reason,
        "user_mapping_id" to employeeId,
        "created_at" to createdAt,
        "tse_signing_status" to signingStatus,
        "is_training" to training,
        "batch_id" to batchId,
        "tse_transaction_id" to tseTransactionId,
    )

/**
 * An `item_transfer` row with a chosen time: a list row ([itemIds], the jsonb shape) or a legacy single-item row
 * ([itemId]), exactly one of the two. The `*_table_id` columns hold table SESSION ids (the Exposed column names).
 */
fun TestSeed.historicItemTransfer(
    employeeId: UUID,
    fromSessionId: Long,
    toSessionId: Long,
    transferTime: LocalDateTime,
    reason: String?,
    itemIds: List<Long>? = null,
    itemId: Long? = null,
): Long {
    require((itemIds == null) != (itemId == null)) { "exactly one of itemIds and itemId" }
    return rows.insert(
        "item_transfer",
        "employee_id" to employeeId,
        "from_table_id" to fromSessionId,
        "to_table_id" to toSessionId,
        "order_item_id" to itemId,
        "order_item_ids" to itemIds?.joinToString(",", "[", "]"),
        "transfer_time" to transferTime,
        "reason" to reason,
    )
}

/** Every column of a `tse_transaction` row an entity seed set; the rest take their defaults (state FINISHED). */
data class TseTransactionRow(
    val serial: String?,
    val number: Long?,
    val processType: String?,
    val mode: TseMode,
    val processDataHash: String? = null,
    val signature: String? = null,
    val signatureCounter: Long? = null,
    val signatureAlgorithm: String? = null,
    val logTimeFormat: String? = null,
    val publicKey: String? = null,
    val certificate: String? = null,
    val clientId: String? = null,
    val startTime: LocalDateTime? = null,
    val endTime: LocalDateTime? = null,
    val tseTimestamp: Long? = null,
    val tseStartTimestamp: Long? = null,
    val referenceId: String? = null,
    val entityType: String? = null,
    val serialHex: String? = null,
)

/**
 * A `tse_transaction` row written column for column as the H2 entity seed wrote it (the raw serial, no hex
 * normalisation): a fiscal fixture, so through the row builder rather than `TseTransactionRepository.insert`.
 */
fun TestSeed.tseTransactionRow(row: TseTransactionRow): Long =
    rows.insert(
        "tse_transaction",
        "tse_serial_number" to row.serial,
        "transaction_number" to row.number,
        "process_type" to row.processType,
        "process_data_hash" to row.processDataHash,
        "signature" to row.signature,
        "start_time" to row.startTime,
        "end_time" to row.endTime,
        "client_id" to row.clientId,
        "tse_mode" to row.mode,
        "reference_id" to row.referenceId,
        "entity_type" to row.entityType,
        "tse_timestamp" to row.tseTimestamp,
        "tse_start_timestamp" to row.tseStartTimestamp,
        "signature_counter" to row.signatureCounter,
        "signature_algorithm" to row.signatureAlgorithm,
        "log_time_format" to row.logTimeFormat,
        "public_key" to row.publicKey,
        "certificate" to row.certificate,
        "tse_serial_hex" to row.serialHex,
    )
