package org.example.project.features.product.service

import kotlinx.coroutines.runBlocking
import org.example.project.core.error.PosErrorCode
import org.example.project.features.audit.data.repository.AuditActorLookupImpl
import org.example.project.features.audit.data.repository.AuditWriteRepositoryImpl
import org.example.project.features.product.data.service.ProductExtrasAssignmentServiceImpl
import org.example.project.infrastructure.errors.PosException
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.extra
import org.example.project.utils.errorHandling.OperationAuditor
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import kotlin.test.assertEquals

/** On TestDb: the service wired as `ServicesModule` wires it, over the repositories of `reposModuleOn`. */
@Tag("testdb")
@DisplayName("ProductExtrasAssignmentServiceImpl")
class ProductExtrasAssignmentServiceImplTest {
    private lateinit var service: ProductExtrasAssignmentServiceImpl

    /**
     * Acting employee id for the service calls below.
     *
     * Must be a real employee UUID: the service writes its entry-log row through
     * `OperationAuditor.mutate`, which calls `UUID.fromString(userId)` unguarded — a
     * non-UUID placeholder makes every call throw `IllegalArgumentException`.
     */
    private lateinit var employeeId: String

    private lateinit var db: TestDbScope

    @BeforeEach
    fun setup() {
        db = TestDbScope.open()
        employeeId =
            db.seed
                .admin()
                .id
                .toString()
        val engine = db.engine
        service =
            ProductExtrasAssignmentServiceImpl(
                repository = db.seed.repository(),
                products = db.seed.repository(),
                tx = engine.transactor,
                auditor = OperationAuditor(engine.transactor, AuditWriteRepositoryImpl(engine), AuditActorLookupImpl(engine)),
            )
    }

    @AfterEach
    fun teardown() {
        db.close()
    }

    /** A 1.5000 extra; its id. */
    private fun createExtras(name: String = "Extra 1"): Int = db.seed.extra(name, price = "1.5000")

    /** A category with one product; (category id, product id). */
    private fun createCategoryAndProduct(
        categoryName: String = "Test Category",
        productName: String = "Test Product",
        productNumber: String = "PRD001",
    ): Pair<Int, Long> {
        val cat = db.seed.category(name = categoryName)
        return cat.id to db.seed.product(categoryId = cat.id, name = productName, productNumber = productNumber).id
    }

    private fun assignmentCount(): Long = db.sql.long("SELECT count(*) FROM product_extras_assignment")

    private fun createCategory(name: String): Int = db.seed.category(name = name).id

    private fun createProduct(
        categoryId: Int,
        productName: String,
        productNumber: String,
    ): Long = db.seed.product(categoryId = categoryId, name = productName, productNumber = productNumber).id

    @Nested
    @DisplayName("assignExtrasToProduct")
    inner class AssignExtrasToProduct {
        @Test
        fun `assign single extra to product creates row`() =
            runBlocking {
                val (_, product) = createCategoryAndProduct()
                val extras = createExtras()

                val data = service.assignExtrasToProduct(employeeId, product, listOf(extras))

                assertEquals(1, data.size)
                assertEquals(product, data[0].productId)
                assertEquals(extras, data[0].extrasId)
            }

        @Test
        fun `assign duplicate extra is idempotent`() =
            runBlocking {
                val (_, product) = createCategoryAndProduct()
                val extras = createExtras()

                service.assignExtrasToProduct(employeeId, product, listOf(extras))
                val data = service.assignExtrasToProduct(employeeId, product, listOf(extras))

                // Second assignment returns empty list since all already existed
                assertEquals(0, data.size)

                // Verify only one row in the table
                val count = assignmentCount()
                assertEquals(1, count)
            }
    }

    @Nested
    @DisplayName("removeExtrasFromProduct")
    inner class RemoveExtrasFromProduct {
        @Test
        fun `remove extra from product deletes row`() =
            runBlocking {
                val (_, product) = createCategoryAndProduct()
                val extras = createExtras()

                service.assignExtrasToProduct(employeeId, product, listOf(extras))
                service.removeExtrasFromProduct(employeeId, product, extras)

                val count = assignmentCount()
                assertEquals(0, count)
            }

        @Test
        fun `remove non-existent assignment is a 404`() {
            val (_, product) = createCategoryAndProduct()
            val extras = createExtras()

            // An unknown assignment is a not-found, never a 500 (emu20 FAIL-A).
            val error =
                assertThrows<PosException> {
                    runBlocking {
                        service.removeExtrasFromProduct(employeeId, product, extras)
                    }
                }
            assertEquals(PosErrorCode.RESOURCE_NOT_FOUND, error.code)
        }
    }

