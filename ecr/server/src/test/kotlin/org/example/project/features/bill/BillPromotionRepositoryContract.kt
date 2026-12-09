package org.example.project.features.bill

import app.cash.sqldelight.db.QueryResult
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDateTime
import org.example.project.db.DatabaseEngine
import org.example.project.db.EcrTestSeeds
import org.example.project.features.bill.data.repository.BillPromotionRepositoryImpl
import org.example.project.features.bill.domain.models.BillPromotionRecord
import org.example.project.features.bill.domain.models.ClosingPromotionRow
import org.example.project.features.bill.domain.models.NewBillPromotion
import org.example.project.features.bill.domain.repository.BillPromotionRepository
import org.example.project.money.Decimal
import org.example.project.utils.toBigDecimal
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Behaviour [BillPromotionRepositoryImpl] must show on every engine; each call runs in the engine's write transaction.
 * The order case updates the first row after the others are inserted, so on PostgreSQL its row moves behind them in a
 * heap scan and only the ORDER BY can put the list right.
 */
abstract class BillPromotionRepositoryContract {
    abstract fun newEngine(): DatabaseEngine

    /** Cleanup that must run once the engine is closed (deleting a database file). */
    protected open fun afterEngineClosed() = Unit

    /** The repository whose [BillPromotionRepository.ofClosing] the closing cases run; the record implementation. */
    protected open fun closingRepository(engine: DatabaseEngine): BillPromotionRepository = BillPromotionRepositoryImpl(engine)

    /** Whether this leg's `SUM` over `deducted_amount` keeps the column scale (PostgreSQL `numeric`). */
    protected open val sumKeepsScale: Boolean = false

    protected lateinit var engine: DatabaseEngine
    private lateinit var repository: BillPromotionRepositoryImpl

    @BeforeEach
    fun setUpContract() {
        engine = newEngine()
        repository = BillPromotionRepositoryImpl(engine)
    }

    @AfterEach
    fun closeEngine() {
        engine.close()
        afterEngineClosed()
    }

    private fun <T> write(block: () -> T): T = runBlocking { engine.transactor.run(write = true, block = block) }

    @Test
    fun `byBill orders by id and names the promotion`() {
        val applier = UUID.randomUUID()
        val seeded =
            write {
                val driver = engine.driver
                EcrTestSeeds.employee(driver, applier)
                val session = EcrTestSeeds.tableSession(driver, EcrTestSeeds.rTable(driver, EcrTestSeeds.locationType(driver)), applier)
                val product = EcrTestSeeds.product(driver, EcrTestSeeds.productCategory(driver))
                EcrTestSeeds.vat(driver, "A")
                val line = EcrTestSeeds.orderItem(driver, session, product, "A")
                val itemPromotion = EcrTestSeeds.promotion(driver, product)
                val billWide = EcrTestSeeds.promotion(driver, product)
                driver.execute(null, "UPDATE promotion SET \"name\" = ? WHERE id = ?", 2) {
                    bindString(0, "5 % off the bill")
                    bindLong(1, billWide)
                }
                driver.execute(null, "UPDATE promotion SET \"name\" = ? WHERE id = ?", 2) {
                    bindString(0, "10 % on Schnitzel")
                    bindLong(1, itemPromotion)
                }
                val bill = EcrTestSeeds.bill(driver, session, applier)
                val other = EcrTestSeeds.bill(driver, session, applier)
                val first = EcrTestSeeds.billPromotion(driver, bill, itemPromotion, "2.0000", orderItemId = line, applier = applier)
                val second = EcrTestSeeds.billPromotion(driver, bill, billWide, "1.4400", applier = applier)
                val foreign = EcrTestSeeds.billPromotion(driver, other, billWide, "0.5000", applier = applier)
                // Moves the first row behind the others in a PostgreSQL heap scan.
                driver.execute(null, "UPDATE bill_promotion SET applied_at = ? WHERE id = ?", 2) {
                    bindString(0, "2030-11-02T18:45:12.123456")
                    bindLong(1, first)
                }
                Seeded(bill, other, line, itemPromotion, billWide, first, second, foreign)
            }

        val expected =
            listOf(
                BillPromotionRecord(
                    id = seeded.first,
                    billId = seeded.bill,
                    promotionId = seeded.itemPromotion,
                    promotionName = "10 % on Schnitzel",
                    orderItemId = seeded.line,
                    deductedAmount = Decimal.parse("2.0000"),
                    appliedBy = applier,
                    appliedAt = LocalDateTime(2030, 11, 2, 18, 45, 12, 123_456_000),
                ),
                BillPromotionRecord(
                    id = seeded.second,
                    billId = seeded.bill,
                    promotionId = seeded.billWide,
                    promotionName = "5 % off the bill",
                    orderItemId = null,
                    deductedAmount = Decimal.parse("1.4400"),
                    appliedBy = applier,
                    appliedAt = LocalDateTime(2030, 1, 1, 0, 0),
                ),
            )
        val rows = write { repository.byBill(seeded.bill) }
        assertEquals(expected, rows)
        assertEquals("1.4400", rows[1].deductedAmount.toPlainString(), "money comes at the column scale")

        val byBills = write { repository.byBills(listOf(seeded.other, seeded.bill, seeded.bill + seeded.other + 1000)) }
        assertEquals(expected, byBills.getValue(seeded.bill))
        assertEquals(listOf(seeded.foreign), byBills.getValue(seeded.other).map { it.id })
        assertEquals(emptyList(), byBills.getValue(seeded.bill + seeded.other + 1000))
        assertEquals(emptyMap(), write { repository.byBills(emptyList()) })
    }

