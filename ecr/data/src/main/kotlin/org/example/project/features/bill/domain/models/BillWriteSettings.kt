package org.example.project.features.bill.domain.models

import org.example.project.core.domain.enums.setup.TseMode

/**
 * The shop settings a bill write reads before its transaction opens (the configuration manager suspends, a
 * transaction must not): the TSE mode for the signing guard, whether a cashier may bill another's session, and the
 * currency the payments are booked in.
 */
data class BillWriteSettings(
    val tseMode: TseMode,
    val allowCrossEmployeeBilling: Boolean,
    val currency: String,
)
