package org.example.project.features.promotion

import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.enums.promotion.DiscountType
import org.example.project.core.domain.enums.promotion.PromotionScope
import org.example.project.db.DatabaseEngine
import org.example.project.db.DbErrorKind
import org.example.project.db.EcrTestSeeds
import org.example.project.features.promotion.data.repository.PromotionRepositoryImpl
import org.example.project.features.promotion.domain.models.PromotionChange
import org.example.project.features.promotion.domain.models.PromotionRecord
import org.example.project.features.promotion.domain.repository.PromotionRepository
import org.example.project.money.Decimal
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Behaviour [PromotionRepositoryImpl] must show on every engine; each call runs in the engine's write transaction. */
abstract class PromotionRepositoryContract {
    abstract fun newEngine(): DatabaseEngine

    /** Cleanup that must run once the engine is closed (deleting a database file). */
    protected open fun afterEngineClosed() = Unit

    protected lateinit var engine: DatabaseEngine
    private lateinit var repository: PromotionRepository
    private lateinit var creator: UUID

    /** The repository's clock; tests move it to tell writes apart. */
    private val start = LocalDateTime(2030, 1, 1, 10, 0, 0, 0)
    private var clock = start

    @BeforeEach
    fun setUpContract() {
        engine = newEngine()
        clock = start
        repository = PromotionRepositoryImpl(engine) { clock }
        creator = write { EcrTestSeeds.employee(engine.driver, UUID.randomUUID()) }
    }

    @AfterEach
    fun closeEngine() {
        engine.close()
        afterEngineClosed()
    }

    private fun <T> write(block: () -> T): T = runBlocking { engine.transactor.run(write = true, block = block) }

    private fun change(
        name: String = "Promo",
        discountValue: String = "10",
        targetProductId: Long? = null,
        validFrom: LocalDateTime = start.minusHours(1),
        validUntil: LocalDateTime? = null,
        isActive: Boolean = true,
    ) = PromotionChange(
        name = name,
        description = null,
        discountType = DiscountType.PERCENTAGE,
        discountValue = Decimal.parse(discountValue),
        scope = if (targetProductId == null) PromotionScope.BILL_WIDE else PromotionScope.ITEM_SPECIFIC,
        targetProductId = targetProductId,
        isMultiUse = false,
        combinable = true,
        validFrom = validFrom,
        validUntil = validUntil,
        isActive = isActive,
    )

    private fun add(change: PromotionChange = change()): PromotionRecord = write { repository.create(change, creator) }

    private fun LocalDateTime.minusHours(hours: Int) = LocalDateTime(year, monthNumber, dayOfMonth, hour - hours, minute, second, nanosecond)

    private fun LocalDateTime.plusHours(hours: Int) = LocalDateTime(year, monthNumber, dayOfMonth, hour + hours, minute, second, nanosecond)

    @Test
    fun `create then findById returns every field`() {
        val product = write { EcrTestSeeds.product(engine.driver, EcrTestSeeds.productCategory(engine.driver)) }
        val created =
            add(
                PromotionChange(
                    name = "Happy hour",
                    description = "Two for one",
                    discountType = DiscountType.FIXED_AMOUNT,
                    discountValue = Decimal.parse("10.5"),
                    scope = PromotionScope.ITEM_SPECIFIC,
                    targetProductId = product,
                    isMultiUse = true,
                    combinable = false,
                    validFrom = LocalDateTime(2030, 1, 1, 9, 0, 0, 123_000),
                    validUntil = LocalDateTime(2030, 2, 1, 9, 0, 0, 0),
                    isActive = true,
                ),
            )
        val read = assertNotNull(write { repository.findById(created.id) })

        assertEquals(created, read)
        assertEquals("Happy hour", read.name)
        assertEquals("Two for one", read.description)
        assertEquals(DiscountType.FIXED_AMOUNT, read.discountType)
        assertEquals("10.5000", read.discountValue.toPlainString())
        assertTrue(read.discountValue.compareTo(Decimal.parse("10.5")) == 0)
        assertEquals(PromotionScope.ITEM_SPECIFIC, read.scope)
        assertEquals(product, read.targetProductId)
        assertTrue(read.targetProductName!!.startsWith("P"))
        assertTrue(read.isMultiUse)
        assertFalse(read.combinable)
        assertEquals(LocalDateTime(2030, 1, 1, 9, 0, 0, 123_000), read.validFrom)
        assertEquals(LocalDateTime(2030, 2, 1, 9, 0, 0, 0), read.validUntil)
        assertTrue(read.isActive)
        assertEquals(creator, read.createdBy)
        assertEquals(clock, read.createdAt)
        assertNull(write { repository.findById(9_999) })
    }

    @Test
    fun `a promotion without a target product has no target name`() {
        val read = add()
        assertNull(read.targetProductId)
        assertNull(read.targetProductName)
    }

    /**
     * The first row is rewritten after the second is inserted, so a heap scan (PostgreSQL) would return
     * them reordered; SQLite scans by rowid, where this cannot reorder, and passes on the id order alone.
     */
    @Test
    fun `list orders by id`() {
        val first = add(change("B"))
        val second = add(change("A"))
        val third = add(change("C"))
        write { repository.update(first.id, change("B2")) }

        assertEquals(listOf(first.id, second.id, third.id), write { repository.list() }.map { it.id })
    }

