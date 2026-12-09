package org.example.project.features.salesinvoice.domain.service

/**
 * Bill numbers by bill id, for the invoice → bill links. Koin binds it to ecr's `BillRepository.numbersOf`; the
 * `SalesInvoiceBillInvoiceLink` default for directly constructed links reads the bill table over the database engine.
 */
fun interface BillNumberLookup {
    /** The number of every existing bill among [billIds]; a missing bill is absent. */
    fun numbersOf(billIds: Collection<Long>): Map<Long, String>
}