    private class Seeded(
        val bill: Long,
        val other: Long,
        val line: Long,
        val itemPromotion: Long,
        val billWide: Long,
        val first: Long,
        val second: Long,
        val foreign: Long,
    )

    @Test
    fun `insert then setDeducted rewrites only the deduction`() {
        val applier = UUID.randomUUID()
        val (bill, promotion) =
            write {
                val driver = engine.driver
                EcrTestSeeds.employee(driver, applier)
                val session = EcrTestSeeds.tableSession(driver, EcrTestSeeds.rTable(driver, EcrTestSeeds.locationType(driver)), applier)
                val product = EcrTestSeeds.product(driver, EcrTestSeeds.productCategory(driver))
                EcrTestSeeds.bill(driver, session, applier) to EcrTestSeeds.promotion(driver, product)
            }
        val at = LocalDateTime(2030, 11, 4, 19, 0, 1, 500_000)

        val id = write { repository.insert(NewBillPromotion(bill, promotion, null, Decimal.parse("6"), applier, at)) }
        assertEquals(true, write { repository.setDeducted(id, Decimal.parse("4.5")) })
        assertEquals(false, write { repository.setDeducted(id + 1000, Decimal.parse("1")) }, "no such row")

        val row = write { repository.byBill(bill) }.single()
        assertEquals(id, row.id)
        assertEquals("4.5000", row.deductedAmount.toPlainString())
        assertEquals(listOf<Any?>(promotion, null, applier, at), listOf(row.promotionId, row.orderItemId, row.appliedBy, row.appliedAt))
    }

    @Test
    fun `ofClosing excludes training, cancelled originals and Stornos`() {
        val day = write { closingDay(amounts = listOf("1.2345", "2.0000", "0.0001")) }

        val rows = write { closingRepository(engine).ofClosing(day.zBon) }

        val expected =
            day.counted.map { (id, promotion, amount) ->
                val (name, type) = day.promotions.getValue(promotion)
                ClosingPromotionRow(id, promotion, name, type, Decimal.parse(amount))
            }
        assertEquals(expected, rows)
        assertEquals(listOf("1.2345", "2.0000", "0.0001"), rows.take(3).map { it.deductedAmount.toPlainString() }, "column scale")
        assertTrue(rows.none { it.billPromotionId in day.excluded }, "training, cancelled original, Storno, other closing, unclosed")
        assertEquals(emptyList(), write { closingRepository(engine).ofClosing(day.zBon + day.otherZBon + 1000) }, "unknown closing")
    }

