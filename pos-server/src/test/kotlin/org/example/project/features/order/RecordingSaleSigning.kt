package org.example.project.features.order

import org.example.project.core.domain.enums.tse.TseSigningStatus
import org.example.project.features.bill.domain.service.SaleSigningAttempt
import org.example.project.features.bill.domain.service.SaleSigningGateway
import org.example.project.features.bill.domain.service.SaleSigningRequest
import java.util.Collections

/**
 * A [SaleSigningGateway] that records every [attempt] and answers it with [answer] (by default an unsigned,
 * not-queued DISABLED outcome, so no TSE is involved). The other calls go to [real].
 */
class RecordingSaleSigning(
    private val real: SaleSigningGateway,
    private val answer: suspend (SaleSigningRequest) -> SaleSigningAttempt = { UNSIGNED },
) : SaleSigningGateway by real {
    val requests: MutableList<SaleSigningRequest> = Collections.synchronizedList(mutableListOf())

    override suspend fun attempt(request: SaleSigningRequest): SaleSigningAttempt {
        requests += request
        return answer(request)
    }

    companion object {
        val UNSIGNED =
            SaleSigningAttempt(
                transaction = null,
                status = TseSigningStatus.DISABLED,
                enqueue = false,
                rethrow = null,
                lateReason = null,
                lateReasonText = null,
            )
    }
}
