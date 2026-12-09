/**
 * Implementation of ProductCategoryService.
 *
 * Throws [PosException] on errors; the global StatusPages handler converts to
 * application/problem+json. Migrated from Result<T, Error> in Stage B Batch 10.
 */
package org.example.project.features.product.data.service

import io.ktor.http.HttpStatusCode
import kotlinx.datetime.LocalDateTime
import org.example.project.catalog.ProductCategoryChange
import org.example.project.catalog.ProductCategoryDraft
import org.example.project.catalog.ProductCategoryRepository
import org.example.project.core.domain.dto.product.ProductCategoryDto
import org.example.project.core.domain.dto.setup.InitialSetupDto
import org.example.project.core.domain.enums.setup.LogOperation
import org.example.project.core.domain.enums.websocket.ChangeEntityType
import org.example.project.core.domain.enums.websocket.DataChangeOperation
import org.example.project.core.error.PosErrorCode
import org.example.project.core.utils.SystemRecords
import org.example.project.core.websocket.NotificationService
import org.example.project.db.Transactor
import org.example.project.features.product.domain.service.ProductCategoryService
import org.example.project.features.product.mapper.toResponse
import org.example.project.infrastructure.errors.PosException
import org.example.project.money.Decimal
import org.example.project.money.DecimalEnvelope
import org.example.project.money.MoneyException
import org.example.project.utils.SystemRecordGuard
import org.example.project.utils.builder.CsvReader
import org.example.project.utils.errorHandling.AuditSpec
import org.example.project.utils.errorHandling.OperationAuditor
import org.example.project.utils.formatter.toBigDecimal
import org.example.project.utils.log.EntryLogConfig
import org.example.project.utils.log.EntryLogData
import org.slf4j.LoggerFactory
import java.math.BigDecimal
import java.math.RoundingMode

