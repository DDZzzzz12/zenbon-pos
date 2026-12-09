package org.example.project.testutils.seed.platform

import org.example.project.features.bill.data.service.MapperBillSummaries
import org.example.project.features.bill.domain.repository.BillRepository
import org.example.project.features.bill.domain.service.BillSummaries
import org.example.project.features.salesinvoice.data.service.SalesInvoiceBillInvoiceLink
import org.example.project.features.salesinvoice.domain.service.BillNumberLookup
import org.example.project.features.statistics.data.repository.StatisticsRepositoryImpl
import org.example.project.testutils.seed.TestDbScope

// The statistics repository on a [TestDbScope] (step 5 S4g), wired as `testStatisticsRepository` and the test-sources
// `SalesInvoiceBillInvoiceLink()` built it on the engine: the sales-invoice link over the record repository and
// `BillRepository.numbersOf`, the mapper summaries over the bill relation loader and views, the HR names from
// `EmployeeInfoRepository`.

/** `MapperBillSummaries` on the scope's engine, as `ServicesModule` binds `BillSummaries`. */
fun TestDbScope.billSummaries(): BillSummaries {
    val bills = seed.repository<BillRepository>()
    val link = SalesInvoiceBillInvoiceLink(seed.repository(), BillNumberLookup { ids -> bills.numbersOf(ids) })
    return MapperBillSummaries(
        link,
        seed.repository(),
        seed.repository(),
        bills,
        seed.repository(),
        seed.repository(),
        seed.repository(),
        seed.repository(),
    )
}

fun TestDbScope.statisticsRepository(summaries: BillSummaries = billSummaries()): StatisticsRepositoryImpl =
    StatisticsRepositoryImpl(engine, summaries, seed.repository())
