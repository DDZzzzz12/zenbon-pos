package org.example.project.features.dsfinvk

import kotlinx.coroutines.runBlocking
import kotlinx.datetime.DatePeriod
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.minus
import org.example.project.core.domain.dto.dsfinvk.DsfinvkExportDto
import org.example.project.core.domain.enums.order.ItemStatus
import org.example.project.core.domain.enums.order.OrderStatus
import org.example.project.features.zBon.domain.service.ZBonService
import org.example.project.testutils.seed.FiscalTestDb
import org.example.project.testutils.seed.createProduct
import org.example.project.testutils.seed.dsfinvkExportService
import org.example.project.testutils.seed.endSession
import org.example.project.testutils.seed.setSessionOwner
import org.example.project.testutils.seed.tableSession
import org.example.project.testutils.testApp
import org.example.project.utils.formatter.currentTimeStamp
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.koin.core.context.GlobalContext
import java.io.ByteArrayInputStream
import java.math.BigDecimal
import java.util.zip.ZipInputStream
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * `orders` is the ONLY fiscal source with no `zbon_id`: `bill`, `cancellation` and
 * `kassenbuch_header` all record the Kassenabschluss they belong to, and the export resolves those
 * by the recorded link FIRST. Orders are instead attributed purely by window arithmetic —
 * `closingFor(zBons, order.orderTime)` — and `generateExport` then drops any order no exported
 * closing covers:
 *
 * ```
 * val orders = Orders.find { orderTime between closingWindowStart..closingWindowEnd }
 *     .filter { order -> closingFor(zBons, order.orderTime) != null }
 * ```
 *
 * with `closingWindowStart = zBons.minOf { startTime }` and `End = maxOf { endTime }`. So an order
 * lying in a GAP between two closings is inside the query window but covered by neither — and
 * vanishes silently.
 *
 * That gap is entirely realistic: the shop forgets to run a daily closing, or one fails. Those
 * orders were TSE-signed as `AVBestellung`, so the TSE log holds signatures the export cannot
 * explain — the same §2.1 violation class as the `AVBelegabbruch` gap.
 *
 * A recorded `zbon_id`, set when the closing is created exactly as bills and cancellations get
 * theirs, removes the guesswork: membership becomes a recorded fact instead of a derived one, and
 * it also stops a re-export re-attributing an order to a different Z_NR if closing windows change.
 */
@Tag("testdb")
@DisplayName("Orders record the closing they belong to (order/Z-Bon membership)")
class DsfinvkOrderClosingMembershipTest {
    private lateinit var db: FiscalTestDb

    @BeforeEach
    fun openDb() {
        db = FiscalTestDb.open()
    }

    @AfterEach
    fun closeDb() = db.close()

    private val service by lazy { db.seed.dsfinvkExportService() }

