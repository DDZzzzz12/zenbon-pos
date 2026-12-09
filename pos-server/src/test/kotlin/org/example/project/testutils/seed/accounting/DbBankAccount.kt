package org.example.project.testutils.seed.accounting

/** A `bank_account` row, the TestDb twin of `testutils.TestBankAccount` (step 5 S4i) — see [DbRow]. */
class DbBankAccount : DbRow("bank_account") {
    var shopId by requiredLong("shop_id")
    var iban by requiredText("iban")
    var bic by text("bic")
    var bankName by text("bank_name")
    var accountHolder by text("account_holder")
    var ledgerAccount by text("ledger_account")
    var currency by requiredText("currency")
    var isActive by bool("is_active")
    var createdAt by requiredDateTime("created_at")
    var updatedAt by dateTime("updated_at")
}
