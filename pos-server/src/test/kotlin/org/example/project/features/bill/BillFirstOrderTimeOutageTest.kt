package org.example.project.features.bill

import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.toInstant
import org.example.project.core.domain.enums.setup.TseMode
import org.example.project.testutils.seed.TestSeed
import org.example.project.testutils.seed.sales.BillRow
import org.example.project.testutils.seed.sales.TseTransactionRow
import org.example.project.testutils.seed.sales.firstOrderTseStartTime
import org.example.project.testutils.seed.sales.historicBill
import org.example.project.testutils.seed.sales.historicOrder
import org.example.project.testutils.seed.sales.sessionOwner
import org.example.project.testutils.seed.sales.tseTransactionRow
import org.example.project.testutils.seed.testDbApp
import org.example.project.utils.formatter.getTimeZone
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.util.UUID
import kotlin.test.assertEquals

/**
 * M9: what the Beleg discloses about the start of ordering when the TSE was down while ordering.
 *
 * This system claims the Tz. 2.7.2 Erleichterung — the Kassenbeleg-V1 transaction opens only at
 * payment, and the orders are secured individually as Bestellung-V1. The relief is conditional:
 * „Der Start-Zeitpunkt der ersten Transaktion ‚Bestellung' muss zusätzlich auf dem Beleg
 * abgedruckt werden." That printed timestamp is the only thing on the Beleg that says when the
 * Vorgang really began; without it the payment-time Kassenbeleg stands alone and a two-hour visit
 * looks like an instant sale.
 *
 * `getFirstOrderTseStartTime` filtered to orders that HAVE a TSE transaction, which failed in two
 * different ways during an outage — and the worse one was silent:
 *
 *  1. **Wrong value.** Outage covers the 18:20 order, the TSE recovers, the 19:05 order signs
 *     normally. The filter drops the unsigned first order, so the Beleg printed 19:05 and asserted
 *     that ordering began 45 minutes after it actually did. A confidently wrong disclosure.
 *  2. **Omitted entirely.** No order signed at all, so it returned null and
 *     `GenerateBillReceipt` skipped the line — the relief's precondition quietly unmet while the
 *     relief was still being relied on.
 *
 * The first order is the first order whether or not the TSE was reachable when it was entered.
 * Resolve it from ALL orders, then prefer that order's TSE start time and fall back to the till's
 * own capture time. A slightly-off timestamp on the Beleg is a far smaller problem than a
 * confidently wrong one or a missing one.
 *
 * On TestDb (step 5 S4e): the orders, their TSE rows and the bill are rows of the row builder (chosen times); the
 * first-order pick is the record twin of the H2 entity helper (`firstOrderTseStartTime`, over
 * `BillTseParts.firstOrderStart`).
 */
@Tag("testdb")
@DisplayName("First-order disclosure survives a TSE outage (M9 / Tz. 2.7.2)")
class BillFirstOrderTimeOutageTest {
    private val firstOrderAt = LocalDateTime(2026, 7, 15, 18, 20, 0)
    private val secondOrderAt = LocalDateTime(2026, 7, 15, 19, 5, 0)
    private val secondOrderSignedAt = 1_784_000_000L

    /** A Bestellung-V1 TSE row as the H2 entity left it: number [number], start timestamp only, mode SIMULATION. */
    private fun TestSeed.orderSignature(number: Long): Long =
        tseTransactionRow(
            TseTransactionRow(
                serial = null,
                number = number,
                processType = "Bestellung-V1",
                mode = TseMode.SIMULATION,
                tseStartTimestamp = secondOrderSignedAt,
            ),
        )

    @Test
    fun `an unsigned first order is still the first order`() =
        testDbApp(
            setupData = { db ->
                val seed = db.seed
                val tws = seed.tableWithSession("M9A")
                val employee = seed.sessionOwner(tws.sessionId)

                // TSE was down: entered, never signed.
                seed.order(tws.sessionId, employee, firstOrderAt, "M9A-1", null)

                // TSE recovered before the second round.
                val signed = seed.orderSignature(7L)
                seed.order(tws.sessionId, employee, secondOrderAt, "M9A-2", signed)

                val billId = seed.bill(tws.sessionId, employee, "M9A-BILL")

                assertEquals(
                    firstOrderAt.toInstant(getTimeZone()).epochSeconds,
                    seed.firstOrderTseStartTime(billId),
                    "the 18:20 order started this Vorgang. Skipping it because the TSE happened to " +
                        "be down and printing the 19:05 signature instead tells the auditor " +
                        "ordering began 45 minutes later than it did.",
                )
            },
        ) { _, _ -> }

    @Test
    fun `no order signed at all still discloses when ordering began`() =
        testDbApp(
            setupData = { db ->
                val seed = db.seed
                val tws = seed.tableWithSession("M9B")
                val employee = seed.sessionOwner(tws.sessionId)
                seed.order(tws.sessionId, employee, firstOrderAt, "M9B-1", null)
                seed.order(tws.sessionId, employee, secondOrderAt, "M9B-2", null)
                val billId = seed.bill(tws.sessionId, employee, "M9B-BILL")

                assertEquals(
                    firstOrderAt.toInstant(getTimeZone()).epochSeconds,
                    seed.firstOrderTseStartTime(billId),
                    "returning null drops the line from the Beleg entirely, so the Tz. 2.7.2 " +
                        "precondition goes unmet while the relief is still relied on. The capture " +
                        "time is known — it must be disclosed.",
                )
            },
        ) { _, _ -> }

    /** A signed first order must still win: the TSE time stays authoritative when it exists. */
    @Test
    fun `a signed first order still reports its TSE start time`() =
        testDbApp(
            setupData = { db ->
                val seed = db.seed
                val tws = seed.tableWithSession("M9C")
                val employee = seed.sessionOwner(tws.sessionId)
                val signed = seed.orderSignature(9L)
                seed.order(tws.sessionId, employee, firstOrderAt, "M9C-1", signed)
                val billId = seed.bill(tws.sessionId, employee, "M9C-BILL")

                assertEquals(
                    secondOrderSignedAt,
                    seed.firstOrderTseStartTime(billId),
                    "the fallback must not displace a real TSE timestamp",
                )
            },
        ) { _, _ -> }

    private fun TestSeed.order(
        sessionId: Long,
        employee: UUID,
        at: LocalDateTime,
        number: String,
        tse: Long?,
    ) = historicOrder(sessionId, employee, number, at, "10.0000", tseTransactionId = tse)

    private fun TestSeed.bill(
        sessionId: Long,
        employee: UUID,
        number: String,
    ) = historicBill(BillRow(employee, sessionId, number, "20.0000", "20.0000", firstOrderAt, secondOrderAt))
}
