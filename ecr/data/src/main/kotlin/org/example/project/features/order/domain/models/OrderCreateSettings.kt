package org.example.project.features.order.domain.models

import kotlinx.serialization.json.JsonElement
import org.example.project.core.domain.enums.setup.TseMode

/**
 * The shop settings one order create reads before its transaction opens, once per attempt: the TSE mode (the
 * signing guard), the VAT mapping (the lines' VAT classes), whether printing is on (the kitchen tickets) and
 * whether round-robin assignment is on (the owner of a session the order opens).
 */
data class OrderCreateSettings(
    val tseMode: TseMode,
    val vatMapping: JsonElement,
    val printEnabled: Boolean,
    val roundRobin: Boolean,
)
