package org.example.project.features.tse.data.service

import org.example.project.features.bill.domain.repository.BillRepository
import org.example.project.features.bill.domain.repository.BillVatDetailRepository
import org.example.project.features.payment.domain.repository.PaymentRepository
import org.example.project.features.terminal.domain.repository.TerminalRepository

/**
 * What [TsePendingSweeper] reads a stranded sale from: the bill ([bills]), its VAT rows ([vatDetails]) and payments
 * ([payments]), which rebuild its Kassenbeleg through `KassenbelegInput.forSale`, and the till it was closed on
 * ([terminals]), which names the signing client.
 */
data class PendingSweepSources(
    val bills: BillRepository,
    val vatDetails: BillVatDetailRepository,
    val payments: PaymentRepository,
    val terminals: TerminalRepository,
)
