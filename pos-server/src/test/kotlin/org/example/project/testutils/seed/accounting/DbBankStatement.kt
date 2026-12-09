package org.example.project.testutils.seed.accounting

/** A `bank_statement` row, the TestDb twin of `testutils.TestBankStatement` (step 5 S4i) — see [DbRow]. */
class DbBankStatement : DbRow("bank_statement") {
    var sourceDocumentId by long("source_document_id")
    var bankAccountId by long("bank_account_id")
    var format by requiredText("format")
    var accountIban by text("account_iban")
    var accountBic by text("account_bic")
    var bankName by text("bank_name")
    var accountNumber by text("account_number")
    var statementNumber by text("statement_number")
    var legalSequenceNumber by text("legal_sequence_number")
    var statementDate by dateTime("statement_date")
    var periodStart by dateTime("period_start")
    var periodEnd by dateTime("period_end")
    var openingBalance by decimal("opening_balance")
    var closingBalance by decimal("closing_balance")
    var currency by requiredText("currency")
    var overlappingStatementId by long("overlapping_statement_id")
    var createdAt by requiredDateTime("created_at")
    var updatedAt by dateTime("updated_at")

    /** This statement's transactions, read on access. */
    val transactions: DbRows<DbBankTransaction>
        get() = tables.transactions.find("statement_id" to id)
}
