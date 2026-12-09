package org.example.project.features.product

import kotlinx.coroutines.runBlocking
import org.example.project.catalog.ProductCategoryChange
import org.example.project.catalog.ProductCategoryDraft
import org.example.project.catalog.ProductCategoryRecord
import org.example.project.db.Transactor
import org.example.project.ecr.db.ProductCategoryRepositoryImpl
import org.example.project.features.audit.data.repository.AuditActorLookupImpl
import org.example.project.features.audit.data.repository.AuditWriteRepositoryImpl
import org.example.project.features.product.data.service.ProductCategoryServiceImpl
import org.example.project.money.Decimal
import org.example.project.testutils.TestDb
import org.example.project.testutils.TestDbHandle
import org.example.project.utils.errorHandling.OperationAuditor
import org.example.project.utils.formatter.currentTimeStamp
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * `product_category.sort_position` is numeric(8,5): the PFAND system category sits at 999.98, so the
 * auto-assigned `max + 1` must ignore system categories and explicit values must stay in range.
 */
@Tag("testdb")
class ProductCategorySortPositionTest {
    // On TestDb (embedded Postgres from the fresh-install baseline): no Exposed in the setup (step 5 S3).
    private lateinit var db: TestDbHandle
    private lateinit var store: ProductCategoryRepositoryImpl
    private lateinit var tx: Transactor
    private lateinit var service: ProductCategoryServiceImpl

    @BeforeEach
    fun setup() {
        db = TestDb.newDatabase()
        val engine = db.engine
        store = ProductCategoryRepositoryImpl(engine, ::currentTimeStamp)
        tx = engine.transactor
        service = ProductCategoryServiceImpl(store, tx, OperationAuditor(tx, AuditWriteRepositoryImpl(engine), AuditActorLookupImpl(engine)))
    }

    @AfterEach
    fun teardown() {
        db.close()
    }

    private fun create(
        name: String,
        sortOrder: BigDecimal?,
    ) = store.create(ProductCategoryDraft(null, name, null, null, null, true, sortOrder?.toDecimal(), "ALL"))

    private fun BigDecimal.toDecimal(): Decimal = Decimal.parse(toPlainString())

    private val ProductCategoryRecord.sortPositionValue: BigDecimal get() = BigDecimal(sortPosition.toPlainString())

    private suspend fun <T> inWriteTx(block: () -> T): T = tx.run(write = true, block = block)

    @Test
    fun `auto sort position ignores PFAND and starts at 1`() =
        runBlocking {
            val created =
                inWriteTx {
                    create("PFAND", BigDecimal("999.98"))
                    create("Drinks", null)
                }
            assertEquals(0, BigDecimal(1).compareTo(created.sortPositionValue))
            Unit
        }

    @Test
    fun `auto sort position is max of user categories plus one`() =
        runBlocking {
            val created =
                inWriteTx {
                    create("PFAND", BigDecimal("999.98"))
                    create("Food", BigDecimal("5"))
                    create("Drinks", null)
                }
            assertEquals(0, BigDecimal(6).compareTo(created.sortPositionValue))
            Unit
        }

    @Test
    fun `creating a category succeeds with PFAND and VOUCHER present and follows the last real one`() =
        runBlocking {
            val created =
                inWriteTx {
                    create("PFAND", BigDecimal("999.98"))
                    create("VOUCHER", BigDecimal("999.99"))
                    create("Food", BigDecimal(5))
                    create("Drinks", null)
                }
            assertEquals(0, BigDecimal(6).compareTo(created.sortPositionValue))
            Unit
        }

    @Test
    fun `the automatic position never reaches the system categories`() =
        runBlocking {
            val created =
                inWriteTx {
                    create("PFAND", BigDecimal("999.98"))
                    create("Late", BigDecimal("998.5"))
                    create("Later", null)
                }
            assertEquals(0, BigDecimal(998).compareTo(created.sortPositionValue))
            Unit
        }

    @Test
    fun `explicit out of range sort order is rejected on create`() =
        runBlocking {
            assertFailsWith<IllegalArgumentException> { inWriteTx { create("Big", BigDecimal(1000)) } }
            Unit
        }

    @Test
    fun `drag reorder rejects an out of range or non finite position`() =
        runBlocking {
            val id = inWriteTx { create("Small", BigDecimal(1)) }.id.toLong()
            assertFailsWith<IllegalArgumentException> { service.updateCategoryPosition(id, 1000.0, EMPLOYEE_ID) }
            assertFailsWith<IllegalArgumentException> { service.updateCategoryPosition(id, Double.NaN, EMPLOYEE_ID) }
            service.updateCategoryPosition(id, 2.5, EMPLOYEE_ID)
            val moved = inWriteTx { store.byId(id.toInt()) }!!
            assertEquals(0, BigDecimal("2.5").compareTo(moved.sortPositionValue))
            Unit
        }

    @Test
    fun `drag reorder accepts exponent-form and long-fraction doubles as the column rounds them`() =
        runBlocking {
            val id = inWriteTx { create("Small", BigDecimal(1)) }.id
            service.updateCategoryPosition(id.toLong(), 0.0001, EMPLOYEE_ID)
            assertEquals(0, BigDecimal("0.0001").compareTo(inWriteTx { store.byId(id) }!!.sortPositionValue))
            service.updateCategoryPosition(id.toLong(), 1.0 / 3, EMPLOYEE_ID)
            assertEquals(0, BigDecimal("0.33333").compareTo(inWriteTx { store.byId(id) }!!.sortPositionValue))
            Unit
        }

    @Test
    fun `explicit out of range sort order is rejected on update`() =
        runBlocking {
            val id = inWriteTx { create("Small", BigDecimal(1)) }.id
            assertFailsWith<IllegalArgumentException> {
                inWriteTx { store.update(id, ProductCategoryChange("Small", null, null, null, true, BigDecimal(1000).toDecimal(), null)) }
            }
            Unit
        }

    private companion object {
        const val EMPLOYEE_ID = "test-employee"
    }
}