    @Test
    fun `an order in a gap between two closings is not dropped from the export`() =
        testApp(
            engine = { db.engine },
            setupData = {
                val manager = db.seed.manager(employeeNumber = "OCM_MGR", username = "ocm_mgr")
                val shop = db.seed.shop()
                val vats = db.seed.defaultVatRates()
                val tws = db.seed.tableSession("OCM")
                val category = db.seed.category("OCM Cat")
                val product =
                    db.seed.createProduct(
                        categoryId = category.id,
                        productName = "OCM Product",
                        productNumber = "OCM",
                        price = BigDecimal("6.0000"),
                    )

                // Two closings with a one-day hole between them — the shop failed to close on day 2.
                val now = currentTimeStamp()
                val day1 = LocalDateTime(now.year, now.month, 1, 0, 0, 0)
                val day1End = LocalDateTime(now.year, now.month, 1, 23, 59, 59)
                val day3 = LocalDateTime(now.year, now.month, 3, 0, 0, 0)
                val day3End = LocalDateTime(now.year, now.month, 3, 23, 59, 59)
                // The order sits on day 2 — inside min(day1)..max(day3End), covered by neither.
                val orphanTime = LocalDateTime(now.year, now.month, 2, 12, 0, 0)

                fun closing(
                    nummer: Long,
                    from: LocalDateTime,
                    to: LocalDateTime,
                ) = db.fiscal.zBon(
                    shopId = shop.shopId,
                    employeeId = manager.id,
                    startTime = from,
                    endTime = to,
                    cancelledAmount = BigDecimal.ZERO,
                    totalDiscounts = BigDecimal.ZERO,
                    totalPosRevenue = BigDecimal.ZERO,
                    adminTip = BigDecimal.ZERO,
                    openingBalance = BigDecimal.ZERO,
                    expenses = BigDecimal.ZERO,
                    cashRevenue = BigDecimal.ZERO,
                    closingBalance = BigDecimal.ZERO,
                    createdAt = to,
                    trainingRevenue = BigDecimal.ZERO,
                    trainingBillCount = 0,
                    refundAmount = BigDecimal.ZERO,
                    stornoBillCount = 0,
                    zbonNummer = nummer,
                )
                closing(1L, day1, day1End)
                val secondClosing = closing(2L, day3, day3End)

                val session = tws.sessionId
                db.seed.setSessionOwner(session, manager.id)
                val order =
                    db.fiscal.order(
                        tableSessionId = session,
                        employeeId = manager.id,
                        orderNumber = "OCM-ORPHAN-1",
                        orderTime = orphanTime,
                        orderStatus = OrderStatus.CONFIRMED,
                        orderTotal = BigDecimal("6.00"),
                        // What ZBonServiceImpl.createReport now does: the next closing that runs claims
                        // every still-unlinked order up to its window end, including ones older than its
                        // start. Without this the order is covered by no window and vanishes.
                        zBonId = secondClosing,
                    )
                db.fiscal.orderItem(
                    orderId = order,
                    sessionId = session,
                    productId = product.id,
                    unitPrice = BigDecimal("6.00"),
                    finalPrice = BigDecimal("6.00"),
                    itemStatus = ItemStatus.OPEN,
                    vatId = vats.first(),
                    discount = BigDecimal.ONE,
                    customPrice = false,
                    takeAway = false,
                    transferred = false,
                    sideNotes = null,
                )

                val zip =
                    runBlocking {
                        service.generateExport(
                            DsfinvkExportDto.ExportRequestDto(startDate = "2000-01-01", endDate = "2100-01-01"),
                        )
                    }

                val orderRow = readRows(zip, "transactions.csv").singleOrNull { it["BON_ID"]?.startsWith("O-") == true }
                assertTrue(
                    orderRow != null,
                    "the order was TSE-signed as an AVBestellung Vorgang, so it must appear in the " +
                        "export (§2.1: every TSE-secured Vorgang must be a recognisable Vorgang in the " +
                        "DSFinV-K). Before the zbon_id link, an order in a gap between closings was " +
                        "inside the query window but covered by none, and was dropped silently. " +
                        "transactions.csv held: ${readRows(zip, "transactions.csv").map { it["BON_ID"] }}",
                )
                assertEquals(
                    "2",
                    orderRow!!["Z_NR"],
                    "the Vorgang belongs to the closing that RECORDED it, not to whichever window " +
                        "happens to cover its orderTime — that is what stops a re-export re-attributing " +
                        "it to a different Kassenabschluss",
                )
            },
        ) { }

