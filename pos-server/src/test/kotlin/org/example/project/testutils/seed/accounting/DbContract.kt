package org.example.project.testutils.seed.accounting

/** A `contract` row, the TestDb twin of `testutils.TestContract` (step 5 S4i) — see [DbRow]. */
class DbContract : DbRow("contract") {
    var shopId by requiredLong("shop_id")
    var supplierId by long("supplier_id")
    var name by requiredText("name")
    var description by text("description")
    var expectedAmount by decimal("expected_amount")
    var tolerancePct by decimal("tolerance_pct")
    var toleranceAbs by decimal("tolerance_abs")
    var interval by requiredText("interval")
    var dueDay by requiredInt("due_day")
    var dueWeekday by int("due_weekday")
    var startDate by requiredDateTime("start_date")
    var endDate by dateTime("end_date")
    var noticePeriodDays by int("notice_period_days")
    var expectsInvoice by bool("expects_invoice")
    var sepaMandateId by text("sepa_mandate_id")
    var defaultAccountNo by text("default_account_no")
    var defaultBuCode by text("default_bu_code")
    var defaultCostCenter by text("default_cost_center")
    var documentId by long("document_id")
    var isActive by bool("is_active")
    var createdAt by requiredDateTime("created_at")
    var updatedAt by dateTime("updated_at")
}
