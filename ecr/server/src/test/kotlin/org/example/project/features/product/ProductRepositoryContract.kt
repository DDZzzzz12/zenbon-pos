package org.example.project.features.product

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlCursor
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.db.SqlPreparedStatement
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.enums.product.ProductType
import org.example.project.db.DatabaseEngine
import org.example.project.db.DbErrorKind
import org.example.project.db.EcrTestSeeds
import org.example.project.ecr.db.ProductCategoryRepositoryImpl
import org.example.project.features.product.data.repository.ChoiceGroupRepositoryImpl
import org.example.project.features.product.data.repository.ProductExtrasRepositoryImpl
import org.example.project.features.product.data.repository.ProductRepositoryImpl
import org.example.project.features.product.domain.models.ChoiceGroupChange
import org.example.project.features.product.domain.models.ProductChange
import org.example.project.features.product.domain.models.ProductExtrasChange
import org.example.project.features.product.domain.models.ProductRecord
import org.example.project.features.product.domain.repository.ProductRepository
import org.example.project.money.Decimal
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Behaviour [ProductRepositoryImpl] must show on every engine; each call runs in the engine's write transaction. */
abstract class ProductRepositoryContract {
    abstract fun newEngine(): DatabaseEngine

    /** Cleanup that must run once the engine is closed (deleting a database file). */
    protected open fun afterEngineClosed() = Unit

    protected lateinit var engine: DatabaseEngine
    private lateinit var repository: ProductRepository

    /** The repository's clock; tests move it to tell writes apart. */
    private var clock = LocalDateTime(2030, 1, 1, 10, 0, 0, 0)

