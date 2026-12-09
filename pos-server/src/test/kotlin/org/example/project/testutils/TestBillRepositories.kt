package org.example.project.testutils

import org.example.project.features.bill.data.repository.BillPromotionRepositoryImpl
import org.example.project.features.bill.data.repository.BillRepositoryImpl
import org.example.project.features.bill.data.repository.BillVatDetailRepositoryImpl
import org.example.project.features.payment.data.repository.PaymentRepositoryImpl

/** The four bill repositories over the engine, as the server wires them ([testBillRepositories]). */
data class TestBillRepositories(
    val bills: BillRepositoryImpl,
    val vatDetails: BillVatDetailRepositoryImpl,
    val payments: PaymentRepositoryImpl,
    val billPromotions: BillPromotionRepositoryImpl,
)
