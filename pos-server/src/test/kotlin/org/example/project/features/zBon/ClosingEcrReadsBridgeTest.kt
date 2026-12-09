package org.example.project.features.zBon

import io.ktor.client.HttpClient
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.delete
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.enums.order.OrderStatus
import org.example.project.core.domain.enums.promotion.DiscountType
import org.example.project.core.domain.enums.promotion.PromotionScope
import org.example.project.core.domain.enums.rTable.TableStatus
import org.example.project.core.domain.models.setup.VoucherSourceType
import org.example.project.features.bill.data.service.BillNumberTracker
import org.example.project.features.bill.domain.repository.BillPromotionRepository
import org.example.project.features.bill.domain.repository.BillRepository
import org.example.project.features.order.domain.repository.CancellationRepository
import org.example.project.features.order.domain.repository.OrderRepository
import org.example.project.features.table.domain.repository.RTableRepository
import org.example.project.features.table.domain.repository.TableSessionRepository
import org.example.project.features.voucher.domain.repository.VoucherRedeemRepository
import org.example.project.features.voucher.domain.repository.VoucherRepository
import org.example.project.features.zBon.domain.ZBonPromotionTotals
import org.example.project.testutils.TestAuthHelper
import org.example.project.testutils.seed.SeededTippedDay.Sale
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.closing.ClosingTippedDay
import org.example.project.testutils.seed.closing.fiscalRows
import org.example.project.testutils.seed.long
import org.example.project.testutils.seed.services.asLocalDateTime
import org.example.project.testutils.seed.testDbApp
import org.example.project.testutils.seed.zbonparity.promotionSummaryRows
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The ecr reads and `zbon_id` stamps the Z-Bon closing uses, on TestDb, against the stored rows read in SQL (on H2 over
 * the Exposed bridge the reference was the entity predicates the closing ran then: `ZBonServiceImpl`,
 * `DrawerCashDerivation.unclosedBills`, the first-period start of base's since-deleted `ZBonRepositoryImpl`; here each is
 * the same predicate as a plain SQL `WHERE`). The day is a tipped day sold through `BillService`, one sale reversed
 * through the Storno route, plus orders, cancellations, vouchers and redemptions placed on both sides of each window
 * bound. Each stamp is run on the record repository and every row's `zbon_id` read back in SQL. The promotion totals
 * reduced in Kotlin are compared with base's grouped `SUM` as SQL after a real closing.
 */
@DisplayName("The Z-Bon closing's ecr reads and stamps on TestDb")
@Tag("testdb")
class ClosingEcrReadsBridgeTest {
    private lateinit var db: TestDbScope
    private val fixture by lazy { ClosingTippedDay(db.seed, "closing-ecr-bridge", "CEB") }
    private val day = listOf(Sale("anna", "3.00"), Sale("anna", "2.00", byCard = true), Sale("bert", "4.00"))

    private val start = LocalDateTime(2030, 6, 1, 10, 0)
    private val end = LocalDateTime(2030, 6, 1, 22, 0)

    /** The instants each window case seeds: on, just inside and outside both bounds. */
    private val instants =
        listOf(
            LocalDateTime(2030, 6, 1, 9, 0),
            start,
            LocalDateTime(2030, 6, 1, 10, 0, 0, 1_000),
            LocalDateTime(2030, 6, 1, 15, 0),
            LocalDateTime(2030, 6, 1, 21, 59, 59, 999_999_000),
            end,
            LocalDateTime(2030, 6, 1, 23, 0),
        )

    private inline fun <reified T : Any, R> read(crossinline block: T.() -> R): R = db.seed.read { db.seed.repository<T>().block() }

    private inline fun <reified T : Any, R> write(crossinline block: T.() -> R): R = db.seed.write { db.seed.repository<T>().block() }

    @AfterEach
    fun resetBillNumberTracker() = BillNumberTracker.clearAll()

