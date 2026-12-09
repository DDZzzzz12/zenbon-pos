package org.example.project.features.salesinvoice.data.service

import org.example.project.database.DatabaseFactory
import org.example.project.features.bill.data.repository.BillRepositoryImpl
import org.example.project.features.salesinvoice.data.repository.SalesInvoiceRecordRepositoryImpl
import org.example.project.features.salesinvoice.domain.service.BillNumberLookup
import org.example.project.utils.formatter.currentTimeStamp

/**
 * The [SalesInvoiceBillInvoiceLink] the tests that construct it directly use, wired as Koin wires it: the record
 * repository and ecr's `BillRepository.numbersOf`, both on the engine.
 * Named like the class so those call sites read `SalesInvoiceBillInvoiceLink()` as before the main class lost its
 * bridge defaults.
 */
fun SalesInvoiceBillInvoiceLink(): SalesInvoiceBillInvoiceLink {
    val engine = DatabaseFactory.engine()
    val bills = BillRepositoryImpl(engine)
    return SalesInvoiceBillInvoiceLink(
        SalesInvoiceRecordRepositoryImpl(engine, ::currentTimeStamp),
        BillNumberLookup { ids -> bills.numbersOf(ids) },
    )
}
