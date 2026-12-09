package org.example.project.testutils.seed.fiscal

import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.enums.setup.TseMode
import org.example.project.core.domain.enums.tse.TseSigningStatus
import org.example.project.features.tse.data.repository.TseTransactionRepositoryImpl
import org.example.project.features.tse.domain.models.TseTransactionRecord
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.TestSeed
import org.example.project.utils.formatter.currentTimeStamp
import java.util.UUID

// Fiscal fixture rows no repository writes with chosen values (step 5 S4d, decision D4): a TSE transaction with a
// chosen serial and TANR, a bill or order with chosen totals, times and signing state, a closed Z-Bon over a chosen
// window. They replace the `TseTransaction`/`Bill`/`Orders`/`ZBon` entity writes and `TestData.createZBon` of the H2
// tests, column for column with the defaults those writes left; written by [TestSeed.rows].

/** The employee who owns session [sessionId] (`table_session.employee_id`). */
fun TestSeed.sessionOwner(sessionId: Long): UUID =
    read {
        repository<org.example.project.features.table.domain.repository.TableSessionRepository>().findById(sessionId)
    }?.employeeId ?: error("no session $sessionId")

/** A `tse_transaction` row; every column the entity left unset stays at the table default. Returns its id. */
@Suppress("LongParameterList") // one parameter per column a test pins
fun TestSeed.tseTransactionRow(
    serial: String?,
    transactionNumber: Long?,
    tseMode: TseMode = TseMode.NORMAL,
    processType: String? = null,
    startTime: LocalDateTime? = null,
    endTime: LocalDateTime? = null,
    serialHex: String? = null,
    clientId: String? = null,
    signature: String? = null,
    signatureCounter: Long? = null,
    referenceId: String? = null,
    entityType: String? = null,
    processDataHash: String? = null,
    state: String? = null,
    extra: List<Pair<String, Any?>> = emptyList(),
): Long =
    rows.insert(
        "tse_transaction",
        *listOf(
            "tse_serial_number" to serial,
            "transaction_number" to transactionNumber,
            "tse_mode" to tseMode,
            "process_type" to processType,
            "start_time" to startTime,
            "end_time" to endTime,
            "tse_serial_hex" to serialHex,
            "client_id" to clientId,
            "signature" to signature,
            "signature_counter" to signatureCounter,
            "reference_id" to referenceId,
            "entity_type" to entityType,
            "process_data_hash" to processDataHash,
        ).with(listOfNotNull(state?.let { "state" to it }) + extra),
    )

/** A `bill` row with chosen totals, times and signing state (`Bill.new` of the H2 tests). Returns its id. */
@Suppress("LongParameterList") // one parameter per column a test pins
fun TestSeed.billRow(
    employeeId: UUID,
    sessionId: Long,
    billNumber: String,
    billAmount: String,
    paidAmount: String = billAmount,
    tips: String = "0",
    startTime: LocalDateTime,
    endTime: LocalDateTime = startTime,
    status: TseSigningStatus = TseSigningStatus.PENDING,
    tseTransactionId: Long? = null,
    isTraining: Boolean = false,
    terminalId: Long? = null,
    zBonId: Long? = null,
    extra: List<Pair<String, Any?>> = emptyList(),
): Long =
    rows.insert(
        "bill",
        *listOf(
            "employee_id" to employeeId,
            "table_session" to sessionId,
            "bill_number" to billNumber,
            "bill_amount" to billAmount,
            "paid_amount" to paidAmount,
            "tips" to tips,
            "start_time" to startTime,
            "end_time" to endTime,
            "tse_signing_status" to status,
            "tse_transaction_id" to tseTransactionId,
            "is_training" to isTraining,
            "terminal_id" to terminalId,
            "zbon_id" to zBonId,
        ).with(extra),
    )

