package org.example.project.testutils.seed.accounting

import org.example.project.core.domain.enums.salesinvoice.EInvoiceFormatPreference

/** A `debtor` row, the TestDb twin of `testutils.TestDebtor` (step 5 S4i) — see [DbRow]. */
class DbDebtor : DbRow("debtor") {
    var shopId by requiredLong("shop_id")
    var partnerId by requiredLong("partner_id")
    var customerId by uuid("customer_id")
    var debtorNo by text("debtor_no")
    var defaultRevenueAccountNo by text("default_revenue_account_no")
    var defaultBuCode by text("default_bu_code")
    var paymentTermsDays by int("payment_terms_days")
    var isActive by bool("is_active")
    var notes by text("notes")
    var einvoiceFormat by enumOf("einvoice_format", EInvoiceFormatPreference::valueOf)
    var createdAt by requiredDateTime("created_at")
    var updatedAt by dateTime("updated_at")

    /** The party this role belongs to, read on access (`partner_id` is NOT NULL). */
    val partner: DbPartner
        get() = requireNotNull(tables.partners.findById(partnerId))
}
