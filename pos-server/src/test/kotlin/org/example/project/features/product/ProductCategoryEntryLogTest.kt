package org.example.project.features.product

import org.example.project.core.domain.dto.product.ProductCategoryDto
import org.example.project.core.domain.enums.setup.LogOperation
import org.example.project.core.domain.enums.websocket.ChangeEntityType
import org.example.project.features.product.domain.service.ProductCategoryService
import org.example.project.infrastructure.errors.PosException
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.testDbApp
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.koin.core.context.GlobalContext
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * A category create, update and delete each write exactly one `CATEGORY` change-feed row, in the transaction of the
 * mutation (`OperationAuditor.mutate`, step 5 S1, which replaced `catchingThrows(entryLogConfig = ...)` and its
 * `dbQuery`); a refused delete writes no `DELETE` row and one `ERROR` row. On TestDb.
 */
@Tag("testdb")
@DisplayName("Product category writes keep their change-feed rows")
class ProductCategoryEntryLogTest {
    private fun TestDbScope.rows(operation: LogOperation): Long =
        sql.long("SELECT count(*) FROM entry_log WHERE type = ? AND operation = ?", ChangeEntityType.CATEGORY, operation)

    @Test
    fun `create, update and delete each write one row, a refused delete only an ERROR row`() {
        var employeeId = ""
        testDbApp(setupData = { db ->
            employeeId =
                db.seed
                    .admin()
                    .id
                    .toString()
        }) { _, db ->
            val service = GlobalContext.get().get<ProductCategoryService>()

            val created =
                service.createCategory(employeeId, ProductCategoryDto.CreateProductCategoryRequestDto(name = "EntryLogged", description = null))
            assertEquals(1L, db.rows(LogOperation.CREATE))

            service.updateCategory(
                employeeId,
                created.id,
                ProductCategoryDto.UpdateProductCategoryRequestDto(name = "EntryLogged 2", description = null, isActive = true),
            )
            assertEquals(1L, db.rows(LogOperation.UPDATE))

            service.deleteCategory(employeeId, created.id)
            assertEquals(1L, db.rows(LogOperation.DELETE))

            assertFailsWith<PosException> { service.deleteCategory(employeeId, 987_654) }
            assertEquals(1L, db.rows(LogOperation.DELETE), "a refused delete writes no DELETE row")
            assertEquals(1L, db.rows(LogOperation.ERROR), "a refused delete writes one ERROR row")
        }
    }
}
