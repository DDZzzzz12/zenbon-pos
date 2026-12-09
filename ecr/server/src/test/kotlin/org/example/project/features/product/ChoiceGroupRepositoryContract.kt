package org.example.project.features.product

import app.cash.sqldelight.db.QueryResult
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDateTime
import org.example.project.db.DatabaseEngine
import org.example.project.db.DbErrorKind
import org.example.project.db.EcrTestSeeds
import org.example.project.features.product.data.repository.ChoiceGroupRepositoryImpl
import org.example.project.features.product.data.repository.ProductExtrasRepositoryImpl
import org.example.project.features.product.domain.models.ChoiceGroupChange
import org.example.project.features.product.domain.models.ChoiceGroupOptionRecord
import org.example.project.features.product.domain.models.ChoiceGroupRecord
import org.example.project.features.product.domain.models.NewChoiceGroupOption
import org.example.project.features.product.domain.models.ProductExtrasChange
import org.example.project.features.product.domain.repository.ChoiceGroupRepository
import org.example.project.features.product.domain.repository.ProductExtrasRepository
import org.example.project.money.Decimal
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Behaviour [ChoiceGroupRepositoryImpl] must show on every engine; each call runs in the engine's write transaction. */
abstract class ChoiceGroupRepositoryContract {
    abstract fun newEngine(): DatabaseEngine

    /** Cleanup that must run once the engine is closed (deleting a database file). */
    protected open fun afterEngineClosed() = Unit

    protected lateinit var engine: DatabaseEngine
    private lateinit var repository: ChoiceGroupRepository
    private lateinit var extras: ProductExtrasRepository

    /** The repositories' clock; tests move it to tell writes apart. */
    private var clock = LocalDateTime(2030, 1, 1, 10, 0, 0, 0)

    @BeforeEach
    fun setUpContract() {
        engine = newEngine()
        clock = LocalDateTime(2030, 1, 1, 10, 0, 0, 0)
        repository = ChoiceGroupRepositoryImpl(engine) { clock }
        extras = ProductExtrasRepositoryImpl(engine) { clock }
    }

    @AfterEach
    fun closeEngine() {
        engine.close()
        afterEngineClosed()
    }

    private fun <T> write(block: () -> T): T = runBlocking { engine.transactor.run(write = true, block = block) }

    private fun at(
        hour: Int,
        minute: Int = 0,
    ) {
        clock = LocalDateTime(2030, 1, 1, hour, minute, 0, 0)
    }

    private fun change(
        name: String = "G",
        minSelections: Int = 0,
        maxSelections: Int = 1,
        isActive: Boolean = true,
        enName: String? = null,
        chName: String? = null,
    ) = ChoiceGroupChange(name, enName, chName, minSelections, maxSelections, isActive)

    private fun group(
        name: String,
        minSelections: Int = 0,
        isActive: Boolean = true,
    ): ChoiceGroupRecord = write { repository.create(change(name, minSelections = minSelections, maxSelections = 3, isActive = isActive)) }

    private fun extra(
        name: String,
        isActive: Boolean = true,
    ): Int = write { extras.create(ProductExtrasChange(name, null, null, Decimal.parse("1.00"), isActive)).id }

    private fun option(
        optionId: Int,
        delta: String = "0",
        sortPosition: Int = 0,
        isDefault: Boolean = false,
    ) = NewChoiceGroupOption(optionId, Decimal.parse(delta), sortPosition, isDefault)

    private fun place(
        groupId: Int,
        vararg optionIds: Int,
    ) = write { repository.replaceOptions(groupId, optionIds.map { option(it) }) }

    private fun product(): Long =
        write {
            val category = EcrTestSeeds.productCategory(engine.driver)
            EcrTestSeeds.product(engine.driver, category)
        }

    /** Binds [groupId] to [productId] with raw SQL (`product_choice_group` is Task 4's table). */
    private fun link(
        productId: Long,
        groupId: Int,
    ) = write {
        engine.driver.execute(
            null,
            "INSERT INTO product_choice_group(product_id, group_id, sort_position, updated_at) VALUES (?, ?, 0, ?)",
            3,
        ) {
            bindLong(0, productId)
            bindLong(1, groupId.toLong())
            bindString(2, "2030-01-01T00:00:00.000000")
        }
    }

    private fun linkedGroupIds(productId: Long): List<Long> =
        write {
            engine.driver
                .executeQuery(
                    null,
                    "SELECT group_id FROM product_choice_group WHERE product_id = ? ORDER BY group_id",
                    { cursor ->
                        val ids = mutableListOf<Long>()
                        while (cursor.next().value) ids += requireNotNull(cursor.getLong(0))
                        QueryResult.Value(ids)
                    },
                    1,
                ) { bindLong(0, productId) }
                .value
        }

    @Test
    fun `create then findById returns every field`() {
        at(11, 30)
        val created =
            write { repository.create(change("Entrée", minSelections = 1, maxSelections = 2, enName = "Starter", chName = "前菜")) }
        val read = assertNotNull(write { repository.findById(created.id) })

        assertEquals(created, read)
        assertEquals("Entrée", read.name)
        assertEquals("Starter", read.enName)
        assertEquals("前菜", read.chName)
        assertEquals(1, read.minSelections)
        assertEquals(2, read.maxSelections)
        assertTrue(read.isActive)
        assertEquals(clock, read.updatedAt)
        assertNull(write { repository.findById(9_999) })
    }

