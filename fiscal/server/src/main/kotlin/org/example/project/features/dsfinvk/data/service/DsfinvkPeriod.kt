package org.example.project.features.dsfinvk.data.service

import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.dto.tse.TseSigningNoteDto
import org.example.project.core.domain.enums.tse.TseEntityType
import org.example.project.features.bill.domain.models.BillPromotionRecord
import org.example.project.features.bill.domain.models.BillRecord
import org.example.project.features.bill.domain.models.BillVatDetailRecord
import org.example.project.features.customer.domain.models.CustomerRecord
import org.example.project.features.employee.domain.models.EmployeeRecord
import org.example.project.features.kassenbuch.domain.models.CashBookRecord
import org.example.project.features.kassenbuch.domain.models.KassenbuchHeaderRecord
import org.example.project.features.kassenbuch.domain.models.KassenbuchLineItemRecord
import org.example.project.features.order.domain.models.CancellationRecord
import org.example.project.features.order.domain.models.ItemExtraRecord
import org.example.project.features.order.domain.models.OrderItemRecord
import org.example.project.features.order.domain.models.OrderRecord
import org.example.project.features.payment.domain.models.PaymentRecord
import org.example.project.features.payment.domain.models.PaymentTypeRecord
import org.example.project.features.payment.domain.models.VatRecord
import org.example.project.features.product.domain.models.ProductExtrasRecord
import org.example.project.features.product.domain.models.ProductRecord
import org.example.project.features.promotion.domain.models.PromotionRecord
import org.example.project.features.setup.domain.models.ShopInfoRecord
import org.example.project.features.table.domain.models.RTableRecord
import org.example.project.features.table.domain.models.TableSessionRecord
import org.example.project.features.terminal.domain.models.TerminalRecord
import org.example.project.features.tse.domain.models.TseTransactionRecord
import org.example.project.features.voucher.domain.models.VoucherRecord
import org.example.project.features.voucher.domain.models.VoucherRedeemRecord
import org.example.project.features.zBon.domain.models.ZBonRecord
import java.util.UUID

/**
 * Everything one DSFinV-K export reads, as records, loaded once by [DsfinvkPeriodReader] in the caller's transaction.
 *
 * The four Vorgang lists ([bills], [kassenbuchEntries], [orders], [cancellations]) are the export's selections, each in
 * id order; [zBons] is in `zbon_nummer` order, which the boundary attribution depends on. The maps are lookups for what
 * the generators navigate to. Each covers every row any loaded Vorgang refers to, so a lookup of a referenced id never
 * misses: [billsById] holds the exported bills and every Storno, Neubuchung, re-bill and till-clearing original behind
 * them (followed until no new one appears), and [itemsByBill], [paymentsByBill], [vatDetailsByBill] and
 * [promotionsByBill] cover all of those bills. A list value is in id order. Money stays in the records' own types; a
 * generator converts an ecr `Decimal` with `Decimal.toBigDecimal()`.
 */