    @BeforeEach
    fun setUpContract() {
        engine = newEngine()
        clock = LocalDateTime(2030, 1, 1, 10, 0, 0, 0)
        repository = ProductRepositoryImpl(engine) { clock }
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

    private fun category(): Int = write { EcrTestSeeds.productCategory(engine.driver).toInt() }

    private fun categoryName(id: Int): String = write { requireNotNull(ProductCategoryRepositoryImpl(engine).byId(id)).name }

    private fun change(
        number: String,
        categoryId: Int,
        name: String = "Name $number",
        price: String = "1.00",
        isActive: Boolean = true,
        productType: ProductType = ProductType.FOOD,
        pfandTypeId: Long? = null,
    ) = ProductChange(
        productNumber = number,
        name = name,
        enName = null,
        chName = null,
        description = null,
        price = Decimal.parse(price),
        categoryId = categoryId,
        productType = productType,
        isActive = isActive,
        allowCustomPrice = false,
        imageUrl = null,
        pfandTypeId = pfandTypeId,
    )

    private fun add(
        number: String,
        categoryId: Int,
        name: String = "Name $number",
        isActive: Boolean = true,
        productType: ProductType = ProductType.FOOD,
    ): ProductRecord = write { repository.create(change(number, categoryId, name, isActive = isActive, productType = productType)) }

    /** Rewrites [product] unchanged but for its name: moves its PostgreSQL heap tuple behind later rows. */
    private fun rewrite(product: ProductRecord) =
        write { repository.update(product.id, change(product.productNumber, product.categoryId, name = product.name + "'")) }

    private fun count(
        sql: String,
        id: Long,
    ): Long =
        write {
            engine.driver
                .executeQuery(null, sql, { cursor ->
                    cursor.next()
                    QueryResult.Value(requireNotNull(cursor.getLong(0)))
                }, 1) { bindLong(0, id) }
                .value
        }

    private fun exec(
        sql: String,
        vararg ids: Long,
    ) = write {
        engine.driver.execute(null, sql, ids.size) { ids.forEachIndexed { index, id -> bindLong(index, id) } }
    }

    @Test
    fun `create then findById returns every field`() {
        at(11, 30)
        val categoryId = category()
        val pfandTypeId = write { EcrTestSeeds.pfandType(engine.driver) }
        val pfandName = write { requireNotNull(pfandName(pfandTypeId)) }
        val created =
            write {
                repository.create(
                    ProductChange(
                        productNumber = "COLA",
                        name = "Cola",
                        enName = "Coke",
                        chName = "可乐",
                        description = "0.33 l",
                        price = Decimal.parse("9.99"),
                        categoryId = categoryId,
                        productType = ProductType.DRINKS,
                        isActive = true,
                        allowCustomPrice = true,
                        imageUrl = "api/products/images/cola.png",
                        pfandTypeId = pfandTypeId,
                    ),
                )
            }
        val read = assertNotNull(write { repository.findById(created.id) })

        assertEquals(created, read)
        assertEquals("COLA", read.productNumber)
        assertEquals("Cola", read.name)
        assertEquals("Coke", read.enName)
        assertEquals("可乐", read.chName)
        assertEquals("0.33 l", read.description)
        assertEquals("9.9900", read.price.toPlainString())
        assertTrue(read.price.compareTo(Decimal.parse("9.99")) == 0)
        assertEquals(categoryId, read.categoryId)
        assertEquals(categoryName(categoryId), read.categoryName)
        assertEquals(ProductType.DRINKS, read.productType)
        assertNull(read.code)
        assertTrue(read.isActive)
        assertEquals(clock, read.updatedAt)
        assertFalse(read.isDeposit)
        assertFalse(read.isDepositReturn)
        assertTrue(read.allowCustomPrice)
        assertEquals("api/products/images/cola.png", read.imageUrl)
        assertEquals(pfandTypeId, read.pfandTypeId)
        assertEquals(pfandName, read.pfandTypeName)

        val unlinked = add("PLAIN", categoryId)
        assertNull(unlinked.pfandTypeId)
        assertNull(unlinked.pfandTypeName)
        assertNull(write { repository.findById(9_999) })
    }

    @Test
    fun `findByIds reads past 500 ids in chunks, keyed by id`() {
        val categoryId = category().toLong()
        val products = write { (1..1_001).map { EcrTestSeeds.product(engine.driver, categoryId) } }

        val queries = AtomicInteger()
        val counting = ProductRepositoryImpl(countingQueries(queries)) { clock }

        val read = write { counting.findByIds(products.reversed() + products.take(3) + 9_999_999L) }

        assertEquals(products.toSet(), read.keys)
        assertTrue(read.all { (id, product) -> product.id == id })
        assertEquals(3, queries.get(), "1002 distinct ids in chunks of 500")
        assertEquals(emptyMap(), write { counting.findByIds(emptyList()) })
        assertEquals(3, queries.get(), "an empty set runs no query")
    }

    /** [engine] with a driver that counts the queries it runs into [count]. */
    private fun countingQueries(count: AtomicInteger): DatabaseEngine {
        val real = engine.driver
        val driver =
            object : SqlDriver by real {
                override fun <R> executeQuery(
                    identifier: Int?,
                    sql: String,
                    mapper: (SqlCursor) -> QueryResult<R>,
                    parameters: Int,
                    binders: (SqlPreparedStatement.() -> Unit)?,
                ): QueryResult<R> {
                    count.incrementAndGet()
                    return real.executeQuery(identifier, sql, mapper, parameters, binders)
                }
            }
        return object : DatabaseEngine by engine {
            override val driver: SqlDriver = driver
        }
    }

    @Test
    fun `a duplicate product number is a unique violation, numberTaken and findByNumber see it`() {
        val categoryId = category()
        val first = add("DUP", categoryId)

        val failure = assertFailsWith<Throwable> { write { repository.create(change("DUP", categoryId)) } }
        assertEquals(DbErrorKind.UNIQUE_VIOLATION, engine.errors.kindOf(failure))

        assertTrue(write { repository.numberTaken("DUP") })
        assertFalse(write { repository.numberTaken("OTHER") })
        assertFalse(write { repository.numberTaken("DUP", excludeId = first.id) })
        val second = add("SECOND", categoryId)
        assertTrue(write { repository.numberTaken("DUP", excludeId = second.id) })

        assertEquals(first.id, write { repository.findByNumber("DUP") }?.id)
        assertNull(write { repository.findByNumber("dup") })
    }

    /**
     * The later-inserted product sits in the lower category, and the first product is rewritten after the
     * second (its PostgreSQL heap tuple moves behind it): only `ORDER BY category_id, id` yields this order.
     */
    @Test
    fun `list pages in category_id, id order`() {
        val lower = category()
        val higher = category()
        val first = add("L1", higher)
        val second = add("L2", higher)
        val third = add("L3", lower)
        rewrite(first)

        val all = listOf(third.id, first.id, second.id)
        assertEquals(all, write { repository.list(null, 0, null) }.map { it.id })
        assertEquals(listOf(first.id, second.id), write { repository.list(2, 1, null) }.map { it.id })
        assertEquals(listOf(second.id), write { repository.list(null, 2, null) }.map { it.id })
        assertEquals(listOf(third.id), write { repository.list(1, 0, null) }.map { it.id })
    }

    @Test
    fun `list filters by active when asked`() {
        val categoryId = category()
        val active = add("A1", categoryId)
        val inactive = add("A2", categoryId, isActive = false)
        val alsoActive = add("A3", categoryId)

        assertEquals(listOf(active.id, alsoActive.id), write { repository.list(null, 0, true) }.map { it.id })
        assertEquals(listOf(inactive.id), write { repository.list(null, 0, false) }.map { it.id })
        assertEquals(listOf(alsoActive.id), write { repository.list(1, 1, true) }.map { it.id })
    }

    /**
     * The first product is rewritten after the second so a heap scan (PostgreSQL) would return them
     * reordered; SQLite scans by rowid, where this cannot reorder, and passes on the id order alone.
     */
    @Test
    fun `listByCategory pages by id and keeps to its category`() {
        val categoryId = category()
        val other = category()
        val first = add("C1", categoryId)
        add("OTHER", other)
        val second = add("C2", categoryId, isActive = false)
        val third = add("C3", categoryId)
        rewrite(first)

        assertEquals(listOf(first.id, second.id, third.id), write { repository.listByCategory(categoryId, null, 0) }.map { it.id })
        assertEquals(listOf(second.id), write { repository.listByCategory(categoryId, 1, 1) }.map { it.id })
        assertEquals(listOf(third.id), write { repository.listByCategory(categoryId, null, 2) }.map { it.id })
    }

    /**
     * The name-only matches get the lower ids, so the tier order is not the id order; the first number
     * match is rewritten after the others, so a heap scan would reorder its tier on PostgreSQL. A product
     * matching on both number and name appears once, in the number tier.
     */
    @Test
    fun `search returns number matches before name matches, each by id`() {
        val categoryId = category()
        val nameOnly1 = add("ZZ-1", categoryId, name = "Tier one")
        val nameOnly2 = add("ZZ-2", categoryId, name = "Tier two")
        add("NOPE", categoryId, name = "Unrelated")
        val number1 = add("TIER-1", categoryId, name = "Alpha")
        val number2 = add("TIER-2", categoryId, name = "Beta")
        val both = add("TIER-3", categoryId, name = "Tier three")
        rewrite(number1)

        assertEquals(
            listOf(number1.id, number2.id, both.id, nameOnly1.id, nameOnly2.id),
            write { repository.search("tier", null, 0, includeInactive = false) }.map { it.id },
        )
    }

    @Test
    fun `search pages across the two tiers`() {
        val categoryId = category()
        val name1 = add("ZZ-1", categoryId, name = "Tier one")
        val name2 = add("ZZ-2", categoryId, name = "Tier two")
        val number1 = add("TIER-1", categoryId, name = "Alpha")
        val number2 = add("TIER-2", categoryId, name = "Beta")

        assertEquals(listOf(number2.id, name1.id), write { repository.search("tier", 2, 1, includeInactive = false) }.map { it.id })
        assertEquals(listOf(name2.id), write { repository.search("tier", 2, 3, includeInactive = false) }.map { it.id })
        assertEquals(listOf(number1.id, number2.id), write { repository.search("tier", 2, 0, includeInactive = false) }.map { it.id })
        // No limit means ten.
        val many = (1..12).map { add("MANY-$it", categoryId) }
        assertEquals(many.take(10).map { it.id }, write { repository.search("many", null, 0, includeInactive = false) }.map { it.id })
        assertEquals(many.drop(10).map { it.id }, write { repository.search("many", null, 10, includeInactive = false) }.map { it.id })
    }

    @Test
    fun `search is case-insensitive for ASCII`() {
        val categoryId = category()
        val byNumber = add("ABC-1", categoryId, name = "Plain")
        val byName = add("X-1", categoryId, name = "Big Abc Burger")

        assertEquals(listOf(byNumber.id, byName.id), write { repository.search("aBc", null, 0, includeInactive = false) }.map { it.id })
    }

    /** SQLite's built-in lower() folds ASCII only; the server installs a Unicode-aware one (see UnicodeLowerFunction). */
    @Test
    fun `search is case-insensitive for umlauts and sharp s`() {
        val categoryId = category()
        val ueber = add("U-1", categoryId, name = "Überbacken")
        val apfel = add("A-1", categoryId, name = "Äpfel")
        val oel = add("O-1", categoryId, name = "ÖL")
        val strasse = add("S-1", categoryId, name = "Straße")
        add("X-1", categoryId, name = "Unrelated")

        assertEquals(listOf(ueber.id), write { repository.search("über", null, 0, includeInactive = false) }.map { it.id })
        assertEquals(listOf(ueber.id), write { repository.search("ÜBER", null, 0, includeInactive = false) }.map { it.id })
        assertEquals(listOf(apfel.id), write { repository.search("äpfel", null, 0, includeInactive = false) }.map { it.id })
        assertEquals(listOf(oel.id), write { repository.search("öl", null, 0, includeInactive = false) }.map { it.id })
        assertEquals(listOf(strasse.id), write { repository.search("straße", null, 0, includeInactive = false) }.map { it.id })
    }

    @Test
    fun `search excludes inactive products unless asked`() {
        val categoryId = category()
        val active = add("FIND-1", categoryId)
        val inactiveNumber = add("FIND-2", categoryId, isActive = false)
        val inactiveName = add("Z-9", categoryId, name = "Find me", isActive = false)

        assertEquals(listOf(active.id), write { repository.search("find", null, 0, includeInactive = false) }.map { it.id })
        assertEquals(
            listOf(active.id, inactiveNumber.id, inactiveName.id),
            write { repository.search("find", null, 0, includeInactive = true) }.map { it.id },
        )
    }

    @Test
    fun `update writes the change whole and stamps updated_at, keeps the deposit flags, an unknown id is null`() {
        val categoryId = category()
        val otherCategory = category()
        val pfandTypeId = write { EcrTestSeeds.pfandType(engine.driver) }
        val created = write { repository.create(change("OLD", categoryId, pfandTypeId = pfandTypeId)) }
        exec("UPDATE product SET is_deposit = TRUE, product_code = 'CODE' WHERE id = ?", created.id)
        at(12)

        val updated =
            assertNotNull(
                write {
                    repository.update(
                        created.id,
                        ProductChange(
                            productNumber = "NEW",
                            name = "New name",
                            enName = "En",
                            chName = "Ch",
                            description = "Desc",
                            price = Decimal.parse("2.25"),
                            categoryId = otherCategory,
                            productType = ProductType.DRINKS,
                            isActive = false,
                            allowCustomPrice = true,
                            imageUrl = "api/products/images/new.png",
                            pfandTypeId = null,
                        ),
                    )
                },
            )

        assertEquals("NEW", updated.productNumber)
        assertEquals("New name", updated.name)
        assertEquals("En", updated.enName)
        assertEquals("Ch", updated.chName)
        assertEquals("Desc", updated.description)
        assertEquals("2.2500", updated.price.toPlainString())
        assertEquals(otherCategory, updated.categoryId)
        assertEquals(categoryName(otherCategory), updated.categoryName)
        assertEquals(ProductType.DRINKS, updated.productType)
        assertFalse(updated.isActive)
        assertTrue(updated.allowCustomPrice)
        assertEquals("api/products/images/new.png", updated.imageUrl)
        assertNull(updated.pfandTypeId)
        assertNull(updated.pfandTypeName)
        assertEquals(LocalDateTime(2030, 1, 1, 12, 0, 0, 0), updated.updatedAt)
        assertTrue(updated.isDeposit, "an update never writes is_deposit")
        assertFalse(updated.isDepositReturn)
        assertEquals("CODE", updated.code, "an update never writes product_code")
        assertEquals(updated, write { repository.findById(created.id) })
        assertNull(write { repository.update(9_999, change("X", categoryId)) })
    }

    @Test
    fun `deactivate keeps the row and stamps it, an unknown id is false`() {
        val created = add("D", category())
        at(13)
        assertTrue(write { repository.deactivate(created.id) })

        val read = assertNotNull(write { repository.findById(created.id) })
        assertFalse(read.isActive)
        assertEquals(created.name, read.name)
        assertEquals(LocalDateTime(2030, 1, 1, 13, 0, 0, 0), read.updatedAt)
        assertFalse(write { repository.deactivate(9_999) })
    }

    @Test
    fun `isReferencedByHistory is false, then true through an order line`() {
        val product = add("HIST", category())
        assertFalse(write { repository.isReferencedByHistory(product.id) })

        write {
            val vatId = EcrTestSeeds.vat(engine.driver, "V1")
            val employee = EcrTestSeeds.employee(engine.driver, UUID.randomUUID())
            val table = EcrTestSeeds.rTable(engine.driver, EcrTestSeeds.locationType(engine.driver))
            val session = EcrTestSeeds.tableSession(engine.driver, table, employee)
            EcrTestSeeds.orderItem(engine.driver, session, product.id, vatId)
        }
        assertTrue(write { repository.isReferencedByHistory(product.id) })
    }

    @Test
    fun `isReferencedByHistory is true through a promotion`() {
        val product = add("PROMO", category())
        val other = add("OTHER", product.categoryId)
        write { EcrTestSeeds.promotion(engine.driver, product.id) }

        assertTrue(write { repository.isReferencedByHistory(product.id) })
        assertFalse(write { repository.isReferencedByHistory(other.id) })
    }

    /** Review Focus 4: no foreign key cascades, so the configuration rows go first, explicitly. */
    @Test
    fun `deleteWithConfiguration removes the configuration, then the row`() {
        val categoryId = category()
        val doomed = add("DOOMED", categoryId)
        val kept = add("KEPT", categoryId)
        val clockFn = { clock }
        val group = write { ChoiceGroupRepositoryImpl(engine, clockFn).create(ChoiceGroupChange("G", null, null, 0, 1, true)) }
        val extras = ProductExtrasRepositoryImpl(engine, clockFn)
        val extra = write { extras.create(ProductExtrasChange("E", null, null, Decimal.parse("1.00"), true)) }
        val linkedToDoomed = write { extras.create(ProductExtrasChange("Linked", null, null, Decimal.parse("1.00"), true)) }
        val linkedToKept = write { extras.create(ProductExtrasChange("Linked kept", null, null, Decimal.parse("1.00"), true)) }
        listOf(doomed, kept).forEachIndexed { index, product ->
            exec(
                "INSERT INTO product_choice_group(product_id, group_id, sort_position, updated_at) VALUES (?, ?, 0, '2030-01-01T00:00:00.000000')",
                product.id,
                group.id.toLong(),
            )
            exec(
                "INSERT INTO product_extras_assignment(product_id, extras_id, updated_at) VALUES (?, ?, '2030-01-01T00:00:00.000000')",
                product.id,
                extra.id.toLong(),
            )
            exec("INSERT INTO favourite_product(id, product_id, sorting_position) VALUES (?, ?, ?)", index + 1L, product.id, index.toLong())
        }
        exec("UPDATE product_extras SET linked_product_id = ? WHERE id = ?", doomed.id, linkedToDoomed.id.toLong())
        exec("UPDATE product_extras SET linked_product_id = ? WHERE id = ?", kept.id, linkedToKept.id.toLong())

        assertTrue(write { repository.deleteWithConfiguration(doomed.id) })

        assertNull(write { repository.findById(doomed.id) })
        for (product in listOf(doomed to 0L, kept to 1L)) {
            val (record, expected) = product
            assertEquals(expected, count("SELECT COUNT(*) FROM product_choice_group WHERE product_id = ?", record.id))
            assertEquals(expected, count("SELECT COUNT(*) FROM product_extras_assignment WHERE product_id = ?", record.id))
            assertEquals(expected, count("SELECT COUNT(*) FROM favourite_product WHERE product_id = ?", record.id))
            assertEquals(expected, count("SELECT COUNT(*) FROM product_extras WHERE linked_product_id = ?", record.id))
        }
        assertNotNull(write { extras.findById(linkedToDoomed.id) }, "the extra survives, only its link goes")
        assertNull(write { extras.findById(linkedToDoomed.id) }?.linkedProductId)
        assertNotNull(write { repository.findById(kept.id) })
        assertFalse(write { repository.deleteWithConfiguration(doomed.id) })
    }

    /**
     * Inserted out of timestamp order (the clock runs backwards); B and C tie on `updated_at` and B is
     * rewritten after C so its heap tuple moves behind C: only `ORDER BY updated_at, id` yields B, C, A, F.
     */
    @Test
    fun `updatedAfter excludes vouchers, is strict, includes deactivations and orders by updated_at then id`() {
        val categoryId = category()
        at(12)
        val a = add("A", categoryId)
        at(11)
        val b = add("B", categoryId)
        val c = add("C", categoryId)
        add("VOUCHER", categoryId, productType = ProductType.VOUCHER)
        at(10)
        add("D at since", categoryId)
        at(9)
        add("E before since", categoryId)
        at(11)
        rewrite(b)
        at(13)
        val deactivated = add("F", categoryId).also { write { repository.deactivate(it.id) } }

        val since = LocalDateTime(2030, 1, 1, 10, 0, 0, 0)
        assertEquals(listOf(b.id, c.id, a.id, deactivated.id), write { repository.updatedAfter(since) }.map { it.id })
    }

    @Test
    fun `idsInCategory lists the category's ids ascending`() {
        val categoryId = category()
        val other = category()
        val first = add("I1", categoryId)
        add("I-OTHER", other)
        val second = add("I2", categoryId, isActive = false)
        rewrite(first)

        assertEquals(listOf(first.id, second.id), write { repository.idsInCategory(categoryId) })
        assertEquals(emptyList(), write { repository.idsInCategory(9_999) })
    }

    @Test
    fun `count and deleteAll`() {
        val categoryId = category()
        assertEquals(0L, write { repository.count() })
        add("N1", categoryId)
        add("N2", categoryId, isActive = false)
        assertEquals(2L, write { repository.count() })

        write { repository.deleteAll() }
        assertEquals(0L, write { repository.count() })
        assertEquals(emptyList(), write { repository.list(null, 0, null) })
    }

    /** A Pfand type's name read with raw SQL (the record's join must agree with it). */
    private fun pfandName(id: Long): String? =
        engine.driver
            .executeQuery(null, "SELECT \"name\" FROM pfand_type WHERE id = ?", { cursor ->
                QueryResult.Value(if (cursor.next().value) cursor.getString(0) else null)
            }, 1) { bindLong(0, id) }
            .value
}
