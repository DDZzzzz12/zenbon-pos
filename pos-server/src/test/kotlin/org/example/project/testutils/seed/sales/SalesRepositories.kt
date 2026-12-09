package org.example.project.testutils.seed.sales

import org.example.project.features.bill.domain.repository.BillPromotionRepository
import org.example.project.features.bill.domain.repository.BillRepository
import org.example.project.features.bill.domain.repository.BillVatDetailRepository
import org.example.project.features.payment.domain.repository.PaymentRepository
import org.example.project.testutils.seed.TestSeed

/**
 * The bill repositories on a [TestSeed]'s engine, as `reposModuleOn` binds them: the TestDb twin of the bridge-bound
 * `testutils/TestBillRepositories` (step 5 S4e). Calls need a transaction of the engine ([TestSeed.read]/[TestSeed.write]).
 */
class SalesRepositories(
    val bills: BillRepository,
    val vatDetails: BillVatDetailRepository,
    val payments: PaymentRepository,
    val billPromotions: BillPromotionRepository,
)

fun TestSeed.billRepositories(): SalesRepositories = SalesRepositories(repository(), repository(), repository(), repository())
