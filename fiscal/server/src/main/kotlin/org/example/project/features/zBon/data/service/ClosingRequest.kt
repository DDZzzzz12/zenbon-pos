package org.example.project.features.zBon.data.service

import org.example.project.core.domain.enums.setup.TseMode
import org.example.project.features.kassenbuch.data.service.ClosingTipPayoutPlan
import org.example.project.features.kassenbuch.data.service.ClosingTopUp
import java.math.BigDecimal

/**
 * What `ZBonServiceImpl.createReport` parsed and read before the closing's locked transaction: who closes, on which
 * till, the payouts, the top-up and the drawer count of the dialog, the TSE mode and the daily Geldtransit's
 * configuration. The closing's forecast of its Eigenbelege and its bind both work from this one value.
 */
internal data class ClosingRequest(
    val employeeId: String,
    val deviceId: String,
    val payoutPlan: ClosingTipPayoutPlan,
    val closingTopUp: ClosingTopUp?,
    val counted: BigDecimal?,
    val tseMode: TseMode,
    /** A daily Geldtransit target is configured and was usable when the request was read. */
    val transferConfigured: Boolean,
    val configuredTransferTargetId: Long?,
)
