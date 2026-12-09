package org.example.project.features.order

import org.example.project.core.domain.enums.setup.TseMode
import org.example.project.testutils.seed.TestSeed
import org.example.project.testutils.seed.fiscalTerminal
import org.example.project.testutils.seed.sales.orderLine
import org.example.project.testutils.seed.setTseMode

/**
 * A table whose open session, owned by a cashier, carries [lines] OPEN lines of one product at 4.00, a fiscal
 * terminal [deviceId] and a manager to cancel them, in SIMULATION mode. For the cancel tests. On [TestSeed] (step 5
 * S4e), the same rows in the same order; the session is opened for the owner directly (the H2 seed re-owned the
 * table cashier's session).
 */
class CancelLineSeed private constructor(
    val ownerNumber: String,
    val cancellerId: String,
    val tableId: Long,
    val sessionId: Long,
    val lineIds: List<Long>,
) {
    companion object {
        fun seed(
            seed: TestSeed,
            prefix: String,
            deviceId: String,
            lines: Int,
            productNumber: String = "${prefix}_P",
        ): CancelLineSeed {
            seed.setTseMode(TseMode.SIMULATION)
            val owner = seed.cashier(employeeNumber = "${prefix}_OWN", username = "${prefix.lowercase()}_own")
            val canceller = seed.manager(employeeNumber = "${prefix}_MGR", username = "${prefix.lowercase()}_mgr")
            val vat = seed.defaultVatRates().first()
            seed.fiscalTerminal(deviceId, "TERM-$prefix")
            val tws = seed.tableWithSession("${prefix}1", owner = owner.id)
            val category = seed.category("${prefix}_Cat")
            val product = seed.product(category.id, "$prefix Product", productNumber, "4.0000")
            val ids = (1..lines).map { seed.orderLine(tws.sessionId, product.id, vat, "4.00") }
            return CancelLineSeed(
                ownerNumber = "${prefix}_OWN",
                cancellerId = canceller.id.toString(),
                tableId = tws.tableId,
                sessionId = tws.sessionId,
                lineIds = ids,
            )
        }
    }
}
