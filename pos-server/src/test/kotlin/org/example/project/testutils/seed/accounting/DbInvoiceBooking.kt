package org.example.project.testutils.seed.accounting

/** A `invoice_booking` row, the TestDb twin of `testutils.TestInvoiceBooking` (step 5 S4i) — see [DbRow]. */
class DbInvoiceBooking : DbRow("invoice_booking") {
    var invoiceId by requiredLong("invoice_id")
    var accountNo by text("account_no")
    var bpAccountNo by text("bp_account_no")
    var buCode by text("bu_code")
    var bookingText by text("booking_text")
    var costCategoryId by text("cost_category_id")
    var costCategoryId2 by text("cost_category_id2")
    var costAmount by decimal("cost_amount")
    var typeOfReceivable by text("type_of_receivable")
    var paymentDunningBlock by bool("payment_dunning_block")
    var paidAt by dateTime("paid_at")
}
