package org.example.project.testutils.seed.invoicing

import org.example.project.core.domain.enums.salesinvoice.EInvoiceFormatPreference
import org.example.project.core.domain.enums.salesinvoice.RevenueOrigin
import org.example.project.core.domain.enums.salesinvoice.SalesInvoiceStatus
import org.example.project.testutils.seed.TestSeed
import org.example.project.testutils.seed.firstShop
import org.example.project.utils.formatter.currentTimeStamp
import java.math.BigDecimal

// Sales-invoice rows of the S4j tests that no repository writes with chosen values (step 5, decision D4): the
// `SalesInvoiceFixtures.invoices.insert`/`update` of the H2 tests. Each column the old insert left unset keeps its table
// default; `created_at` (an Exposed client default) is written with the value that default produced, now.

/**
 * `AllocationFixtures.newSalesInvoice`: an ISSUED invoice [number] of the first shop, buyer "Musterfirma GmbH",
 * issue/service date now, gross, amount due and open amount [gross]; its id.
 */
fun TestSeed.issuedSalesInvoice(
    gross: BigDecimal,
    number: String = "RG-2027-00001",
    origin: RevenueOrigin = RevenueOrigin.STANDALONE,
): Long {
    val now = currentTimeStamp()
    return rows.insert(
        "sales_invoice",
        "shop_id" to firstShop().shopId,
        "revenue_origin" to origin,
        "status" to SalesInvoiceStatus.ISSUED,
        "invoice_number" to number,
        "buyer_name" to "Musterfirma GmbH",
        "issue_date" to now,
        "service_date" to now,
        "tax_inclusive_total" to gross,
        "amount_due" to gross,
        "open_amount" to gross,
        "created_at" to now,
    )
}

/**
 * The H2 tests' `createCompleteDraft`: a DRAFT of the first shop in [origin], buyer "Musterfirma GmbH", issue/service
 * date now, gross 37.89 / VAT 6.05, with one line "Wiener Schnitzel" (2 × 15.92 net at 19 %) and one matching VAT
 * breakdown row — the shape `issue()` accepts, written as rows (a draft no service writes with these chosen totals).
 * Its id.
 */
fun TestSeed.completeDraftSalesInvoice(origin: RevenueOrigin = RevenueOrigin.STANDALONE): Long {
    val now = currentTimeStamp()
    val invoice =
        rows.insert(
            "sales_invoice",
            "shop_id" to firstShop().shopId,
            "revenue_origin" to origin,
            "buyer_name" to "Musterfirma GmbH",
            "issue_date" to now,
            "service_date" to now,
            "tax_inclusive_total" to BigDecimal("37.8900"),
            "tax_total" to BigDecimal("6.0500"),
            "created_at" to now,
        )
    rows.insert(
        "sales_invoice_line",
        "sales_invoice_id" to invoice,
        "line_no" to 1,
        "item_name" to "Wiener Schnitzel",
        "quantity" to BigDecimal("2.0000"),
        "unit_code" to "C62",
        "net_unit_price" to BigDecimal("15.9200"),
        "line_net_amount" to BigDecimal("31.8400"),
        "vat_rate" to BigDecimal("19.00"),
        "vat_category_code" to "S",
        "vat_amount" to BigDecimal("6.0500"),
        "line_gross_amount" to BigDecimal("37.8900"),
    )
    rows.insert(
        "sales_invoice_vat_breakdown",
        "sales_invoice_id" to invoice,
        "vat_category_code" to "S",
        "vat_rate" to BigDecimal("19.00"),
        "taxable_amount" to BigDecimal("31.8400"),
        "vat_amount" to BigDecimal("6.0500"),
    )
    return invoice
}

/**
 * The H2 tests' `PartyFixtures.debtors.insert { partnerId = partners.insert { … } }`: a business partner [name] of the
 * first shop with its debtor role, [active], with the given booking defaults; the debtor's id. Rows, with the values
 * the fixture's client defaults produced (`normalized_name` "", `created_at` now).
 */
fun TestSeed.debtorWithPartner(
    name: String = "Musterfirma GmbH",
    active: Boolean = true,
    defaultRevenueAccountNo: String? = null,
    defaultBuCode: String? = null,
    einvoiceFormat: EInvoiceFormatPreference? = null,
): Long {
    val shopId = firstShop().shopId
    val now = currentTimeStamp()
    val partner = rows.insert("business_partner", "shop_id" to shopId, "name" to name, "normalized_name" to "", "created_at" to now)
    val columns =
        listOf(
            "shop_id" to shopId,
            "partner_id" to partner,
            "is_active" to active,
            "default_revenue_account_no" to defaultRevenueAccountNo,
            "default_bu_code" to defaultBuCode,
            "created_at" to now,
        ) + listOfNotNull(einvoiceFormat?.let { "einvoice_format" to it })
    return rows.insert("debtor", *columns.toTypedArray())
}

/** Sets debtor [debtorId]'s `is_active` (`PartyFixtures.debtors.update { isActive = … }`). */
fun TestSeed.setDebtorActive(
    debtorId: Long,
    active: Boolean,
) {
    check(rows.update("debtor", mapOf("is_active" to active), mapOf("id" to debtorId)) == 1L) { "no debtor $debtorId" }
}

/** Sets [columns] on sales invoice [id] (`SalesInvoiceFixtures.invoices.update`); fails when no row changed. */
fun TestSeed.updateSalesInvoice(
    id: Long,
    vararg columns: Pair<String, Any?>,
) {
    check(rows.update("sales_invoice", columns.toMap(), mapOf("id" to id)) == 1L) { "sales_invoice row $id not found" }
}