    /**
     * Rows are updated out of id order so a heap scan (PostgreSQL) would return them reordered; SQLite
     * scans by rowid, where this cannot reorder, and passes on the id order alone.
     */
    @Test
    fun `list hides inactive groups unless asked and orders by id`() {
        val first = group("B")
        val second = group("A")
        val third = group("C")
        write { repository.update(first.id, change("B2")) }
        write { repository.update(second.id, change("A", isActive = false)) }

        assertEquals(listOf(first.id, third.id), write { repository.list(false) }.map { it.id })
        assertEquals(listOf(first.id, second.id, third.id), write { repository.list(true) }.map { it.id })
    }

    @Test
    fun `findByIds returns the known ids, ignores unknown ones and an empty set answers empty`() {
        val a = group("A")
        val b = group("B")
        group("C")

        val found = write { repository.findByIds(listOf(b.id, 9_999, a.id)) }
        assertEquals(setOf(a.id, b.id), found.keys)
        assertEquals("B", found.getValue(b.id).name)
        assertEquals(emptyMap(), write { repository.findByIds(emptySet()) })
    }

    @Test
    fun `update writes every field and stamps updated_at, an unknown id is null`() {
        val created = group("Old")
        at(12)
        val updated =
            assertNotNull(
                write {
                    repository.update(
                        created.id,
                        change("New", minSelections = 1, maxSelections = 3, isActive = false, enName = "En", chName = "中文"),
                    )
                },
            )

        assertEquals(
            ChoiceGroupRecord(created.id, "New", "En", "中文", 1, 3, false, LocalDateTime(2030, 1, 1, 12, 0, 0, 0)),
            updated,
        )
        assertEquals(updated, write { repository.findById(created.id) })
        assertNull(write { repository.update(9_999, change()) })
    }

    @Test
    fun `softDelete deactivates the group and stamps it, an unknown id is false`() {
        val created = group("To Delete")
        at(13)
        assertTrue(write { repository.softDelete(created.id) })

        val read = assertNotNull(write { repository.findById(created.id) })
        assertFalse(read.isActive)
        assertEquals("To Delete", read.name)
        assertEquals(LocalDateTime(2030, 1, 1, 13, 0, 0, 0), read.updatedAt)
        assertFalse(write { repository.softDelete(9_999) })
    }

    @Test
    fun `softDelete unbinds the group from every product and leaves other groups' links`() {
        val first = product()
        val second = product()
        val deleted = group("Deleted")
        val kept = group("Kept")
        link(first, deleted.id)
        link(first, kept.id)
        link(second, deleted.id)

        write { repository.softDelete(deleted.id) }

        assertEquals(listOf(kept.id.toLong()), linkedGroupIds(first))
        assertEquals(emptyList(), linkedGroupIds(second))
    }

    @Test
    fun `replaceOptions round-trips every field at scale 4, a negative delta is kept`() {
        val g = group("Size")
        val small = extra("Small")
        val large = extra("Large")
        at(14)
        write {
            repository.replaceOptions(
                g.id,
                listOf(option(small, "-0.5000", sortPosition = 0, isDefault = true), option(large, "2.5", sortPosition = 1)),
            )
        }

        val stamp = LocalDateTime(2030, 1, 1, 14, 0, 0, 0)
        val options = write { repository.options(g.id) }
        assertEquals(
            listOf(
                ChoiceGroupOptionRecord(g.id, small, Decimal.parse("-0.5000"), 0, true, stamp),
                ChoiceGroupOptionRecord(g.id, large, Decimal.parse("2.5000"), 1, false, stamp),
            ),
            options,
        )
        assertEquals(listOf("-0.5000", "2.5000"), options.map { it.priceDelta.toPlainString() })
    }

    @Test
    fun `replaceOptions clears previous options`() {
        val g = group("Drinks")
        val cola = extra("Cola")
        val water = extra("Water")
        write { repository.replaceOptions(g.id, listOf(option(cola), option(water, sortPosition = 1))) }

        write { repository.replaceOptions(g.id, listOf(option(water, "0.2", isDefault = true))) }

        val options = write { repository.options(g.id) }
        assertEquals(listOf(water), options.map { it.optionId })
        assertEquals("0.2000", options.single().priceDelta.toPlainString())
        write { repository.replaceOptions(g.id, emptyList()) }
        assertEquals(emptyList(), write { repository.options(g.id) })
    }

    /**
     * Placed as (sort 1, third), (sort 0, second), (sort 1, first): the two sort-1 placements are inserted
     * against option-id order, so only the `option_id` tie-break yields second, first, third.
     */
    @Test
    fun `options come back by sort_position, then option_id`() {
        val first = extra("E1")
        val second = extra("E2")
        val third = extra("E3")
        val g = group("Ordered")
        write {
            repository.replaceOptions(
                g.id,
                listOf(option(third, sortPosition = 1), option(second, sortPosition = 0), option(first, sortPosition = 1)),
            )
        }

        assertEquals(listOf(second, first, third), write { repository.options(g.id) }.map { it.optionId })
        assertEquals(listOf(second, first, third), write { repository.optionsOf(listOf(g.id)) }.getValue(g.id).map { it.optionId })
    }

