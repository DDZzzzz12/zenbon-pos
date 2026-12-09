package org.example.project.testutils.seed.accounting

/** A `contract_instalment` row, the TestDb twin of `testutils.TestContractInstalment` (step 5 S4i) — see [DbRow]. */
class DbInstalment : DbRow("contract_instalment") {
    var contractId by requiredLong("contract_id")
    var dueDate by requiredDateTime("due_date")
    var expectedAmount by decimal("expected_amount")
    var invoiceId by long("invoice_id")
    var status by requiredText("status")
    var openAmount by decimal("open_amount")
    var createdAt by requiredDateTime("created_at")
}