    @Test
    fun `active orders by id`() {
        val first = add(change("B"))
        val second = add(change("A"))
        write { repository.update(first.id, change("B2")) }

        assertEquals(listOf(first.id, second.id), write { repository.active() }.map { it.id })
    }

    @Test
    fun `active honours the window inclusively`() {
        val now = clock
        val fromNow = add(change("from now", validFrom = now))
        val untilNow = add(change("until now", validUntil = now))
        val justExpired = add(change("expired a microsecond ago", validUntil = LocalDateTime(2030, 1, 1, 9, 59, 59, 999_999_000)))
        add(change("future", validFrom = LocalDateTime(2030, 1, 1, 10, 0, 0, 1_000)))
        add(change("inactive", isActive = false))
        val open = add(change("open ended"))

        assertEquals(listOf(fromNow.id, untilNow.id, open.id), write { repository.active() }.map { it.id })
        assertEquals(6, write { repository.list() }.size)
        assertNotNull(justExpired)
    }

    @Test
    fun `update writes the change whole, an unknown id is null`() {
        val product = write { EcrTestSeeds.product(engine.driver, EcrTestSeeds.productCategory(engine.driver)) }
        val created = add(change("Old", "5"))
        val replacement =
            PromotionChange(
                name = "New",
                description = "Why",
                discountType = DiscountType.FIXED_AMOUNT,
                discountValue = Decimal.parse("2.25"),
                scope = PromotionScope.ITEM_SPECIFIC,
                targetProductId = product,
                isMultiUse = true,
                combinable = false,
                validFrom = start.plusHours(1),
                validUntil = start.plusHours(5),
                isActive = false,
            )
        clock = start.plusHours(2)
        val updated = assertNotNull(write { repository.update(created.id, replacement) })

        assertEquals("New", updated.name)
        assertEquals("Why", updated.description)
        assertEquals(DiscountType.FIXED_AMOUNT, updated.discountType)
        assertEquals("2.2500", updated.discountValue.toPlainString())
        assertEquals(PromotionScope.ITEM_SPECIFIC, updated.scope)
        assertEquals(product, updated.targetProductId)
        assertNotNull(updated.targetProductName)
        assertTrue(updated.isMultiUse)
        assertFalse(updated.combinable)
        assertEquals(start.plusHours(1), updated.validFrom)
        assertEquals(start.plusHours(5), updated.validUntil)
        assertFalse(updated.isActive)
        // created_by and created_at are not editable.
        assertEquals(creator, updated.createdBy)
        assertEquals(start, updated.createdAt)
        assertEquals(updated, write { repository.findById(created.id) })
        assertNull(write { repository.update(9_999, change()) })
    }

    @Test
    fun `deactivate keeps the row, an unknown id is false`() {
        val created = add(change("T"))
        assertTrue(write { repository.deactivate(created.id) })

        val read = assertNotNull(write { repository.findById(created.id) })
        assertFalse(read.isActive)
        assertEquals("T", read.name)
        assertEquals(emptyList(), write { repository.active() })
        assertFalse(write { repository.deactivate(9_999) })
    }

    @Test
    fun `usage counts rows and sums exactly`() {
        val promotion = add()
        val other = add(change("Other"))
        val bill =
            write {
                val table = EcrTestSeeds.rTable(engine.driver, EcrTestSeeds.locationType(engine.driver))
                EcrTestSeeds.bill(engine.driver, EcrTestSeeds.tableSession(engine.driver, table, creator), creator)
            }
        assertEquals(0L, write { repository.usage(promotion.id) }.timesUsed)
        assertTrue(write { repository.usage(promotion.id) }.totalDeducted.compareTo(Decimal.ZERO) == 0)

        write {
            EcrTestSeeds.billPromotion(engine.driver, bill, promotion.id, "0.1000")
            EcrTestSeeds.billPromotion(engine.driver, bill, promotion.id, "0.2000")
            EcrTestSeeds.billPromotion(engine.driver, bill, other.id, "5.0000")
        }

        val usage = write { repository.usage(promotion.id) }
        assertEquals(2L, usage.timesUsed)
        assertTrue(usage.totalDeducted.compareTo(Decimal.parse("0.3")) == 0, "0.1 + 0.2 must be exactly 0.3, was ${usage.totalDeducted}")
    }

    @Test
    fun `an unknown target product is a foreign key violation`() {
        val failure = assertFailsWith<Throwable> { add(change(targetProductId = 9_999)) }
        assertEquals(DbErrorKind.FOREIGN_KEY_VIOLATION, engine.errors.kindOf(failure))
    }

    @Test
    fun `findByIds keys the known promotions by id`() {
        val first = add()
        val second = add()

        val found = write { repository.findByIds(listOf(second.id, first.id, second.id, first.id + 1000)) }

        assertEquals(mapOf(first.id to first, second.id to second), found, "unknown ids are left out, repeats once")
        assertEquals(emptyMap(), write { repository.findByIds(emptyList()) })
    }
}
