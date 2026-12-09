package org.example.project.testutils.seed.accounting

/** A `business_partner` row, the TestDb twin of `testutils.TestBusinessPartner` (step 5 S4i) — see [DbRow]. */
class DbPartner : DbRow("business_partner") {
    var shopId by requiredLong("shop_id")
    var name by requiredText("name")
    var legalName by text("legal_name")
    var vatId by text("vat_id")
    var taxNumber by text("tax_number")
    var street by text("street")
    var zip by text("zip")
    var city by text("city")
    var country by text("country")
    var email by text("email")
    var phone by text("phone")
    var normalizedName by requiredText("normalized_name")
    var mergedIntoPartnerId by long("merged_into_partner_id")
    var isActive by bool("is_active")
    var notes by text("notes")
    var createdAt by requiredDateTime("created_at")
    var updatedAt by dateTime("updated_at")

    /** The party this one was merged into, read on access. */
    val mergedInto: DbPartner?
        get() = mergedIntoPartnerId?.let { tables.partners.findById(it) }
}