data class DsfinvkPeriod(
    val shop: ShopInfoRecord,
    /** The shop's stored `KASSEN_MELDUNG_CONFIG`, undecoded; null when none was captured. */
    val kassenConfigJson: String?,
    /** The closings created in the range, by `zbon_nummer` then id. */
    val zBons: List<ZBonRecord>,
    /** The bills of [zBons], by id. */
    val bills: List<BillRecord>,
    /** The Kassenbuch entries attributed to one of [zBons] (linked to it, else covered by its window), by id. */
    val kassenbuchEntries: List<KassenbuchHeaderRecord>,
    /**
     * [kassenbuchEntries] and the original each of them corrects (`corrects_header_id`), which often lies in an earlier
     * closing; the export reads only the original itself (its type, closing and date), never its lines.
     */
    val kassenbuchHeadersById: Map<Long, KassenbuchHeaderRecord>,
    /** The lines of each of [kassenbuchEntries], by line id. */
    val kassenbuchLines: Map<Long, List<KassenbuchLineItemRecord>>,
    /** The orders attributed to one of [zBons] (linked to it, else an unlinked one its window covers), by id. */
    val orders: List<OrderRecord>,
    /** The cancellations of [zBons], by id. */
    val cancellations: List<CancellationRecord>,
    /** [bills] and every original they reach. */
    val billsById: Map<Long, BillRecord>,
    /** [zBons] and every closing a loaded bill, order, cancellation, entry or corrected original names. */
    val zBonsById: Map<Long, ZBonRecord>,
    /** The original bill of each till clearing among [bills] that names one (accounting port). */
    val clearingOriginals: Map<Long, Long>,
    /** The items of each bill of [billsById], keyed by `bill_id`; a bill without items has no key. */
    val itemsByBill: Map<Long, List<OrderItemRecord>>,
    /** The items of each of [orders]; an order without items has no key. */
    val itemsByOrder: Map<Long, List<OrderItemRecord>>,
    /** Every loaded item: those of [itemsByBill] and [itemsByOrder], the cancelled ones and the promoted ones. */
    val itemsById: Map<Long, OrderItemRecord>,
    /** The extras of each item of [itemsById]; an item without extras has no key. */
    val extrasByItem: Map<Long, List<ItemExtraRecord>>,
    /** The single cancellation of each item of [itemsById]; an item with none or several has no key (base's back-reference). */
    val cancellationsByItem: Map<Long, CancellationRecord>,
    /** The voucher an item of [itemsById] sold (the lowest id when several). */
    val vouchersByItem: Map<Long, VoucherRecord>,
    val products: Map<Long, ProductRecord>,
    val productExtras: Map<Int, ProductExtrasRecord>,
    /** Every VAT rate, by id. */
    val vats: Map<String, VatRecord>,
    /** Every payment type, inactive ones included, by id (ascending). */
    val paymentTypes: Map<Long, PaymentTypeRecord>,
    /** The payments of each bill of [billsById]; every bill is a key. */
    val paymentsByBill: Map<Long, List<PaymentRecord>>,
    /** The payments each bill of [billsById] refunded (`refunded_bill_id`); every bill is a key. */
    val refundsByBill: Map<Long, List<PaymentRecord>>,
    val vatDetailsByBill: Map<Long, List<BillVatDetailRecord>>,
    val promotionsByBill: Map<Long, List<BillPromotionRecord>>,
    val promotions: Map<Long, PromotionRecord>,
    /**
     * The redemption behind each payment of [paymentsByBill] and [refundsByBill] that has exactly one; a payment with
     * several has no key, as the export's back-reference (`Payment.voucherRedeem`, a `singleOrNull`) resolves it to none.
     */
    val redemptionsByPayment: Map<Long, VoucherRedeemRecord>,
    /** The redemptions each bill of [billsById] reversed; every bill is a key. */
    val reversedRedemptionsByBill: Map<Long, List<VoucherRedeemRecord>>,
    /** The table session of every loaded bill, order and item. */
    val sessions: Map<Long, TableSessionRecord>,
    val tables: Map<Long, RTableRecord>,
    val customers: Map<UUID, CustomerRecord>,
    /** The earliest `order_time` of each session of [billsById]'s bills, over all of the session's orders. */
    val firstOrderTimeBySession: Map<Long, LocalDateTime>,
    /** [orders] and the order of every item of [itemsById]. */
    val ordersById: Map<Long, OrderRecord>,
    /** Every TSE transaction a loaded Vorgang links, plus the superseded rows and their replacements. */
    val tseTransactions: Map<Long, TseTransactionRecord>,
    /** The terminal of every loaded bill and order. */
    val terminals: Map<Long, TerminalRecord>,
    /** Every employee a loaded bill, order, cancellation or entry names. */
    val employees: Map<UUID, EmployeeRecord>,
    /** The cash book and counterparty book of every entry of [kassenbuchEntries]. */
    val cashBooks: Map<Long, CashBookRecord>,
    /** The SUPERSEDED rows replaced by a transaction an exported Vorgang links, by id. */
    val supersededLinked: List<TseTransactionRecord>,
    /** The SUPERSEDED rows of the exported Vorgänge of each kind, by their reference, by TANR then id. */
    val supersededByReference: Map<TseEntityType, List<TseTransactionRecord>>,
    /** The late-signing notes of the exported Vorgänge of each kind, by reference id. */
    val lateSigningNotes: Map<TseEntityType, Map<String, TseSigningNoteDto>>,
    /**
     * The open TANR of each exported Vorgang of each kind, by reference id: its newest NORMAL-mode STARTED row, a TANR
     * opened on the device and never finished (follow-up 6(b)). An unsigned Vorgang's `transactions_tse.csv` row names it.
     */
    val openStartedByReference: Map<TseEntityType, Map<String, TseTransactionRecord>>,
)
