package org.example.project.features.bill.domain.models

/**
 * The signing of one written bill, run after its commit: which bill, the Kassenbeleg payload built from its stored
 * rows, the TSE client to sign under, and how to name it in logs.
 */
data class BillSigning(
    val billId: Long,
    val billNumber: String,
    val processData: String,
    val clientId: String,
    /** Prefix for log lines, e.g. `BillServiceImpl.createBill`. */
    val logTag: String,
    /** A Storno Beleg: logged as "reversal", and the FAIL-mode error says "reversal bill". */
    val isReversal: Boolean = false,
)