class ProductCategoryServiceImpl(
    private val repository: ProductCategoryRepository,
    private val tx: Transactor,
    private val auditor: OperationAuditor,
) : ProductCategoryService {
    private companion object {
        /** Visibility a CSV-imported category gets (the old repository's default). */
        const val DEFAULT_VISIBILITY = "EVERYWHERE"

        /** The repository's own out-of-range message for `numeric(8,5)` sort positions. */
        const val SORT_POSITION_RANGE_MESSAGE = "sortOrder must be between -999.99999 and 999.99999"
    }

    private val logger = LoggerFactory.getLogger(ProductCategoryServiceImpl::class.java)

    override suspend fun getAllCategories(includeInactive: Boolean): List<ProductCategoryDto.ProductCategoryResponseDto> =
        tx.run {
            repository.all(includeInactive).map { it.toResponse() }
        }

    override suspend fun getCategoryById(id: Int): ProductCategoryDto.ProductCategoryResponseDto =
        tx.run {
            val category =
                repository.byId(id)
                    ?: throw categoryNotFound(id.toLong())
            category.toResponse()
        }

    override suspend fun createCategory(
        employeeId: String,
        request: ProductCategoryDto.CreateProductCategoryRequestDto,
    ): ProductCategoryDto.ProductCategoryResponseDto {
        // The category and its entry-log row commit in one transaction (mutate); the notification follows the commit.
        val category =
            auditor.mutate(
                spec = AuditSpec(context = "createCategory(employeeId=$employeeId)", employeeId = employeeId),
                entryLog =
                    EntryLogConfig(
                        logType = ChangeEntityType.CATEGORY,
                        logOperation = LogOperation.CREATE,
                        extractLogData = { dto ->
                            EntryLogData(dto.id.toString(), dto.name, "Created category '${dto.name}'")
                        },
                    ),
            ) {
                try {
                    request.validate()
                } catch (e: IllegalArgumentException) {
                    throw validationFailed(e.message ?: "Invalid request")
                }

                repository
                    .create(
                        ProductCategoryDraft(
                            id = null,
                            name = request.name.trim(),
                            enName = null,
                            chName = null,
                            description = request.description?.trim(),
                            isActive = request.isActive,
                            sortPosition = null,
                            visibility = request.visibility,
                        ),
                    ).toResponse()
            }

        NotificationService.notifyDataChange(
            ChangeEntityType.CATEGORY,
            DataChangeOperation.CREATED,
            category.id.toLong(),
            excludeEmployeeId = employeeId,
        )
        return category
    }

    override suspend fun updateCategory(
        employeeId: String,
        id: Int,
        request: ProductCategoryDto.UpdateProductCategoryRequestDto,
    ): ProductCategoryDto.ProductCategoryResponseDto {
        val category =
            auditor.mutate(
                spec = AuditSpec(context = "updateCategory(id=$id, employeeId=$employeeId)", employeeId = employeeId),
                entryLog =
                    EntryLogConfig(
                        logType = ChangeEntityType.CATEGORY,
                        logOperation = LogOperation.UPDATE,
                        extractLogData = { dto ->
                            EntryLogData(dto.id.toString(), dto.name, "Updated category '${dto.name}'")
                        },
                    ),
            ) {
                try {
                    request.validate()
                } catch (e: IllegalArgumentException) {
                    throw validationFailed(e.message ?: "Invalid request")
                }

                requireNotSystemCategory(id, "changed")
                val updated =
                    repository.update(
                        id,
                        ProductCategoryChange(
                            name = request.name.trim(),
                            enName = request.en,
                            chName = request.ch,
                            description = request.description?.trim(),
                            isActive = request.isActive,
                            sortPosition = null,
                            visibility = request.visibility,
                        ),
                    ) ?: throw categoryNotFound(id.toLong())
                updated.toResponse()
            }

        NotificationService.notifyDataChange(
            ChangeEntityType.CATEGORY,
            DataChangeOperation.UPDATED,
            id.toLong(),
            excludeEmployeeId = employeeId,
        )
        return category
    }

    override suspend fun deleteCategory(
        employeeId: String,
        id: Int,
    ) {
        auditor.mutate(
            spec = AuditSpec(context = "deleteCategory(id=$id, employeeId=$employeeId)", employeeId = employeeId),
            entryLog =
                EntryLogConfig(
                    logType = ChangeEntityType.CATEGORY,
                    logOperation = LogOperation.DELETE,
                    extractLogData = { _: Unit ->
                        EntryLogData(id.toString(), "Deleted category", "Deleted category #$id")
                    },
                ),
        ) {
            requireNotSystemCategory(id, "deleted")
            requireNoActiveProducts(id)
            repository.delete(id)
        }
        NotificationService.notifyDataChange(
            ChangeEntityType.CATEGORY,
            DataChangeOperation.DELETED,
            id.toLong(),
            excludeEmployeeId = employeeId,
        )
    }

    override suspend fun getCategoriesUpdatedAfter(lastSyncTime: String): List<ProductCategoryDto.ProductCategoryResponseDto> {
        val parsedDateTime =
            try {
                LocalDateTime.parse(lastSyncTime)
            } catch (e: IllegalArgumentException) {
                throw validationFailed("lastSyncTime must be ISO datetime (e.g., 2024-12-01T10:30:00)")
            }
        return tx.run {
            repository
                .updatedAfter(parsedDateTime)
                .filter { it.name != "VOUCHER" }
                .map { it.toResponse() }
        }
    }

    override suspend fun updateCategoryPosition(
        categoryId: Long,
        newSortPosition: Double,
        employeeId: String,
    ) {
        tx.run(write = true) {
            requireNotSystemCategory(categoryId.toInt(), "moved")
            repository.updateSortPosition(categoryId.toInt(), dragSortPosition(newSortPosition))
                ?: throw categoryNotFound(categoryId)
        }
        NotificationService.notifyDataChange(
            ChangeEntityType.CATEGORY,
            DataChangeOperation.UPDATED,
            categoryId,
            excludeEmployeeId = employeeId,
        )
    }

    override suspend fun importCategoriesCsv(
        employeeId: String,
        csvContent: ByteArray,
        overwrite: Boolean,
    ): InitialSetupDto.CsvImportResultDto {
        logger.info("importCategoriesCsv: starting CSV import for categories")

        val csvData = CsvReader.parseCsvBytes(csvContent, delimiter = ';', hasHeader = true)
        if (csvData.isEmpty()) throw validationFailed("CSV file is empty or could not be parsed")

        var successCount = 0
        var errorCount = 0
        var systemSkipped = 0
        val errors = mutableListOf<String>()

        csvData.forEachIndexed { index, rowMap ->
            val rowNumber = index + 2
            try {
                val skippedBefore = systemSkipped
                importCategoryRow(rowMap, overwrite) { systemSkipped++ }?.let { error ->
                    errors.add("Row $rowNumber: $error")
                    errorCount++
                } ?: run { if (systemSkipped == skippedBefore) successCount++ }
            } catch (e: Exception) {
                logger.error("importCategoriesCsv: error processing row $rowNumber: ${e.message}", e)
                errors.add("Row $rowNumber: ${e.message ?: "Unknown error"}")
                errorCount++
            }
        }

        val skippedCount = csvData.size - successCount - errorCount
        val result =
            InitialSetupDto.CsvImportResultDto(
                totalRows = csvData.size,
                successCount = successCount,
                errorCount = errorCount,
                skippedCount = skippedCount,
                errors = errors,
                dataType = "CATEGORY",
                success = errorCount == 0,
                message = buildImportMessage(successCount, errorCount, skippedCount),
            )
        return auditor.mutate(
            spec = AuditSpec(context = "importCategoriesCsv(employeeId=$employeeId)", employeeId = employeeId),
            entryLog = CatalogImportLog.config(ChangeEntityType.CATEGORY, "categories", "categories"),
        ) { result }
    }

    /** [onSystemSkip] is called when an overwrite row targets a system category, which is left untouched and counts as skipped. */
    private suspend fun importCategoryRow(
        rowMap: Map<String, String>,
        overwrite: Boolean,
        onSystemSkip: () -> Unit,
    ): String? {
        return try {
            val id = rowMap["id"]?.toIntOrNull() ?: return "Missing 'id' column"
            val name = rowMap["name"] ?: return "Missing 'name' column"
            val enName = rowMap["en_name"]?.takeIf { it.isNotBlank() }
            val chName = rowMap["ch_name"]?.takeIf { it.isNotBlank() }
            val description = rowMap["description"]?.takeIf { it.isNotBlank() }
            val sortOrder = rowMap["sort_position"]?.toDoubleOrNull()
            val isActive = rowMap["is_active"]?.toBoolean() ?: true

            val sortPosition = sortOrder?.let { toRepositorySortPosition(toBigDecimal(it)) }
            tx.run(write = true) {
                if (overwrite) {
                    val existing = repository.byId(id)
                    if (existing != null && SystemRecords.isSystemCategory(existing.name)) {
                        logger.info("importCategoryRow: skipping system category id=$id")
                        onSystemSkip()
                        return@run
                    }
                    repository.update(
                        id,
                        ProductCategoryChange(
                            name = name,
                            enName = enName,
                            chName = chName,
                            description = description,
                            isActive = isActive,
                            sortPosition = sortPosition,
                            visibility = null,
                        ),
                    )
                } else {
                    repository.create(
                        ProductCategoryDraft(
                            id = id,
                            name = name,
                            enName = enName,
                            chName = chName,
                            description = description,
                            isActive = isActive,
                            sortPosition = sortPosition,
                            visibility = DEFAULT_VISIBILITY,
                        ),
                    )
                }
                Unit
            }
            null
        } catch (e: IllegalStateException) {
            if (e.message?.contains("Duplicate") == true) {
                logger.info("importCategoryRow: category already exists, skipping: ${e.message}")
                null
            } else {
                e.message
            }
        } catch (e: Exception) {
            e.message
        }
    }

    private fun buildImportMessage(
        successCount: Int,
        errorCount: Int,
        skippedCount: Int,
    ): String {
        val parts = mutableListOf<String>()
        if (successCount > 0) parts.add("$successCount imported")
        if (skippedCount > 0) parts.add("$skippedCount skipped (duplicates)")
        if (errorCount > 0) parts.add("$errorCount failed")
        return if (parts.isEmpty()) "No categories processed" else "CATEGORY: ${parts.joinToString(", ")}"
    }

    /**
     * Refuses to rename, deactivate or delete the PFAND and VOUCHER categories ([SystemRecords]).
     * Deposits and voucher sales resolve them by name; the Pfand type service provisions its
     * category through the repository (bypassing this service), the voucher bootstrap writes the
     * category row directly. An unknown id still answers 404.
     */
    private fun requireNotSystemCategory(
        id: Int,
        action: String,
    ) {
        val existing = repository.byId(id) ?: throw categoryNotFound(id.toLong())
        if (SystemRecords.isSystemCategory(existing.name)) {
            throw SystemRecordGuard.protectedRecord("Category", existing.name, action)
        }
    }

    /**
     * Refuses to delete a category that still holds active products (QA MD-02).
     *
     * The delete is a soft delete: it only flips the category's `is_active`. Its products stayed
     * active, so they disappeared from every till grid (the grid is keyed on active categories)
     * while still counting as sellable everywhere else — orphaned, not deactivated. The operator
     * must move or deactivate them first; the message names how many. adminApp disables the
     * delete for the same condition. An unknown id still answers 404, not 409.
     */
    private fun requireNoActiveProducts(id: Int) {
        repository.byId(id) ?: throw categoryNotFound(id.toLong())
        val activeProducts = repository.countActiveProducts(id)
        if (activeProducts > 0) {
            throw PosException(
                PosErrorCode.DELETE_HAS_REFERENCES,
                HttpStatusCode.Conflict,
                "Category $id still contains $activeProducts active product(s); move or deactivate them before deleting the category",
            )
        }
    }

    /**
     * Converts a drag-reorder position to the repository's decimal at the service boundary. Rejects a
     * non-finite value as the old repository did; [Double.toBigDecimal] (not [Double.toString])
     * keeps exponent forms such as `1.0E-4`, which `Decimal.parse` refuses, working as before.
     */
    private fun dragSortPosition(value: Double): Decimal {
        require(value.isFinite()) { "sortOrder must be a finite number" }
        return toRepositorySortPosition(value.toBigDecimal())
    }

    /**
     * Narrows [value] into the [Decimal] envelope. Excess fraction digits are rounded off (the
     * `numeric(8,5)` column rounds them anyway); a value too large for the envelope is out of the
     * column's range and fails with the repository's range message, as the old repository's check did.
     */
    private fun toRepositorySortPosition(value: BigDecimal): Decimal {
        val bounded =
            if (value.scale() > DecimalEnvelope.MAX_SCALE) value.setScale(DecimalEnvelope.MAX_SCALE, RoundingMode.HALF_UP) else value
        return try {
            Decimal.parse(bounded.toPlainString())
        } catch (e: MoneyException) {
            throw IllegalArgumentException(SORT_POSITION_RANGE_MESSAGE, e)
        }
    }

    private fun categoryNotFound(id: Long) =
        PosException(
            PosErrorCode.CATEGORY_NOT_FOUND,
            HttpStatusCode.NotFound,
            "Category $id not found",
        )

    private fun validationFailed(msg: String) =
        PosException(
            PosErrorCode.VALIDATION_FAILED,
            HttpStatusCode.BadRequest,
            msg,
        )
}