    @Test
    fun `ofClosing is id-ordered`() {
        val day = write { closingDay(amounts = listOf("1.0000", "2.0000", "3.0000")) }
        // Moves the first counted row behind the others in a PostgreSQL heap scan.
        write {
            engine.driver.execute(null, "UPDATE bill_promotion SET applied_at = ? WHERE id = ?", 2) {
                bindString(0, "2030-11-02T18:45:12.123456")
                bindLong(1, day.counted.first().first)
            }
        }

        val ids = write { closingRepository(engine).ofClosing(day.zBon) }.map { it.billPromotionId }

        assertEquals(day.counted.map { it.first }.sorted(), ids)
    }

    /**
     * The closing's promotion totals reduced in Kotlin from [BillPromotionRepository.ofClosing] equal the engine's own
     * `SUM` grouped as the closing grouped it (by promotion id, name and discount type). The raw `SUM` lives in this
     * test only. On PostgreSQL `SUM(numeric(19,4))` keeps scale 4, so the comparison is [BigDecimal.equals]; on SQLite
     * the column has TEXT affinity and `SUM` returns a REAL, whose text carries no scale, so it is [BigDecimal.compareTo].
     */
    @Test
    fun `the Kotlin totals equal the engine's SUM grouped by promotion`() {
        val day =
            write {
                closingDay(
                    amounts = listOf("1.2345", "0.0001", "12.3456", "3.3333", "3.3333", "3.3334", "0.0005", "99.9995", "7.1000"),
                )
            }
        assertEquals(3, day.promotions.size)

        val kotlin =
            write { closingRepository(engine).ofClosing(day.zBon) }
                .groupBy { Triple(it.promotionId, it.promotionName, it.discountType) }
                .map { (key, rows) -> SqlTotal(key.first, rows.size.toLong(), rows.fold(BigDecimal.ZERO) { acc, r -> acc + r.deductedAmount.toBigDecimal() }) }
                .sortedBy { it.promotionId }
        val sql = write { engineSum(day.zBon) }

        assertEquals(sql.map { it.promotionId to it.count }, kotlin.map { it.promotionId to it.count })
        sql.zip(kotlin).forEach { (engineRow, kotlinRow) ->
            if (sumKeepsScale) {
                assertEquals(engineRow.sum, kotlinRow.sum, "promotion ${engineRow.promotionId}: same value and scale")
            } else {
                // SQLite's SUM is a REAL: its printed text may carry float noise, so it only has to agree within 1e-9.
                // The literal sums below are the authoritative check on this engine.
                val difference = (engineRow.sum - kotlinRow.sum).abs()
                assertTrue(difference < BigDecimal("1e-9"), "promotion ${engineRow.promotionId}: ${engineRow.sum} vs ${kotlinRow.sum}")
            }
        }
        assertEquals(listOf("13.5802", "10.0000", "107.1000"), kotlin.map { it.sum.toPlainString() })
    }

    private data class SqlTotal(
        val promotionId: Long,
        val count: Long,
        val sum: BigDecimal,
    )

    /** The engine's grouped `SUM` over the closing's counted promotions, by promotion id (test-only SQL). */
    private fun engineSum(zBon: Long): List<SqlTotal> =
        engine.driver
            .executeQuery(
                null,
                "SELECT promotion.id, COUNT(bill_promotion.id), SUM(bill_promotion.deducted_amount) FROM bill_promotion " +
                    "JOIN promotion ON promotion.id = bill_promotion.promotion_id JOIN bill ON bill.id = bill_promotion.bill_id " +
                    "WHERE bill.zbon_id = ? AND bill.is_training = FALSE AND bill.deleting_reason IS NULL AND bill.deleted_bill_id IS NULL " +
                    "GROUP BY promotion.id, promotion.\"name\", promotion.discount_type ORDER BY promotion.id",
                { cursor ->
                    val out = mutableListOf<SqlTotal>()
                    while (cursor.next().value) {
                        out += SqlTotal(cursor.getLong(0)!!, cursor.getLong(1)!!, BigDecimal(cursor.getString(2)!!))
                    }
                    QueryResult.Value(out)
                },
                1,
            ) { bindLong(0, zBon) }
            .value

