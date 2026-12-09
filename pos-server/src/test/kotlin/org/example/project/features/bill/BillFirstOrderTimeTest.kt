package org.example.project.features.bill

import org.example.project.core.domain.enums.setup.TseMode
import org.example.project.testutils.seed.sales.BillRow
import org.example.project.testutils.seed.sales.TseTransactionRow
import org.example.project.testutils.seed.sales.billResponse
import org.example.project.testutils.seed.sales.firstOrderTseStartTime
import org.example.project.testutils.seed.sales.historicBill
import org.example.project.testutils.seed.sales.historicOrder
import org.example.project.testutils.seed.sales.sessionOwner
import org.example.project.testutils.seed.sales.tseTransactionRow
import org.example.project.testutils.seed.testDbApp
import org.example.project.utils.formatter.currentTimeStamp
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/**
 * Round-3 TSER-3 guard: the Tz.-2.7.2 Erleichterung (payment-time Kassenbeleg + per-order
 * Bestellung-V1 signing) requires the FIRST Bestellung's StartTransaction log time to be
 * available for printing on the Beleg — the START time, NOT the finish time.
 *
 * The first order's start must be its `tseStartTimestamp` (1750000000L here), never its finish `tseTimestamp`
 * (1750000099L), and the bill response (`BillView.toResponseDto`) must surface it as `firstOrderTseStartTime` so the
 * printer can read it. On TestDb (step 5 S4e): the order, its TSE row and the bill are written by the row builder; the
 * first-order pick is the record twin of the H2 entity helper.
 */
@Tag("testdb")
@DisplayName("Bill first-order TSE start time (TSER-3)")
class BillFirstOrderTimeTest {
    private val startSeconds = 1750000000L
    private val finishSeconds = 1750000099L

    @Test
    fun `getFirstOrderTseStartTime and DTO expose the first order's StartTransaction time`() =
        testDbApp(
            setupData = { db ->
                val seed = db.seed
                val tws = seed.tableWithSession("TSER3")
                val employee = seed.sessionOwner(tws.sessionId)
                val now = currentTimeStamp()

                // The H2 entity's defaults: no serial, client or times; mode SIMULATION.
                val orderTse =
                    seed.tseTransactionRow(
                        TseTransactionRow(
                            serial = null,
                            number = 42L,
                            processType = "Bestellung-V1",
                            mode = TseMode.SIMULATION,
                            tseStartTimestamp = startSeconds,
                            tseTimestamp = finishSeconds,
                        ),
                    )
                seed.historicOrder(tws.sessionId, employee, "ORD-TSER3-1", now, "10.0000", tseTransactionId = orderTse)
                val billId = seed.historicBill(BillRow(employee, tws.sessionId, "BILL-TSER3-1", "10.0000", "10.0000", now, now))

                assertEquals(
                    startSeconds,
                    seed.firstOrderTseStartTime(billId),
                    "must return the first order's StartTransaction log time ($startSeconds), " +
                        "not the finish time ($finishSeconds)",
                )
                assertEquals(
                    startSeconds,
                    seed.billResponse(billId).firstOrderTseStartTime,
                    "toResponseDto must surface the first order's start time as firstOrderTseStartTime",
                )
            },
        ) { _, _ -> }
}
