package org.example.project.testutils.seed

import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.enums.bill.PaymentStatus
import org.example.project.core.domain.enums.bill.TipRecipient
import org.example.project.core.domain.enums.order.ItemStatus
import org.example.project.core.domain.enums.order.OrderStatus
import org.example.project.core.domain.enums.setup.TseMode
import org.example.project.core.domain.enums.tse.TseSigningStatus
import org.example.project.utils.formatter.currentTimeStamp
import java.math.BigDecimal
import java.util.UUID

/**
 * The hand-shaped fiscal rows of the DSFinV-K, Z-Bon and Kassenbuch tests (step 5, S4b decision R1): closings, bills,
 * orders, lines, cancellations, payments, VAT rows, TSE transactions, terminals and the rest as a test builds them to
 * observe what the export makes of a state no production path writes in one call (a closing without Stammdaten
 * snapshot, a bill stamped into a closing and signed at insert, a TSE row with a chosen number and signature, a
 * terminal with a chosen client id). Written with [TestRowWriter], one row per call, each returning the generated id.
 *
 * One function per table; the parameters are the old DAO entity's property names, with ids for references. A required
 * parameter is a NOT NULL column without a database default; an optional one left null is not written, so the column
 * gets the baseline's default (the old entity's default, value for value) or NULL. Setup rows (shop, employees, VAT,
 * catalogue, tables, sessions, tenders, settings, Kassenbuch entries) belong in [TestSeed], not here.
 */
