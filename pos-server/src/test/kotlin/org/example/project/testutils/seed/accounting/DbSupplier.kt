package org.example.project.testutils.seed.accounting

/** A `supplier` row, the TestDb twin of `testutils.TestSupplier` (step 5 S4i) — see [DbRow]. */
class DbSupplier : DbRow("supplier") {
    var partnerId by requiredLong("partner_id")
    var creditorNo by text("creditor_no")
    var sepaCreditorId by text("sepa_creditor_id")
    var defaultAccountNo by text("default_account_no")
    var defaultBuCode by text("default_bu_code")
    var defaultCostCenter by text("default_cost_center")
    var paymentTermsDays by int("payment_terms_days")
    var isProvisional by bool("is_provisional")
    var isActive by bool("is_active")
    var notes by text("notes")
    var createdAt by requiredDateTime("created_at")
    var updatedAt by dateTime("updated_at")

    /** The party this role belongs to, read on access (`partner_id` is NOT NULL). */
    val partner: DbPartner
        get() = requireNotNull(tables.partners.findById(partnerId))
}