    @Nested
    @DisplayName("bulkAssignExtrasToCategory")
    inner class BulkAssignExtrasToCategory {
        @Test
        fun `bulk assign creates rows for all products in category`() =
            runBlocking {
                val cat = createCategory("Bulk Cat")
                createProduct(cat, "P1", "B001")
                createProduct(cat, "P2", "B002")
                val extras = createExtras()

                val data = service.bulkAssignExtrasToCategory(employeeId, cat, listOf(extras))

                assertEquals(2, data.totalProducts)
                assertEquals(2, data.assigned)
                assertEquals(0, data.skipped)
            }

        @Test
        fun `bulk assign skips existing individual assignments`() =
            runBlocking {
                val cat = createCategory("Bulk Cat")
                val p1 = createProduct(cat, "P1", "B001")
                createProduct(cat, "P2", "B002")
                val extras = createExtras()

                // Pre-assign to p1
                service.assignExtrasToProduct(employeeId, p1, listOf(extras))

                val data = service.bulkAssignExtrasToCategory(employeeId, cat, listOf(extras))

                assertEquals(2, data.totalProducts)
                assertEquals(1, data.assigned)
                assertEquals(1, data.skipped)
            }

        @Test
        fun `bulk assign to empty category succeeds with zero counts`() =
            runBlocking {
                val cat = createCategory("Empty Cat")
                val extras = createExtras()

                val data = service.bulkAssignExtrasToCategory(employeeId, cat, listOf(extras))

                assertEquals(0, data.totalProducts)
                assertEquals(0, data.assigned)
                assertEquals(0, data.skipped)
            }
    }

    @Nested
    @DisplayName("bulkRemoveExtrasFromCategory")
    inner class BulkRemoveExtrasFromCategory {
        @Test
        fun `bulk remove deletes all matching rows`() =
            runBlocking {
                val cat = createCategory("Bulk Cat")
                val p1 = createProduct(cat, "P1", "B001")
                val p2 = createProduct(cat, "P2", "B002")
                val extras = createExtras()

                service.assignExtrasToProduct(employeeId, p1, listOf(extras))
                service.assignExtrasToProduct(employeeId, p2, listOf(extras))

                service.bulkRemoveExtrasFromCategory(employeeId, cat, extras)

                val count = assignmentCount()
                assertEquals(0, count)
            }

        @Test
        fun `bulk remove where some products lack the extra succeeds`() =
            runBlocking {
                val cat = createCategory("Bulk Cat")
                val p1 = createProduct(cat, "P1", "B001")
                createProduct(cat, "P2", "B002")
                val extras = createExtras()

                // Only assign to p1
                service.assignExtrasToProduct(employeeId, p1, listOf(extras))

                service.bulkRemoveExtrasFromCategory(employeeId, cat, extras)

                val count = assignmentCount()
                assertEquals(0, count)
            }
    }

    @Nested
    @DisplayName("getAssignmentsUpdatedAfter")
    inner class SyncEndpoint {
        @Test
        fun `returns only assignments updated after lastSyncTime`() =
            runBlocking {
                val (_, product) = createCategoryAndProduct()
                val extras1 = createExtras(name = "Extra 1")
                val extras2 = createExtras(name = "Extra 2")

                // Create assignments
                service.assignExtrasToProduct(employeeId, product, listOf(extras1, extras2))

                // Query with a time far in the past — should return all
                val data = service.getAssignmentsUpdatedAfter("2020-01-01T00:00:00")
                assertEquals(2, data.totalCount)

                // Query with a time in the future — should return none
                val futureData = service.getAssignmentsUpdatedAfter("2099-01-01T00:00:00")
                assertEquals(0, futureData.totalCount)
            }
    }
}