    @Test
    fun `every closing read equals the entity predicate`() =
        testDbApp(setupData = {
            db = it
            seed()
        }) { client, _ ->
            storno(client)
            val billStart =
                db.sql
                    .rows("SELECT start_time FROM bill ORDER BY id LIMIT 1 OFFSET 1")
                    .single()
                    .getValue("start_time")
                    .asLocalDateTime()!!
            for (bound in listOf(null, billStart, start)) {
                val expected =
                    if (bound == null) {
                        db.sql.longs("SELECT id FROM bill WHERE zbon_id IS NULL ORDER BY id")
                    } else {
                        db.sql.longs("SELECT id FROM bill WHERE zbon_id IS NULL AND start_time > ? ORDER BY id", bound)
                    }
                assertEquals(expected, read<BillRepository, _> { unclosedSince(bound) }.map { it.id }, "bills since $bound")
            }
            assertTrue(read<BillRepository, _> { unclosedSince(null) }.size >= 4, "the day's three sales and the Storno")

            val cancellations = read<CancellationRepository, _> { unclosedCreatedAfter(start) }
            assertEquals(db.sql.longs("SELECT id FROM cancellation WHERE zbon_id IS NULL AND created_at > ? ORDER BY id", start), cancellations.map { it.id })
            assertTrue(cancellations.size >= 4, "every instant after the start, training included")

            val orders = read<OrderRepository, _> { unlinkedIdsUpTo(end) }
            assertEquals(db.sql.longs("SELECT id FROM t_order WHERE zbon_id IS NULL AND order_time <= ? ORDER BY id", end), orders)
            assertTrue(orders.size >= 5)

            val vouchers = read<VoucherRepository, _> { unclosedIdsCreatedIn(start, end) }
            assertEquals(db.sql.longs("SELECT id FROM voucher WHERE zbon_id IS NULL AND created_at > ? AND created_at < ? ORDER BY id", start, end), vouchers)
            assertEquals(3, vouchers.size, "the three instants strictly inside the window")

            val redeems = read<VoucherRedeemRepository, _> { standingUnclosedIdsIn(start, end) }
            assertEquals(
                db.sql.longs(
                    "SELECT id FROM voucher_redeem WHERE zbon_id IS NULL AND reversed_by_bill_id IS NULL AND redeemed_at > ? AND redeemed_at < ? ORDER BY id",
                    start,
                    end,
                ),
                redeems,
            )
            assertEquals(2, redeems.size, "the standing ones strictly inside the window (the third is reversed)")

            val openSessions = read<TableSessionRepository, _> { openNonTraining() }
            val entityOpen =
                db.sql.longs(
                    "SELECT table_session_id FROM table_session WHERE (completed = FALSE OR end_time IS NULL) AND is_training = FALSE ORDER BY table_session_id",
                )
            assertEquals(entityOpen, openSessions.map { it.id })
            assertTrue(openSessions.isNotEmpty(), "the open table")
            assertEquals(
                db.sql.longs("SELECT table_session_id FROM table_session WHERE completed = TRUE AND zbon_id IS NULL ORDER BY table_session_id"),
                read<TableSessionRepository, _> { completedUnclosedIds() },
            )
            assertEquals(db.sql.long("SELECT min(table_session_id) FROM table_session"), read<TableSessionRepository, _> { first() }!!.id)

            val openTableIds =
                db.sql.longs(
                    "SELECT table_id FROM table_session WHERE table_session_id IN (${entityOpen.joinToString(",")}) ORDER BY table_session_id",
                )
            assertEquals(
                db.sql.longs(
                    "SELECT table_id FROM r_table WHERE current_table_session_id IS NOT NULL OR table_status <> ? OR table_id IN (${openTableIds.joinToString(
                        ",",
                    )}) ORDER BY table_id",
                    TableStatus.FREE,
                ),
                read<RTableRepository, _> { closingCandidateIds(openTableIds) },
            )
        }

    @Test
    fun `every closing stamp writes what the entity stamp writes`() =
        testDbApp(setupData = {
            db = it
            fixture.seed(day)
        }) { client, _ ->
            val closed = fixture.close(client)
            fixture.sell(Sale("bert", "1.00"))
            seedRows()
            storno(client)

            stamp(closed.id, "bill", "id", "bills") { ids -> write<BillRepository, _> { stampZBon(ids, closed.id) } }
            stamp(closed.id, "cancellation", "id", "cancellations") { ids -> write<CancellationRepository, _> { stampZBon(ids, closed.id) } }
            stamp(closed.id, "t_order", "id", "orders") { ids -> write<OrderRepository, _> { stampZBon(ids, closed.id) } }
            stamp(closed.id, "voucher", "id", "vouchers") { ids -> write<VoucherRepository, _> { stampZBon(ids, closed.id) } }
            stamp(closed.id, "voucher_redeem", "id", "redemptions") { ids -> write<VoucherRedeemRepository, _> { stampZBon(ids, closed.id) } }
            stamp(closed.id, "table_session", "table_session_id", "sessions") { ids -> write<TableSessionRepository, _> { stampZBon(ids, closed.id) } }

            // A stamp reads back through the record reads, after its commit.
            val voucherIds = db.sql.longs("SELECT id FROM voucher WHERE zbon_id IS NULL ORDER BY id")
            assertEquals(voucherIds.size, write<VoucherRepository, _> { stampZBon(voucherIds, closed.id) })
            val stored = db.sql.longs("SELECT id FROM voucher WHERE zbon_id = ? ORDER BY id", closed.id)
            assertTrue(stored.containsAll(voucherIds), "the stored rows hold every stamped voucher")
            assertEquals(stored, read<VoucherRepository, _> { byZBon(closed.id) }.map { it.id })
            val redeems = db.sql.longs("SELECT id FROM voucher_redeem WHERE zbon_id = ? ORDER BY id", closed.id)
            assertTrue(redeems.isNotEmpty(), "the redemption seeded into the closing")
            assertEquals(redeems, read<VoucherRedeemRepository, _> { byZBon(closed.id) }.map { it.id })
        }

    /**
     * The closing's promotion totals reduced in Kotlin ([ZBonPromotionTotals] over
     * [BillPromotionRepository.ofClosing]) equal base's grouped `SUM` (the statement of `ZBonServiceImpl`, as SQL) after
     * a real closing of a day with two promotions, one of them also granted on the sale the Storno reverses and on the
     * Storno itself (both excluded), and equal the `zbon_promotion_summary` rows that closing wrote.
     */
    @Test
    fun `the closing's promotion totals equal base's grouped SUM`() =
        testDbApp(setupData = {
            db = it
            fixture.seed(day)
        }) { client, _ ->
            val (happyHour, stammgast) = seedPromotions()
            storno(client)
            val (original, reversal) = db.sql.longs("SELECT id FROM bill ORDER BY id DESC LIMIT 2").let { it[1] to it[0] }
            assertEquals(original, db.sql.long("SELECT deleted_bill_id FROM bill WHERE id = ?", reversal), "the Storno reverses the latest sale")
            grant(original, stammgast, "9.9999")
            grant(reversal, happyHour, "8.8888")
            val closed = fixture.close(client)

            val base =
                db.sql
                    .rows(
                        """
                        SELECT p.id AS pid, p.name AS pname, p.discount_type AS ptype, count(bp.id) AS n, sum(bp.deducted_amount) AS total
                        FROM bill_promotion bp
                        JOIN promotion p ON p.id = bp.promotion_id
                        JOIN bill b ON b.id = bp.bill_id
                        WHERE b.zbon_id = ? AND b.is_training = FALSE AND b.deleting_reason IS NULL AND b.deleted_bill_id IS NULL
                        GROUP BY p.id, p.name, p.discount_type
                        ORDER BY p.id
                        """.trimIndent(),
                        closed.id,
                    ).map { row ->
                        ZBonPromotionTotals.Total(
                            promotionId = (row.getValue("pid") as Number).toLong(),
                            promotionName = row.getValue("pname") as String,
                            discountType = row.getValue("ptype") as String,
                            timesApplied = (row.getValue("n") as Number).toInt(),
                            totalDeducted = (row["total"] as BigDecimal?) ?: BigDecimal.ZERO,
                        )
                    }

            val rows = read<BillPromotionRepository, _> { ofClosing(closed.id) }
            val totals = ZBonPromotionTotals.of(rows)

            assertEquals(base, totals, "BigDecimal.equals: same value and scale")
            assertEquals(
                listOf(happyHour to "Happy Hour" to 2, stammgast to "Stammgast" to 2),
                totals.map { it.promotionId to it.promotionName to it.timesApplied },
                "the excluded grants on the reversed sale and the Storno do not count",
            )
            assertEquals(listOf("3.5801", "10.0001"), totals.map { it.totalDeducted.toPlainString() })
            val stored =
                db.sql
                    .promotionSummaryRows(closed.id)
                    .map { ZBonPromotionTotals.Total(it.promotionId, it.promotionName, it.discountType, it.timesApplied, it.totalDeducted) }
                    .sortedBy { it.promotionId }
            assertEquals(stored, totals, "the rows the closing wrote")
        }

    /**
     * Two promotions granted on the day's first two sales (the third is the one [storno] reverses): Happy Hour twice,
     * Stammgast twice, amounts at scale 4. Returns their ids.
     */
    private fun seedPromotions(): Pair<Long, Long> {
        val rows = db.fiscalRows
        val employee = firstBillEmployee()

        fun promotion(
            name: String,
            type: DiscountType,
        ) = rows.promotion(name, type, BigDecimal("10.0000"), PromotionScope.BILL_WIDE, validFrom = start, createdBy = employee, createdAt = start)
        val happyHour = promotion("Happy Hour", DiscountType.PERCENTAGE)
        val stammgast = promotion("Stammgast", DiscountType.FIXED_AMOUNT)
        val (first, second) = db.sql.longs("SELECT id FROM bill ORDER BY id LIMIT 2")
        grant(first, happyHour, "1.2345")
        grant(first, stammgast, "0.0001")
        grant(second, happyHour, "2.3456")
        grant(second, stammgast, "10.0000")
        return happyHour to stammgast
    }

    private fun grant(
        bill: Long,
        promotion: Long,
        amount: String,
    ) {
        val employee =
            db.sql
                .rows("SELECT employee_id FROM bill WHERE id = ?", bill)
                .single()
                .getValue("employee_id") as UUID
        db.fiscalRows.billPromotion(bill, promotion, BigDecimal(amount), employee, start)
    }

    private fun firstBillEmployee(): UUID =
        db.sql
            .rows("SELECT employee_id FROM bill ORDER BY id LIMIT 1")
            .single()
            .getValue("employee_id") as UUID

    /**
     * Stamps every other row of [table] (plus an unknown id and a repeat) through [record] and compares the count with
     * the rows that exist and every row's `zbon_id` with what it was before (the stamped rows now hold the closing).
     */
    private fun stamp(
        closingId: Long,
        table: String,
        idColumn: String,
        what: String,
        record: (List<Long>) -> Int,
    ) {
        val zBonColumn = "zbon_id"
        val before = zBonIds(table, idColumn)
        val all = before.keys.sorted()
        assertTrue(all.size >= 2, "$what: something to stamp")
        val ids = all.filterIndexed { i, _ -> i % 2 == 0 }.let { it + it.first() + (all.max() + 1000) }
        val stamped = ids.distinct().filter { it in before }
        val count = record(ids)
        val after = zBonIds(table, idColumn)
        assertEquals(stamped.size, count, "$what: rows stamped")
        assertEquals(before.mapValues { (id, old) -> if (id in stamped) closingId else old }, after, "$what: $zBonColumn of every row")
        assertTrue(stamped.isNotEmpty() && stamped.all { after[it] == closingId }, "$what: the stamp wrote")
    }

    private fun zBonIds(
        table: String,
        idColumn: String,
    ): Map<Long, Long?> =
        db.sql.rows("SELECT $idColumn AS id, zbon_id FROM $table").associate {
            (it.getValue("id") as Number).toLong() to
                (it["zbon_id"] as Number?)?.toLong()
        }

    private fun seed() {
        fixture.seed(day)
        fixture.leaveTableOpen()
        seedRows()
    }

    /**
     * Orders, cancellations, vouchers and redemptions at every instant of [instants]; a training order and
     * cancellation; a reversed redemption inside the window. When a closing exists (the stamp test seeds after one),
     * the last row of each table is placed in it; the read cases seed before any closing, so they see no closed row (the
     * ecr contract legs cover that rule on SQLite and PostgreSQL).
     */
    private fun seedRows() {
        val rows = db.fiscalRows
        val item = db.sql.rows("SELECT id, table_session_id FROM t_order_item ORDER BY id LIMIT 1").single()
        val itemId = (item.getValue("id") as Number).toLong()
        val sessionId = (item.getValue("table_session_id") as Number).toLong()
        val employee = firstBillEmployee()
        val payment = db.sql.long("SELECT min(id) FROM payment")
        val storno = db.sql.long("SELECT min(id) FROM bill")
        val tag = UUID.randomUUID().toString().take(6)
        instants.forEachIndexed { i, at ->
            rows.order("CEB-$tag-$i", employee, sessionId, OrderStatus.CONFIRMED, at, BigDecimal("1.0000"), isTraining = i == 3)
            rows.cancellation(itemId, employee, at, isTraining = i == 3)
            val voucher = rows.voucher(itemId, "CEB-$tag-$i", BigDecimal("10.00"), BigDecimal("10.00"), at)
            rows.voucherRedeem(
                payment,
                BigDecimal("1.00"),
                at,
                VoucherSourceType.INTERNAL,
                "CEB-$tag-$i",
                voucherId = voucher,
                reversedByBillId =
                    if (i ==
                        4
                    ) {
                        storno
                    } else {
                        null
                    },
            )
        }
        val closing = db.sql.rows("SELECT min(zbon_id) AS z FROM zbon").single()["z"] as Number? ?: return
        listOf("t_order", "cancellation", "voucher", "voucher_redeem").forEach { table ->
            val last = db.sql.long("SELECT max(id) FROM $table")
            db.seed.rows.update(table, mapOf("zbon_id" to closing.toLong()), mapOf("id" to last))
        }
    }

    /** Reverses the latest sale (one in no closing yet) through `DELETE /api/v1/bills/{id}` as `admin`. */
    private suspend fun storno(client: HttpClient) {
        val first = db.sql.long("SELECT max(id) FROM bill")
        val token = TestAuthHelper.loginAs(client, "admin", deviceId = "closing-ecr-bridge")
        val response = client.delete("/api/v1/bills/$first?reason=bridge") { bearerAuth(token) }
        assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
    }
}
