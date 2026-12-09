package org.example.project.features.product

import kotlinx.coroutines.runBlocking
import org.example.project.core.domain.dto.product.ProductCategoryDto
import org.example.project.ecr.db.ProductCategoryRepositoryImpl
import org.example.project.features.audit.data.repository.AuditActorLookupImpl
import org.example.project.features.audit.data.repository.AuditWriteRepositoryImpl
import org.example.project.features.product.data.service.ProductCategoryServiceImpl
import org.example.project.testutils.seed.TestDbScope
import org.example.project.utils.errorHandling.OperationAuditor
import org.example.project.utils.formatter.currentTimeStamp
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The product-category service on the fresh-install schema in PostgreSQL (`TestDb`, step 5 S4c; it ran on the
 * Exposed-created schema through the bridge in `postgresTest` before), wired as `ReposModule` wires it: the SQLDelight
 * [ProductCategoryRepositoryImpl] on the native engine, inside its transactor. It sees how PostgreSQL types the
 * text-bound `numeric`/`timestamp` parameters and orders `sort_position + 0`.
 */
@Tag("testdb")
class ProductCategoryOnPostgresTest {
    private lateinit var db: TestDbScope
    private lateinit var service: ProductCategoryServiceImpl

    /** The entry log records the acting employee by UUID, so the tests act as a real one. */
    private lateinit var employeeId: String

    @BeforeEach
    fun startDatabase() {
        db = TestDbScope.open()
        employeeId =
            db.seed
                .admin()
                .id
                .toString()
        val engine = db.engine
        service =
            ProductCategoryServiceImpl(
                ProductCategoryRepositoryImpl(engine, ::currentTimeStamp),
                engine.transactor,
                OperationAuditor(engine.transactor, AuditWriteRepositoryImpl(engine), AuditActorLookupImpl(engine)),
            )
    }

    @AfterEach
    fun stopDatabase() {
        db.close()
    }

    @Test
    fun `create, list in order, update, refuse a taken name and soft delete`() =
        runBlocking {
            val drinks = service.createCategory(employeeId, create("PgDrinks"))
            val food = service.createCategory(employeeId, create("PgFood"))
            val snacks = service.createCategory(employeeId, create("PgSnacks"))
            service.updateCategoryPosition(snacks.id.toLong(), -0.5, employeeId)

            assertEquals(listOf("PgSnacks", "PgDrinks", "PgFood"), ownNames(service.getAllCategories(includeInactive = true)))
            assertEquals(drinks.sortPosition + 1, food.sortPosition)
            assertEquals("EVERYWHERE", drinks.visibility)

            val renamed = service.updateCategory(employeeId, food.id, update("PgMeals", "Meals"))
            assertEquals("PgMeals", renamed.name)
            assertEquals("PgMeals", service.getCategoryById(food.id).name)

            val refused =
                assertFailsWith<IllegalStateException> {
                    service.updateCategory(employeeId, renamed.id, update("PgDrinks", null))
                }
            assertTrue("Duplicate" in refused.message.orEmpty(), refused.message)
            assertEquals("PgMeals", service.getCategoryById(food.id).name)

            service.deleteCategory(employeeId, drinks.id)
            assertFalse(service.getCategoryById(drinks.id).isActive)
            assertEquals(listOf("PgSnacks", "PgMeals"), ownNames(service.getAllCategories(includeInactive = false)))
            assertEquals(listOf("PgSnacks", "PgDrinks", "PgMeals"), ownNames(service.getAllCategories(includeInactive = true)))
            Unit
        }

    @Test
    fun `a CSV import with explicit ids resyncs the id sequence so the next create does not collide`() =
        runBlocking {
            val csv =
                "id;name;en_name;ch_name;description;sort_position;is_active\n" +
                    "900;CsvImported;;;;12.5;true\n" +
                    "901;CsvImportedToo;;;;13;true\n"
            val result = service.importCategoriesCsv(employeeId, csv.toByteArray(), overwrite = false)
            assertEquals(2, result.successCount, result.errors.toString())
            assertEquals(12.5, service.getCategoryById(900).sortPosition)

            val next = service.createCategory(employeeId, create("CsvAfterImport"))
            assertTrue(next.id > 901, "id ${next.id} must come after the imported ids")
            Unit
        }

    private fun ownNames(categories: List<ProductCategoryDto.ProductCategoryResponseDto>): List<String> =
        categories.map { it.name }.filter { it.startsWith("Pg") }

    private fun create(name: String) = ProductCategoryDto.CreateProductCategoryRequestDto(name = name, description = null)

    private fun update(
        name: String,
        en: String?,
    ) = ProductCategoryDto.UpdateProductCategoryRequestDto(name = name, en = en, description = null, isActive = true)
}