    /**
     * The other half: the closing must CLAIM a still-unlinked order, including one older than its
     * own window start. That is what rescues an order stranded by a day the shop never closed —
     * without it the recorded link would simply never be written for those rows.
     */
    @Test
    fun `createReport claims an unlinked order older than its window start`() =
        testApp(
            engine = { db.engine },
            setupData = {
                val manager = db.seed.manager(employeeNumber = "OCM_MG2", username = "ocm_mg2")
                db.seed.shop()
                val vats = db.seed.defaultVatRates()
                val tws = db.seed.tableSession("OCM2")
                val category = db.seed.category("OCM Cat2")
                val product =
                    db.seed.createProduct(
                        categoryId = category.id,
                        productName = "OCM Product2",
                        productNumber = "OCM2",
                        price = BigDecimal("6.0000"),
                    )
                val now = currentTimeStamp()
                db.fiscal.terminal(
                    deviceId = "ocm-device",
                    clientId = "TERM-OCM",
                    registeredAt = now,
                    lastSeenAt = now,
                )

                // An order from well before any closing — the stranded case.
                val orderId =
                    run {
                        val session = tws.sessionId
                        db.seed.setSessionOwner(session, manager.id)
                        val now = currentTimeStamp()
                        val order =
                            db.fiscal.order(
                                tableSessionId = session,
                                employeeId = manager.id,
                                orderNumber = "OCM-STRANDED-1",
                                orderTime = staleOrderTime(now),
                                orderStatus = OrderStatus.CONFIRMED,
                                orderTotal = BigDecimal("6.00"),
                            )
                        db.fiscal.orderItem(
                            orderId = order,
                            sessionId = session,
                            productId = product.id,
                            unitPrice = BigDecimal("6.00"),
                            finalPrice = BigDecimal("6.00"),
                            // Settled: createReport refuses to close a table that still holds OPEN items.
                            itemStatus = ItemStatus.PAID,
                            vatId = vats.first(),
                            discount = BigDecimal.ONE,
                            customPrice = false,
                            takeAway = false,
                            transferred = false,
                            sideNotes = null,
                        )
                        // createReport also needs actual business to close, and refuses while a table
                        // holds a session — so settle a bill against this session and end it.
                        val nowTs = currentTimeStamp()
                        db.fiscal.bill(
                            employeeId = manager.id,
                            tableSessionId = session,
                            billNumber = "OCM-BILL-1",
                            billAmount = BigDecimal("6.00"),
                            paidAmount = BigDecimal("6.00"),
                            tips = BigDecimal.ZERO,
                            startTime = nowTs,
                            endTime = nowTs,
                        )
                        db.seed.endSession(tws.tableId, session, "settled for closing")
                        order
                    }

                assertTrue(
                    db.sql.longs("SELECT zbon_id FROM t_order WHERE id = ? AND zbon_id IS NOT NULL", orderId).isEmpty(),
                    "fixture sanity: the order starts unlinked",
                )

                runBlocking {
                    GlobalContext.get().get<ZBonService>().createReport(
                        employeeId = manager.id.toString(),
                        deviceId = "ocm-device",
                    )
                }

                assertTrue(
                    db.sql.longs("SELECT zbon_id FROM t_order WHERE id = ? AND zbon_id IS NOT NULL", orderId).isNotEmpty(),
                    "the closing must adopt a still-unlinked order, exactly as a late bill lands in the " +
                        "closing that finds it — otherwise a TSE-signed AVBestellung stays unattributed " +
                        "and never reaches the export",
                )
            },
        ) { }

    private fun readRows(
        zip: ByteArray,
        name: String,
    ): List<Map<String, String>> {
        ZipInputStream(ByteArrayInputStream(zip)).use { zis ->
            var entry = zis.nextEntry
            while (entry != null) {
                if (entry.name.substringAfterLast('/') == name) {
                    val lines =
                        zis
                            .readBytes()
                            .decodeToString()
                            .split("\r\n")
                            .filter { it.isNotBlank() }
                    if (lines.size < 2) return emptyList()
                    val header = lines.first().split(";").map { it.trim('"') }
                    return lines.drop(1).map { line ->
                        header.zip(line.split(";").map { it.trim('"') }).toMap()
                    }
                }
                entry = zis.nextEntry
            }
        }
        error("$name not found")
    }

    /**
     * `createReport claims an unlinked order older than its window start` needs an order
     * timestamp that is BOTH older than the fixture's TableSession (the window-start fallback,
     * see `ZBonPeriods.startOf`) AND no later than `report.endTime` — the closing's
     * own `currentTimeStamp()`, read moments after this is computed — or the claim query
     * (`OrdersTable.orderTime lessEq report.endTime`) skips the order and the test's own
     * assertion fails.
     *
     * The timestamp used to be `LocalDateTime(now.year, now.month, 1, 8, 0, 0)` — the 1st of the
     * CURRENT month at a fixed 08:00. That is only guaranteed to be in the past if the test runs
     * at or after 08:00 local time on the 1st; run it between midnight and 08:00 on the 1st (as
     * happened 2026-10-01) and the "stranded order" sits in the FUTURE relative to `now`, so it
     * is never claimed. Two days before `now`'s calendar date is in the past no matter what time
     * of day `now` is, which is all the production code requires.
     */
    private fun staleOrderTime(now: LocalDateTime): LocalDateTime = LocalDateTime(now.date.minus(DatePeriod(days = 2)), now.time)

    @Test
    fun `staleOrderTime stays in the past even at 7am on the 1st of the month`() {
        // The exact failure mode from 2026-10-01: "now" is before 08:00 on the 1st, so the old
        // fixed `LocalDateTime(now.year, now.month, 1, 8, 0, 0)` timestamp would land AFTER `now`.
        val now = LocalDateTime(2026, 10, 1, 7, 0, 0)

        val staleTime = staleOrderTime(now)

        assertTrue(staleTime < now, "a claimed order's timestamp must never be in the future: $staleTime vs $now")
    }
}