/** A `payment` row of bill [billId] (`Payment.new`): COMPLETED in EUR unless given. Returns its id. */
fun TestSeed.paymentRow(
    billId: Long,
    paymentTypeId: Long,
    amount: String,
    paymentTime: LocalDateTime,
    status: String = "COMPLETED",
    extra: List<Pair<String, Any?>> = emptyList(),
): Long =
    rows.insert(
        "payment",
        *listOf(
            "bill_id" to billId,
            "payment_type_id" to paymentTypeId,
            "amount" to amount,
            "payment_status" to status,
            "payment_time" to paymentTime,
            "currency" to "EUR",
        ).with(extra),
    )

/** A `t_order` row with a chosen total, time and signing state (`Orders.new`). Returns its id. */
@Suppress("LongParameterList") // one parameter per column a test pins
fun TestSeed.orderRow(
    orderNumber: String,
    employeeId: UUID,
    sessionId: Long,
    orderTime: LocalDateTime,
    orderTotal: String,
    orderStatus: String = "CONFIRMED",
    status: TseSigningStatus = TseSigningStatus.PENDING,
    tseTransactionId: Long? = null,
    extra: List<Pair<String, Any?>> = emptyList(),
): Long =
    rows.insert(
        "t_order",
        *listOf(
            "order_number" to orderNumber,
            "employee_id" to employeeId,
            "table_session_id" to sessionId,
            "order_status" to orderStatus,
            "order_time" to orderTime,
            "order_total" to orderTotal,
            "tse_signing_status" to status,
            "tse_transaction_id" to tseTransactionId,
        ).with(extra),
    )

/**
 * `TestData.createZBon`: a closed, all-zero Z-Bon number [nummer] of shop [shopId] over `[start, end]`, created at
 * [createdAt] (the window's end unless given). Returns its id.
 */
@Suppress("LongParameterList") // one parameter per column a test pins
fun TestSeed.zBonRow(
    shopId: Long,
    employeeId: UUID,
    start: LocalDateTime,
    end: LocalDateTime,
    nummer: Long,
    createdAt: LocalDateTime = end,
    extra: List<Pair<String, Any?>> = emptyList(),
): Long =
    rows.insert(
        "zbon",
        *listOf(
            "shop_info_id" to shopId,
            "employee_id" to employeeId,
            "start_time" to start,
            "end_time" to end,
            "cancelled_amount" to "0",
            "total_discounts" to "0",
            "total_pos_revenue" to "0",
            "admin_tip_revenue" to "0",
            "opening_balance" to "0",
            "expenses" to "0",
            "cash_revenue" to "0",
            "closing_balance" to "0",
            "created_at" to createdAt,
            "training_revenue" to "0",
            "training_bill_count" to 0,
            "refund_amount" to "0",
            "storno_bill_count" to 0,
            "zbon_nummer" to nummer,
        ).with(extra),
    )

/** `TestData.createZBonFullDay`: [zBonRow] over today 00:00:00–23:59:59, created now. */
fun TestSeed.zBonFullDayRow(
    shopId: Long,
    employeeId: UUID,
    nummer: Long = 1L,
): Long {
    val now = currentTimeStamp()
    return zBonRow(
        shopId,
        employeeId,
        LocalDateTime(now.year, now.month, now.day, 0, 0, 0),
        LocalDateTime(now.year, now.month, now.day, 23, 59, 59),
        nummer,
        createdAt = now,
    )
}

/** Every `tse_transaction` row as the fiscal port reads it, by id (the H2 tests' `TseTransaction.all().sortedBy { id }`). */
fun TestDbScope.tseTransactions(): List<TseTransactionRecord> {
    val reader = TseTransactionRepositoryImpl(engine)
    return sql.longs("SELECT id FROM tse_transaction ORDER BY id").map { id -> seed.read { reader.findById(id) }!! }
}

/** The number of rows in [table] (a plain count, for assertions). */
fun TestDbScope.count(table: String): Long = sql.long("SELECT count(*) FROM $table")

/** These columns, then [extra]: a column named in both takes [extra]'s value, at its first position. */
private fun List<Pair<String, Any?>>.with(extra: List<Pair<String, Any?>>): Array<Pair<String, Any?>> = (toMap() + extra.toMap()).toList().toTypedArray()
