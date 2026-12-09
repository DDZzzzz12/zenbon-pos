package org.example.project.testutils.seed.accounting

/** A `bank_statement_transaction` row, the TestDb twin of `testutils.TestBankStatementTransaction` (step 5 S4i) — see [DbRow]. */
class DbBankTransaction : DbRow("bank_statement_transaction") {
    var statementId by requiredLong("statement_id")
    var bookingDate by requiredDateTime("booking_date")
    var valueDate by requiredDateTime("value_date")
    var amount by requiredDecimal("amount")
    var currency by requiredText("currency")
    var creditDebit by requiredText("credit_debit")
    var status by text("status")
    var bankTxDomain by text("bank_tx_domain")
    var bankTxFamily by text("bank_tx_family")
    var bankTxSubFamily by text("bank_tx_subfamily")
    var accountServicerReference by text("account_servicer_reference")
    var endToEndId by text("end_to_end_id")
    var mandateId by text("mandate_id")
    var creditorId by text("creditor_id")
    var counterpartyName by text("counterparty_name")
    var counterpartyIban by text("counterparty_iban")
    var counterpartyBic by text("counterparty_bic")
    var remittanceUnstructured by text("remittance_unstructured")
    var remittanceStructuredRef by text("remittance_structured_ref")
    var reversalIndicator by bool("reversal_indicator")
    var reversalProcessedAt by dateTime("reversal_processed_at")
    var rawEntry by text("raw_entry")
    var openAmount by decimal("open_amount")
    var duplicateOfTransactionId by long("duplicate_of_transaction_id")
}
