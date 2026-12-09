package org.example.project.testutils.seed.documents

import kotlinx.datetime.LocalDateTime
import org.example.project.testutils.seed.TestSeed
import org.example.project.utils.formatter.currentTimeStamp
import java.util.UUID

// Accounting rows as the old custom-export and document fixtures wrote them straight into the table (step 5 S4f):
// a partner, creditor, debtor, incoming or outgoing invoice with a chosen `created_at`, issue date, status and totals
// — values the repositories stamp or refuse (an ISSUED sales invoice with no signing behind it), so they are row
// writes (`TestRowWriter`, decision D4). Every column an Exposed `clientDefault` used to fill is written explicitly,
// with the value that default produced (`normalized_name` "", `created_at` now), so the exported cells are unchanged.

/** The `created_at` most fixtures pinned. */
val FIXTURE_STAMP: LocalDateTime = LocalDateTime.parse("2026-03-01T10:00")

/** A `business_partner` row of [shopId]; its id. */
fun TestSeed.partnerRow(
    shopId: Long,
    name: String,
    city: String? = null,
    vatId: String? = null,
    isActive: Boolean = true,
    createdAt: LocalDateTime = FIXTURE_STAMP,
): Long =
    rows.insert(
        "business_partner",
        "shop_id" to shopId,
        "name" to name,
        "normalized_name" to "",
        "city" to city,
        "vat_id" to vatId,
        "is_active" to isActive,
        "created_at" to createdAt,
    )

/** A creditor role (`supplier` row) on [partnerId], creditor number `70<partnerId>` unless given; its id. */
fun TestSeed.creditorRow(
    partnerId: Long,
    creditorNo: String? = "70$partnerId",
): Long = rows.insert("supplier", "partner_id" to partnerId, "creditor_no" to creditorNo, "created_at" to currentTimeStamp())

/** A debtor role (`debtor` row) on [partnerId] of [shopId], optionally tied to customer [customerId]; its id. */
fun TestSeed.debtorRow(
    shopId: Long,
    partnerId: Long,
    customerId: UUID? = null,
): Long = rows.insert("debtor", "shop_id" to shopId, "partner_id" to partnerId, "customer_id" to customerId, "created_at" to currentTimeStamp())

/** An incoming `invoice` row; money as plain strings; its id. */
fun TestSeed.invoiceRow(
    supplierId: Long?,
    issueDate: LocalDateTime?,
    gross: String?,
    createdAt: LocalDateTime = FIXTURE_STAMP,
    invoiceNumber: String? = null,
    sellerName: String? = null,
    openAmount: String? = null,
    amountDue: String? = null,
): Long =
    rows.insert(
        "invoice",
        "supplier_id" to supplierId,
        "issue_date" to issueDate,
        "tax_inclusive_total" to gross?.toBigDecimal(),
        "invoice_number" to invoiceNumber,
        "seller_name" to sellerName,
        "open_amount" to openAmount?.toBigDecimal(),
        "amount_due" to amountDue?.toBigDecimal(),
        "created_at" to createdAt,
    )

/** The booking row of incoming invoice [invoiceId], paid at [paidAt] (null: unpaid); its id. */
fun TestSeed.invoiceBookingRow(
    invoiceId: Long,
    paidAt: LocalDateTime?,
): Long = rows.insert("invoice_booking", "invoice_id" to invoiceId, "paid_at" to paidAt)

/**
 * A `sales_invoice` row of [shopId] (STANDALONE, issue/service date and `created_at` all [stamp]); [status] and
 * [revenueOrigin] are the enum names; its id.
 */
fun TestSeed.salesInvoiceRow(
    shopId: Long,
    invoiceNumber: String?,
    status: String = "ISSUED",
    debtorId: Long? = null,
    buyerName: String = "Laufkundschaft",
    gross: String? = "119.00",
    openAmount: String? = null,
    amountDue: String? = null,
    revenueOrigin: String = "STANDALONE",
    stamp: LocalDateTime = FIXTURE_STAMP,
    billId: Long? = null,
): Long =
    rows.insert(
        "sales_invoice",
        "shop_id" to shopId,
        "invoice_number" to invoiceNumber,
        "status" to status,
        "revenue_origin" to revenueOrigin,
        "debtor_id" to debtorId,
        "bill_id" to billId,
        "buyer_name" to buyerName,
        "issue_date" to stamp,
        "service_date" to stamp,
        "tax_inclusive_total" to gross?.toBigDecimal(),
        "open_amount" to openAmount?.toBigDecimal(),
        "amount_due" to amountDue?.toBigDecimal(),
        "created_at" to stamp,
    )