    /**
     * Three promotions (distinct names and discount types) and three closing bills; [amounts] are spread over them as
     * bill `i % 3`, promotion `i / 3 % 3`. Every bill that must drop out (a training bill, a cancelled original, its
     * Storno, a bill of another closing, an unclosed bill) carries a promotion too. The ids of the counted rows are
     * inserted interleaved with the excluded ones.
     */
    private fun closingDay(amounts: List<String>): ClosingDay {
        val driver = engine.driver
        val applier = UUID.randomUUID()
        EcrTestSeeds.employee(driver, applier)
        val session = EcrTestSeeds.tableSession(driver, EcrTestSeeds.rTable(driver, EcrTestSeeds.locationType(driver)), applier)
        val product = EcrTestSeeds.product(driver, EcrTestSeeds.productCategory(driver))
        val zBon = EcrTestSeeds.zbon(driver)
        val otherZBon = EcrTestSeeds.zbon(driver)
        val promotions =
            listOf("Happy Hour" to "PERCENTAGE", "Punktekarte" to "FREE_ITEM", "Stammgast" to "FIXED_AMOUNT").associate { (name, type) ->
                val id = EcrTestSeeds.promotion(driver, product)
                driver.execute(null, "UPDATE promotion SET \"name\" = ?, discount_type = ? WHERE id = ?", 3) {
                    bindString(0, name)
                    bindString(1, type)
                    bindLong(2, id)
                }
                id to (name to type)
            }
        val promotionIds = promotions.keys.toList()
        val bills = (1..3).map { EcrTestSeeds.bill(driver, session, applier) }
        val training = EcrTestSeeds.bill(driver, session, applier)
        val original = EcrTestSeeds.bill(driver, session, applier)
        val storno = EcrTestSeeds.bill(driver, session, applier)
        val inOther = EcrTestSeeds.bill(driver, session, applier)
        val unclosed = EcrTestSeeds.bill(driver, session, applier)
        (bills + listOf(training, original, storno)).forEach { setZBon(it, zBon) }
        setZBon(inOther, otherZBon)
        driver.execute(null, "UPDATE bill SET is_training = ? WHERE id = ?", 2) {
            bindBoolean(0, true)
            bindLong(1, training)
        }
        driver.execute(null, "UPDATE bill SET deleting_reason = ? WHERE id = ?", 2) {
            bindString(0, "Storno")
            bindLong(1, original)
        }
        driver.execute(null, "UPDATE bill SET deleted_bill_id = ? WHERE id = ?", 2) {
            bindLong(0, original)
            bindLong(1, storno)
        }
        val excludedBills = listOf(training, original, storno, inOther, unclosed)
        val counted = mutableListOf<Triple<Long, Long, String>>()
        val excluded = mutableListOf<Long>()
        amounts.forEachIndexed { i, amount ->
            val promotion = promotionIds[i / 3 % 3]
            counted += Triple(EcrTestSeeds.billPromotion(driver, bills[i % 3], promotion, amount, applier = applier), promotion, amount)
            excluded += EcrTestSeeds.billPromotion(driver, excludedBills[i % excludedBills.size], promotion, "5.0000", applier = applier)
        }
        excludedBills.drop(amounts.size).forEach { bill ->
            excluded += EcrTestSeeds.billPromotion(driver, bill, promotionIds.first(), "5.0000", applier = applier)
        }
        return ClosingDay(zBon, otherZBon, promotions, counted, excluded)
    }

    private fun setZBon(
        bill: Long,
        zBon: Long,
    ) = engine.driver.execute(null, "UPDATE bill SET zbon_id = ? WHERE id = ?", 2) {
        bindLong(0, zBon)
        bindLong(1, bill)
    }

    private class ClosingDay(
        val zBon: Long,
        val otherZBon: Long,
        /** Promotion id to its (name, discount type). */
        val promotions: Map<Long, Pair<String, String>>,
        /** (bill_promotion id, promotion id, amount) of every counted row, in insertion order. */
        val counted: List<Triple<Long, Long, String>>,
        val excluded: List<Long>,
    )
}