    @Test
    fun `optionsOf groups by group and ignores unknown ids`() {
        val a = extra("A")
        val b = extra("B")
        val one = group("One")
        val two = group("Two")
        val empty = group("Empty")
        write { repository.replaceOptions(two.id, listOf(option(b, sortPosition = 0), option(a, sortPosition = 1))) }
        write { repository.replaceOptions(one.id, listOf(option(a))) }

        val byGroup = write { repository.optionsOf(listOf(two.id, 9_999, one.id, empty.id)) }

        assertEquals(setOf(one.id, two.id), byGroup.keys)
        assertEquals(listOf(a), byGroup.getValue(one.id).map { it.optionId })
        assertEquals(listOf(b, a), byGroup.getValue(two.id).map { it.optionId })
        assertTrue(byGroup.getValue(two.id).all { it.groupId == two.id })
        assertEquals(emptyMap(), write { repository.optionsOf(emptyList()) })
    }

    /**
     * Groups are created against name order, two share a name ("Alpha") and the lower-case "beta" sorts
     * after "Zeta" in code-point order (today's Kotlin `sortedBy`), which a collating `ORDER BY` would not.
     */
    @Test
    fun `groupsBrokenByWithdrawingOption finds active required groups left short, ordered by name then id`() {
        val a = extra("A")
        val b = extra("B")
        val inactiveExtra = extra("X", isActive = false)
        val unplaced = extra("U")

        val zeta = group("Zeta", minSelections = 1).also { place(it.id, a) }
        group("Both", minSelections = 1).also { place(it.id, a, b) }
        group("Inactive", minSelections = 1, isActive = false).also { place(it.id, a) }
        group("Optional", minSelections = 0).also { place(it.id, a) }
        val alphaFirst = group("Alpha", minSelections = 1).also { place(it.id, a, inactiveExtra) }
        val alphaSecond = group("Alpha", minSelections = 1).also { place(it.id, a) }
        val beta = group("beta", minSelections = 1).also { place(it.id, a) }
        write { repository.update(alphaFirst.id, change("Alpha", minSelections = 1, maxSelections = 3)) }

        assertEquals(
            listOf(alphaFirst.id, alphaSecond.id, zeta.id, beta.id),
            write { repository.groupsBrokenByWithdrawingOption(a) }.map { it.id },
        )
        assertEquals(emptyList(), write { repository.groupsBrokenByWithdrawingOption(b) })
        assertEquals(emptyList(), write { repository.groupsBrokenByWithdrawingOption(unplaced) })
    }

    @Test
    fun `touchGroupsContainingOption stamps exactly the placing groups and returns their ids ascending`() {
        val a = extra("A")
        val other = extra("O")
        val first = group("First")
        val second = group("Second")
        val untouched = group("Untouched")
        place(second.id, a)
        place(first.id, a, other)
        place(untouched.id, other)
        at(15)

        assertEquals(listOf(first.id, second.id), write { repository.touchGroupsContainingOption(a) })

        val stamp = LocalDateTime(2030, 1, 1, 15, 0, 0, 0)
        assertEquals(stamp, write { repository.findById(first.id) }?.updatedAt)
        assertEquals(stamp, write { repository.findById(second.id) }?.updatedAt)
        assertEquals(LocalDateTime(2030, 1, 1, 10, 0, 0, 0), write { repository.findById(untouched.id) }?.updatedAt)
        val unplaced = extra("None")
        assertEquals(emptyList(), write { repository.touchGroupsContainingOption(unplaced) })
    }

    /**
     * Inserted out of timestamp order (the clock runs backwards), B and C tie on `updated_at` and B is
     * rewritten after C so its heap tuple moves behind C: only `ORDER BY updated_at, id` yields B, C, A, F.
     */
    @Test
    fun `updatedAfter is strict, includes soft deletes and orders by updated_at then id`() {
        at(12)
        val a = group("A")
        at(11)
        val b = group("B")
        val c = group("C")
        at(10)
        group("D at since")
        at(9)
        group("E before since")
        at(11)
        write { repository.update(b.id, change("B2")) }
        at(13)
        val deleted = group("F").also { write { repository.softDelete(it.id) } }

        val since = LocalDateTime(2030, 1, 1, 10, 0, 0, 0)
        assertEquals(listOf(b.id, c.id, a.id, deleted.id), write { repository.updatedAfter(since) }.map { it.id })
    }

    @Test
    fun `an unknown option id in replaceOptions is a foreign key violation`() {
        val g = group("FK")
        val failure = assertFailsWith<Throwable> { write { repository.replaceOptions(g.id, listOf(option(9_999))) } }
        assertEquals(DbErrorKind.FOREIGN_KEY_VIOLATION, engine.errors.kindOf(failure))
    }
}
