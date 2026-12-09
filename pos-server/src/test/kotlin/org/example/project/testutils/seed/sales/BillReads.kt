package org.example.project.testutils.seed.sales

import org.example.project.core.domain.dto.bill.BillDto
import org.example.project.features.bill.mapper.BillRelationLoader
import org.example.project.features.bill.mapper.BillTseParts
import org.example.project.features.bill.mapper.BillViews
import org.example.project.features.bill.mapper.toResponseDto
import org.example.project.features.order.domain.repository.OrderRepository
import org.example.project.features.salesinvoice.data.service.SalesInvoiceBillInvoiceLink
import org.example.project.features.salesinvoice.domain.repository.SalesInvoiceRecordRepository
import org.example.project.features.salesinvoice.domain.service.BillNumberLookup
import org.example.project.features.tse.domain.repository.TseTransactionReader
import org.example.project.testutils.seed.TestSeed

// Bill reads on [TestSeed] (step 5 S4e), the TestDb twins of the entity-bound `testutils/TestBillResponses.recordResponse`
// and `testutils/BillFirstOrderTseStart.getFirstOrderTseStartTime`, over the repositories `reposModuleOn` binds.

/**
 * The accounting invoice link on this engine, as `ServicesModule` binds it. Not the no-argument
 * `SalesInvoiceBillInvoiceLink()` test factory: that one reads through the engine (H2).
 */
fun TestSeed.billInvoiceLink(): SalesInvoiceBillInvoiceLink {
    val bills = billRepositories().bills
    return SalesInvoiceBillInvoiceLink(repository<SalesInvoiceRecordRepository>(), BillNumberLookup { ids -> bills.numbersOf(ids) })
}

/**
 * Bill [billId]'s response read the way the server's bill reads build it: its record, its view (`BillViews`), its
 * relations (`BillRelationLoader`) and its TSE parts, without the Nachsignierung note. One read transaction.
 */
fun TestSeed.billResponse(billId: Long): BillDto.BillResponseDto =
    read {
        val invoices = billInvoiceLink()
        val record = checkNotNull(billRepositories().bills.findRecord(billId)) { "bill $billId vanished" }
        val view = repository<BillViews>().viewsOf(listOf(record)).single()
        view.toResponseDto(
            relations = repository<BillRelationLoader>().load(listOf(view.id), invoices).getValue(view.id),
            liveInvoice = invoices.liveInvoiceFor(view.id),
            tse = BillTseParts.of(view, repository<TseTransactionReader>()),
            note = null,
        )
    }

/**
 * The Tz.-2.7.2 print value of bill [billId] as the H2 helper computed it, independently of `BillViews`: the first
 * order of the bill's session (earliest `orderTime`, ties broken by id), its TSE transaction as a record, resolved by
 * `BillTseParts.firstOrderStart`. Null only when the session has no orders.
 */
fun TestSeed.firstOrderTseStartTime(billId: Long): Long? =
    read {
        val record = checkNotNull(billRepositories().bills.findRecord(billId)) { "bill $billId vanished" }
        val first =
            repository<OrderRepository>().bySessions(listOf(record.tableSessionId)).minWithOrNull(compareBy({ it.orderTime }, { it.id })) ?: return@read null
        BillTseParts.firstOrderStart(first.orderTime, first.tseTransactionId?.let { repository<TseTransactionReader>().findById(it) })
    }