class FiscalRows(
    private val rows: TestRowWriter,
) {
    /** A closing (`zbon`); the totals not given are 0, the Stammdaten snapshot columns stay NULL. */
    fun zBon(
        shopId: Long,
        employeeId: UUID,
        startTime: LocalDateTime,
        endTime: LocalDateTime,
        createdAt: LocalDateTime,
        zbonNummer: Long? = null,
        cancelledAmount: BigDecimal = BigDecimal.ZERO,
        totalPosRevenue: BigDecimal = BigDecimal.ZERO,
        openingBalance: BigDecimal = BigDecimal.ZERO,
        expenses: BigDecimal = BigDecimal.ZERO,
        cashRevenue: BigDecimal = BigDecimal.ZERO,
        closingBalance: BigDecimal = BigDecimal.ZERO,
        totalDiscounts: BigDecimal? = null,
        totalPromotions: BigDecimal? = null,
        totalReceivableCleared: BigDecimal? = null,
        adminTip: BigDecimal? = null,
        trainingRevenue: BigDecimal? = null,
        trainingBillCount: Int? = null,
        refundAmount: BigDecimal? = null,
        stornoBillCount: Int? = null,
        rebookStornoCount: Int? = null,
        rebookStornoAmount: BigDecimal? = null,
    ): Long =
        insert(
            "zbon",
            "shop_info_id" to shopId,
            "employee_id" to employeeId,
            "start_time" to startTime,
            "end_time" to endTime,
            "created_at" to createdAt,
            "cancelled_amount" to cancelledAmount,
            "total_pos_revenue" to totalPosRevenue,
            "opening_balance" to openingBalance,
            "expenses" to expenses,
            "cash_revenue" to cashRevenue,
            "closing_balance" to closingBalance,
            "zbon_nummer" to zbonNummer,
            "total_discounts" to totalDiscounts,
            "total_promotions" to totalPromotions,
            "total_receivable_cleared" to totalReceivableCleared,
            "admin_tip_revenue" to adminTip,
            "training_revenue" to trainingRevenue,
            "training_bill_count" to trainingBillCount,
            "refund_amount" to refundAmount,
            "storno_bill_count" to stornoBillCount,
            "rebook_storno_count" to rebookStornoCount,
            "rebook_storno_amount" to rebookStornoAmount,
        )

    /**
     * `TestData.createZBonFullDay`: a closing of shop [shopId] by [employeeId] over today 00:00:00–23:59:59 (shop clock),
     * created now, number [nummer], every total 0.
     */
    fun zBonFullDay(
        shopId: Long,
        employeeId: UUID,
        nummer: Long = 1L,
    ): Long {
        val now = currentTimeStamp()
        return zBon(
            shopId = shopId,
            employeeId = employeeId,
            startTime = LocalDateTime(now.year, now.month, now.day, 0, 0, 0),
            endTime = LocalDateTime(now.year, now.month, now.day, 23, 59, 59),
            createdAt = now,
            zbonNummer = nummer,
            totalDiscounts = BigDecimal.ZERO,
            adminTip = BigDecimal.ZERO,
            trainingRevenue = BigDecimal.ZERO,
            trainingBillCount = 0,
            refundAmount = BigDecimal.ZERO,
            stornoBillCount = 0,
        )
    }

    /** `TestData.createZBon`: a closing over [start]..[end], created at [end], number [nummer], every total 0. */
    fun zBonOver(
        shopId: Long,
        employeeId: UUID,
        start: LocalDateTime,
        end: LocalDateTime,
        nummer: Long,
    ): Long =
        zBon(
            shopId = shopId,
            employeeId = employeeId,
            startTime = start,
            endTime = end,
            createdAt = end,
            zbonNummer = nummer,
            totalDiscounts = BigDecimal.ZERO,
            adminTip = BigDecimal.ZERO,
            trainingRevenue = BigDecimal.ZERO,
            trainingBillCount = 0,
            refundAmount = BigDecimal.ZERO,
            stornoBillCount = 0,
        )

    /** Sets [values] (column to value) on closing [zBonId]. */
    fun updateZBon(
        zBonId: Long,
        vararg values: Pair<String, Any?>,
    ) = update("zbon", "zbon_id", zBonId, values)

    /** A VAT group of a closing (`tax_group`). */
    fun vatGroup(
        zBonId: Long,
        vatId: String,
        netAmount: BigDecimal,
        vatAmount: BigDecimal,
        grossAmount: BigDecimal,
    ): Long =
        insert(
            "tax_group",
            "zbon_id" to zBonId,
            "vat_id" to vatId,
            "net_amount" to netAmount,
            "tax_amount" to vatAmount,
            "gross_amount" to grossAmount,
        )

    /** A tender total of a closing (`zbon_payment_summary`; the old entity's `paymentType`, the column `payment_type_name`). */
    fun zBonPaymentSummary(
        zBonId: Long,
        paymentTypeId: Long,
        currency: String,
        amount: BigDecimal,
    ): Long =
        insert(
            "zbon_payment_summary",
            "zbon_id" to zBonId,
            "payment_type_name" to paymentTypeId,
            "currency" to currency,
            "amount" to amount,
        )

    fun bill(
        employeeId: UUID,
        tableSessionId: Long,
        billNumber: String,
        billAmount: BigDecimal,
        paidAmount: BigDecimal,
        startTime: LocalDateTime,
        endTime: LocalDateTime,
        tipRecipient: TipRecipient? = null,
        discountAmount: BigDecimal? = null,
        promotionAmount: BigDecimal? = null,
        tips: BigDecimal? = null,
        zBonId: Long? = null,
        deletingReason: String? = null,
        deletedBillId: Long? = null,
        stornoReason: Enum<*>? = null,
        rebooksBillId: Long? = null,
        tseTransactionId: Long? = null,
        tseSigningStatus: TseSigningStatus? = null,
        isTraining: Boolean? = null,
        terminalId: Long? = null,
        clearsSalesInvoiceId: Long? = null,
    ): Long =
        insert(
            "bill",
            "employee_id" to employeeId,
            "table_session" to tableSessionId,
            "bill_number" to billNumber,
            "bill_amount" to billAmount,
            "paid_amount" to paidAmount,
            "start_time" to startTime,
            "end_time" to endTime,
            "tip_recipient" to tipRecipient,
            "discount_amount" to discountAmount,
            "promotion_amount" to promotionAmount,
            "tips" to tips,
            "zbon_id" to zBonId,
            "deleting_reason" to deletingReason,
            "deleted_bill_id" to deletedBillId,
            "storno_reason" to stornoReason,
            "rebooks_bill_id" to rebooksBillId,
            "tse_transaction_id" to tseTransactionId,
            "tse_signing_status" to tseSigningStatus,
            "is_training" to isTraining,
            "terminal_id" to terminalId,
            "clears_sales_invoice_id" to clearsSalesInvoiceId,
        )

    /** Sets [values] (column to value) on bill [billId]. */
    fun updateBill(
        billId: Long,
        vararg values: Pair<String, Any?>,
    ) = update("bill", "id", billId, values)

    fun billVatDetail(
        billId: Long,
        vatId: String,
        vatAmount: BigDecimal,
        netAmount: BigDecimal,
        totalAmount: BigDecimal,
    ): Long =
        insert(
            "bill_vat_detail",
            "bill_id" to billId,
            "vat_id" to vatId,
            "vat_amount" to vatAmount,
            "net_amount" to netAmount,
            "total_amount" to totalAmount,
        )

    fun payment(
        billId: Long,
        paymentTypeId: Long,
        amount: BigDecimal,
        paymentStatus: PaymentStatus,
        paymentTime: LocalDateTime,
        currency: String,
        createsReceivable: Boolean? = null,
        refundedBillId: Long? = null,
        refundTime: LocalDateTime? = null,
        transactionId: String? = null,
    ): Long =
        insert(
            "payment",
            "bill_id" to billId,
            "payment_type_id" to paymentTypeId,
            "amount" to amount,
            "payment_status" to paymentStatus,
            "payment_time" to paymentTime,
            "currency" to currency,
            "creates_receivable" to createsReceivable,
            "refunded_bill_id" to refundedBillId,
            "refund_time" to refundTime,
            "transaction_id" to transactionId,
        )

    /** Sets [values] (column to value) on payment [paymentId]. */
    fun updatePayment(
        paymentId: Long,
        vararg values: Pair<String, Any?>,
    ) = update("payment", "id", paymentId, values)

    /** An order (`t_order`). */
    fun order(
        orderNumber: String,
        employeeId: UUID,
        tableSessionId: Long,
        orderStatus: OrderStatus,
        orderTime: LocalDateTime,
        orderTotal: BigDecimal,
        tseTransactionId: Long? = null,
        zBonId: Long? = null,
        tseSigningStatus: TseSigningStatus? = null,
        isTraining: Boolean? = null,
        terminalId: Long? = null,
    ): Long =
        insert(
            "t_order",
            "order_number" to orderNumber,
            "employee_id" to employeeId,
            "table_session_id" to tableSessionId,
            "order_status" to orderStatus,
            "order_time" to orderTime,
            "order_total" to orderTotal,
            "tse_transaction_id" to tseTransactionId,
            "zbon_id" to zBonId,
            "tse_signing_status" to tseSigningStatus,
            "is_training" to isTraining,
            "terminal_id" to terminalId,
        )

    /** Sets [values] (column to value) on order [orderId]. */
    fun updateOrder(
        orderId: Long,
        vararg values: Pair<String, Any?>,
    ) = update("t_order", "id", orderId, values)

    /** An order line (`t_order_item`); `timestamp` takes the database's default. */
    fun orderItem(
        sessionId: Long,
        productId: Long,
        unitPrice: BigDecimal,
        itemStatus: ItemStatus,
        vatId: String,
        takeAway: Boolean = false,
        orderId: Long? = null,
        billId: Long? = null,
        finalPrice: BigDecimal? = null,
        discount: BigDecimal? = null,
        customPrice: Boolean? = null,
        transferred: Boolean? = null,
        sideNotes: String? = null,
        duplicatedFromBillId: Long? = null,
    ): Long =
        insert(
            "t_order_item",
            "table_session_id" to sessionId,
            "product_id" to productId,
            "unit_price" to unitPrice,
            "item_status" to itemStatus,
            "vat_id" to vatId,
            "take_away" to takeAway,
            "orders_id" to orderId,
            "bill_id" to billId,
            "final_price" to finalPrice,
            "discount" to discount,
            "custom_price" to customPrice,
            "transferred" to transferred,
            "side_notes" to sideNotes,
            "duplicated_from_bill_id" to duplicatedFromBillId,
        )

    /** Sets [values] (column to value) on order line [orderItemId]. */
    fun updateOrderItem(
        orderItemId: Long,
        vararg values: Pair<String, Any?>,
    ) = update("t_order_item", "id", orderItemId, values)

    /** A chosen line extra (`item_extras`). */
    fun itemExtra(
        orderItemId: Long,
        productExtrasId: Long? = null,
        optionNameSnapshot: String? = null,
        priceDeltaSnapshot: BigDecimal? = null,
        groupNameSnapshot: String? = null,
        quantity: Int? = null,
        groupId: Long? = null,
    ): Long =
        insert(
            "item_extras",
            "order_item_id" to orderItemId,
            "product_extras_id" to productExtrasId,
            "option_name_snapshot" to optionNameSnapshot,
            "price_delta_snapshot" to priceDeltaSnapshot,
            "group_name_snapshot" to groupNameSnapshot,
            "quantity" to quantity,
            "group_id" to groupId,
        )

    /** A cancelled line's cancellation (`cancellation`; the old entity's `employeeId`, the column `user_mapping_id`). */
    fun cancellation(
        orderItemId: Long,
        employeeId: UUID,
        createdAt: LocalDateTime,
        reason: String? = null,
        zBonId: Long? = null,
        tseTransactionId: Long? = null,
        tseSigningStatus: TseSigningStatus? = null,
        isTraining: Boolean? = null,
        batchId: String? = null,
    ): Long =
        insert(
            "cancellation",
            "order_item_id" to orderItemId,
            "user_mapping_id" to employeeId,
            "created_at" to createdAt,
            "reason" to reason,
            "zbon_id" to zBonId,
            "tse_transaction_id" to tseTransactionId,
            "tse_signing_status" to tseSigningStatus,
            "is_training" to isTraining,
            "batch_id" to batchId,
        )

    /** A TSE transaction (`tse_transaction`); `tseMode` and `state` default to SIMULATION and FINISHED. */
    fun tseTransaction(
        tseSerialNumber: String? = null,
        tseSerialHex: String? = null,
        transactionNumber: Long? = null,
        processType: String? = null,
        processDataHash: String? = null,
        logTimeFormat: String? = null,
        signature: String? = null,
        startTime: LocalDateTime? = null,
        endTime: LocalDateTime? = null,
        clientId: String? = null,
        tseMode: TseMode? = null,
        referenceId: String? = null,
        entityType: String? = null,
        exportedFileReference: String? = null,
        tseTimestamp: Long? = null,
        tseStartTimestamp: Long? = null,
        signatureCounter: Long? = null,
        signatureAlgorithm: String? = null,
        publicKey: String? = null,
        certificate: String? = null,
        state: Enum<*>? = null,
        supersededById: Long? = null,
    ): Long =
        insert(
            "tse_transaction",
            "tse_serial_number" to tseSerialNumber,
            "tse_serial_hex" to tseSerialHex,
            "transaction_number" to transactionNumber,
            "process_type" to processType,
            "process_data_hash" to processDataHash,
            "log_time_format" to logTimeFormat,
            "signature" to signature,
            "start_time" to startTime,
            "end_time" to endTime,
            "client_id" to clientId,
            "tse_mode" to tseMode,
            "reference_id" to referenceId,
            "entity_type" to entityType,
            "exported_file_reference" to exportedFileReference,
            "tse_timestamp" to tseTimestamp,
            "tse_start_timestamp" to tseStartTimestamp,
            "signature_counter" to signatureCounter,
            "signature_algorithm" to signatureAlgorithm,
            "public_key" to publicKey,
            "certificate" to certificate,
            "state" to state,
            "superseded_by_id" to supersededById,
        )

    /** Sets [values] (column to value) on TSE transaction [tseTransactionId]. */
    fun updateTseTransaction(
        tseTransactionId: Long,
        vararg values: Pair<String, Any?>,
    ) = update("tse_transaction", "id", tseTransactionId, values)

    /** A till (`terminals`; the old entity's `clientId`, the column `terminal_id`), registered and last seen now by default. */
    fun terminal(
        clientId: String,
        deviceId: String? = null,
        registeredAt: LocalDateTime = currentTimeStamp(),
        lastSeenAt: LocalDateTime = registeredAt,
        name: String? = null,
        terminalBrand: String? = null,
        terminalModel: String? = null,
        terminalSerialNr: String? = null,
        terminalSwBrand: String? = null,
        terminalSwVersion: String? = null,
        isActive: Boolean? = null,
        tseClientRegistered: Boolean? = null,
        role: String? = null,
        clientKind: String? = null,
        fiscal: Boolean? = null,
        location: String? = null,
        shopId: Long? = null,
    ): Long =
        insert(
            "terminals",
            "terminal_id" to clientId,
            "device_id" to deviceId,
            "registered_at" to registeredAt,
            "last_seen_at" to lastSeenAt,
            "name" to name,
            "terminal_brand" to terminalBrand,
            "terminal_model" to terminalModel,
            "terminal_serial_nr" to terminalSerialNr,
            "terminal_sw_brand" to terminalSwBrand,
            "terminal_sw_version" to terminalSwVersion,
            "is_active" to isActive,
            "tse_client_registered" to tseClientRegistered,
            "role" to role,
            "client_kind" to clientKind,
            "fiscal" to fiscal,
            "location" to location,
            "shop_info_id" to shopId,
        )

    fun promotion(
        name: String,
        discountType: Enum<*>,
        discountValue: BigDecimal,
        scope: Enum<*>,
        validFrom: LocalDateTime,
        createdBy: UUID,
        createdAt: LocalDateTime,
        description: String? = null,
        targetProductId: Long? = null,
        isMultiUse: Boolean? = null,
        combinable: Boolean? = null,
        validUntil: LocalDateTime? = null,
        isActive: Boolean? = null,
    ): Long =
        insert(
            "promotion",
            "name" to name,
            "discount_type" to discountType,
            "discount_value" to discountValue,
            "scope" to scope,
            "valid_from" to validFrom,
            "created_by" to createdBy,
            "created_at" to createdAt,
            "description" to description,
            "target_product_id" to targetProductId,
            "is_multi_use" to isMultiUse,
            "combinable" to combinable,
            "valid_until" to validUntil,
            "is_active" to isActive,
        )

    fun billPromotion(
        billId: Long,
        promotionId: Long,
        deductedAmount: BigDecimal,
        appliedBy: UUID,
        appliedAt: LocalDateTime,
        orderItemId: Long? = null,
    ): Long =
        insert(
            "bill_promotion",
            "bill_id" to billId,
            "promotion_id" to promotionId,
            "deducted_amount" to deductedAmount,
            "applied_by" to appliedBy,
            "applied_at" to appliedAt,
            "order_item_id" to orderItemId,
        )

    fun voucher(
        orderItemId: Long,
        voucherNumber: String,
        originalValue: BigDecimal,
        remainingValue: BigDecimal,
        createdAt: LocalDateTime,
        fullyRedeemedAt: LocalDateTime? = null,
        zBonId: Long? = null,
        status: Enum<*>? = null,
        invalidationReason: String? = null,
        invalidatedAt: LocalDateTime? = null,
        invalidationSource: Enum<*>? = null,
    ): Long =
        insert(
            "voucher",
            "order_item_id" to orderItemId,
            "voucher_number" to voucherNumber,
            "original_value" to originalValue,
            "remaining_value" to remainingValue,
            "created_at" to createdAt,
            "fully_redeemed_at" to fullyRedeemedAt,
            "zbon_id" to zBonId,
            "status" to status,
            "invalidation_reason" to invalidationReason,
            "invalidated_at" to invalidatedAt,
            "invalidation_source" to invalidationSource,
        )

    /** A voucher redemption (`voucher_redeem`; the old entity's `redeemedAmount`/`voucherSource` are `redeem_amount`/`voucher_type`). */
    fun voucherRedeem(
        paymentId: Long,
        redeemAmount: BigDecimal,
        redeemedAt: LocalDateTime,
        voucherType: Enum<*>,
        voucherNumber: String,
        voucherId: Long? = null,
        zBonId: Long? = null,
        reversedByBillId: Long? = null,
    ): Long =
        insert(
            "voucher_redeem",
            "payment_id" to paymentId,
            "redeem_amount" to redeemAmount,
            "redeemed_at" to redeemedAt,
            "voucher_type" to voucherType,
            "voucher_number" to voucherNumber,
            "voucher_id" to voucherId,
            "zbon_id" to zBonId,
            "reversed_by_bill_id" to reversedByBillId,
        )

    /**
     * A Kassenbuch header as no writer stores it (stamped into a closing, locked or signed at insert, an aggregate with a
     * chosen status); an entry as the till books it goes through `TestSeed.kassenbuchEntry`. `createdAt` is now unless given.
     */
    fun kassenbuchHeader(
        shopId: Long,
        cashBookId: Long,
        employeeId: UUID,
        entryType: Enum<*>,
        belegNr: String,
        belegDatum: String,
        belegtext: String,
        totalAmount: BigDecimal,
        currentBalance: BigDecimal,
        createdAt: LocalDateTime = currentTimeStamp(),
        waehrung: String? = null,
        bu: String? = null,
        gegenkonto: String? = null,
        kost1: String? = null,
        kost2: String? = null,
        nachricht: String? = null,
        zBonId: Long? = null,
        tseTransactionId: Long? = null,
        tseSigningStatus: TseSigningStatus? = null,
        isLocked: Boolean? = null,
        isZbonAggregate: Boolean? = null,
        linkedDocumentId: Long? = null,
        correctsHeaderId: Long? = null,
        correctionRole: Enum<*>? = null,
    ): Long =
        insert(
            "kassenbuch_header",
            "shop_id" to shopId,
            "cash_book_id" to cashBookId,
            "employee_id" to employeeId,
            "entry_type" to entryType,
            "beleg_nr" to belegNr,
            "beleg_datum" to belegDatum,
            "belegtext" to belegtext,
            "total_amount" to totalAmount,
            "current_balance" to currentBalance,
            "created_at" to createdAt,
            "waehrung" to waehrung,
            "bu" to bu,
            "gegenkonto" to gegenkonto,
            "kost1" to kost1,
            "kost2" to kost2,
            "nachricht" to nachricht,
            "zbon_id" to zBonId,
            "tse_transaction_id" to tseTransactionId,
            "tse_signing_status" to tseSigningStatus,
            "is_locked" to isLocked,
            "is_zbon_aggregate" to isZbonAggregate,
            "linked_document_id" to linkedDocumentId,
            "corrects_header_id" to correctsHeaderId,
            "correction_role" to correctionRole,
        )

    fun kassenbuchLineItem(
        headerId: Long,
        lineNumber: Int,
        vorzBetrag: BigDecimal,
        subBalance: BigDecimal,
        ustSatz: String? = null,
        belegtext: String? = null,
        kostmenge: BigDecimal? = null,
        skonto: BigDecimal? = null,
        kind: Enum<*>? = null,
        paymentTypeId: Long? = null,
    ): Long =
        insert(
            "kassenbuch_line_item",
            "header_id" to headerId,
            "line_number" to lineNumber,
            "vorz_betrag" to vorzBetrag,
            "sub_balance" to subBalance,
            "ust_satz" to ustSatz,
            "belegtext" to belegtext,
            "kostmenge" to kostmenge,
            "skonto" to skonto,
            "kind" to kind,
            "payment_type_id" to paymentTypeId,
        )

    /** An outgoing invoice header (`sales_invoice`, `SalesInvoiceFixtures.invoices`' shape); `createdAt` is now unless given. */
    fun salesInvoice(
        shopId: Long,
        revenueOrigin: Enum<*>,
        buyerName: String,
        issueDate: LocalDateTime,
        serviceDate: LocalDateTime,
        status: Enum<*>? = null,
        billId: Long? = null,
        invoiceNumber: String? = null,
        openAmount: BigDecimal? = null,
        createdAt: LocalDateTime = currentTimeStamp(),
    ): Long =
        insert(
            "sales_invoice",
            "shop_id" to shopId,
            "revenue_origin" to revenueOrigin,
            "buyer_name" to buyerName,
            "issue_date" to issueDate,
            "service_date" to serviceDate,
            "status" to status,
            "bill_id" to billId,
            "invoice_number" to invoiceNumber,
            "open_amount" to openAmount,
            "created_at" to createdAt,
        )

    /** Sets [values] (column to value) on the row of [table] whose [idColumn] is [id], for a table without a helper here. */
    fun update(
        table: String,
        idColumn: String,
        id: Any,
        values: Array<out Pair<String, Any?>>,
    ): Long {
        val changed = rows.update(table, values.toMap(), mapOf(idColumn to id))
        check(changed == 1L) { "$table $idColumn=$id: $changed rows changed" }
        return changed
    }

    /** Inserts the given columns, leaving out every one whose value is null (its default or NULL then applies). */
    private fun insert(
        table: String,
        vararg values: Pair<String, Any?>,
    ): Long = rows.insert(table, *values.filter { it.second != null }.toTypedArray())
}
