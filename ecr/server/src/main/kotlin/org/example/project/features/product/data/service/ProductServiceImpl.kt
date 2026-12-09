/**
 * Implementation of ProductService.
 *
 * Throws [PosException] on errors; the global StatusPages handler converts to
 * application/problem+json. Reads run in one [Transactor] transaction; each write runs in
 * [OperationAuditor.mutate], which owns its transaction and writes the entry-log row, with the
 * validation, the guards and the duplicate-number pre-check inside it (a refused write still leaves its
 * failure `ERROR` row). The data-change hint and the deletion of a replaced or deleted image file leave
 * only after `mutate` returns, i.e. after the commit: a write that rolls back deletes no file and
 * announces nothing.
 */
package org.example.project.features.product.data.service

import io.ktor.http.HttpStatusCode
import kotlinx.datetime.LocalDateTime
import org.example.project.catalog.ProductCategoryRepository
import org.example.project.core.config.IShopConfigurationManager
import org.example.project.core.domain.dto.product.ProductDto
import org.example.project.core.domain.dto.setup.InitialSetupDto
import org.example.project.core.domain.enums.product.ProductType
import org.example.project.core.domain.enums.setup.LogOperation
import org.example.project.core.domain.enums.websocket.ChangeEntityType
import org.example.project.core.domain.enums.websocket.DataChangeOperation
import org.example.project.core.error.PosErrorCode
import org.example.project.core.utils.SystemRecords
import org.example.project.core.websocket.NotificationService
import org.example.project.db.Transactor
import org.example.project.features.pfand.domain.repository.PfandTypeRepository
import org.example.project.features.product.domain.models.ProductChange
import org.example.project.features.product.domain.models.ProductRecord
import org.example.project.features.product.domain.repository.ProductRepository
import org.example.project.features.product.domain.service.ProductService
import org.example.project.features.product.mapper.toResponse
import org.example.project.infrastructure.errors.PosException
import org.example.project.utils.SystemRecordGuard
import org.example.project.utils.builder.CsvReader
import org.example.project.utils.errorHandling.AuditSpec
import org.example.project.utils.errorHandling.OperationAuditor
import org.example.project.utils.log.EntryLogConfig
import org.example.project.utils.log.EntryLogData
import org.example.project.utils.toDecimal
import org.slf4j.LoggerFactory
import java.io.File
import java.math.BigDecimal

class ProductServiceImpl(
    private val repository: ProductRepository,
    private val categories: ProductCategoryRepository,
    private val pfandTypes: PfandTypeRepository,
    private val configManager: IShopConfigurationManager,
    private val tx: Transactor,
    private val auditor: OperationAuditor,
) : ProductService {
    private val logger = LoggerFactory.getLogger(ProductServiceImpl::class.java)

    /** Best-effort removal of an uploaded image file. Never called inside a transaction; a failure is logged. */
    private suspend fun deleteImageFile(imageUrl: String?) {
        if (imageUrl == null) return
        if (!imageUrl.startsWith("api/products/images/")) return
        try {
            val fileName = imageUrl.removePrefix("api/products/images/")
            val storagePath = configManager.getDocumentStoragePath()
            val file = File(File(storagePath, "product-images"), fileName)
            if (file.exists()) {
                file.delete()
                logger.info("deleteImageFile: deleted image={}", file.absolutePath)
            }
        } catch (e: Exception) {
            logger.warn("deleteImageFile: failed to delete image={}", imageUrl, e)
        }
    }

    override suspend fun getAllProducts(
        limit: Int?,
        offset: Int,
        active: Boolean?,
    ): List<ProductDto.ProductResponseDto> {
        val currency = configManager.getDefaultCurrency()
        // Ordering comes from SQL (ORDER BY category_id, id). Do NOT re-add a .sortedBy here: sorting
        // after the repository applied LIMIT/OFFSET only sorts the current page.
        return tx.run { repository.list(limit, offset, active).map { it.toResponse(currency) } }
    }

    override suspend fun getProductById(id: Long): ProductDto.ProductResponseDto {
        val currency = configManager.getDefaultCurrency()
        return tx.run {
            val product = repository.findById(id) ?: throw productNotFound(id)
            product.toResponse(currency)
        }
    }

    override suspend fun getProductByNumber(productNumber: String): ProductDto.ProductResponseDto {
        val currency = configManager.getDefaultCurrency()
        return tx.run {
            val product =
                repository.findByNumber(productNumber)
                    ?: throw PosException(
                        PosErrorCode.PRODUCT_NOT_FOUND,
                        HttpStatusCode.NotFound,
                        "Product '$productNumber' not found",
                    )
            product.toResponse(currency)
        }
    }

    override suspend fun getProductsByCategory(
        categoryId: Int,
        limit: Int?,
        offset: Int,
    ): List<ProductDto.ProductResponseDto> {
        val currency = configManager.getDefaultCurrency()
        return tx.run {
            categories.byId(categoryId) ?: throw NoSuchElementException("ProductCategory not found: $categoryId")
            repository.listByCategory(categoryId, limit, offset).map { it.toResponse(currency) }
        }
    }

    override suspend fun searchProductsByName(
        searchTerm: String,
        limit: Int?,
        offset: Int,
        includeInactive: Boolean,
    ): List<ProductDto.ProductResponseDto> {
        if (searchTerm.isBlank()) throw validationFailed("searchTerm is required")
        val currency = configManager.getDefaultCurrency()
        return tx.run { repository.search(searchTerm, limit, offset, includeInactive).map { it.toResponse(currency) } }
    }

    override suspend fun createProduct(
        employeeId: String,
        request: ProductDto.CreateProductRequestDto,
    ): ProductDto.ProductResponseDto {
        val currency = configManager.getDefaultCurrency()
        val response =
            auditor.mutate(
                spec = AuditSpec(context = "createProduct(employeeId=$employeeId)", employeeId = employeeId),
                entryLog =
                    EntryLogConfig(
                        logType = ChangeEntityType.PRODUCT,
                        logOperation = LogOperation.CREATE,
                        extractLogData = { dto ->
                            EntryLogData(dto.id.toString(), dto.name, "Created product '${dto.name}'")
                        },
                    ),
            ) {
                val price = requireValidPrice(request.price)
                try {
                    request.validate()
                } catch (e: IllegalArgumentException) {
                    throw validationFailed(e.message ?: "Invalid request")
                }
                requireActivePfandType(request.pfandTypeId)

                val change =
                    ProductChange(
                        productNumber = request.productNumber.trim().uppercase(),
                        name = request.name.trim(),
                        enName = request.en,
                        chName = request.ch,
                        description = request.description?.trim(),
                        price = price.toDecimal(),
                        categoryId = request.categoryId,
                        productType = ProductType.valueOf(request.productType),
                        isActive = request.isActive,
                        allowCustomPrice = request.allowCustomPrice,
                        imageUrl = request.imageUrl,
                        pfandTypeId = request.pfandTypeId,
                    )
                requireWritable(change, excludeId = null)
                repository.create(change).toResponse(currency)
            }
        notifyProductChanged(DataChangeOperation.CREATED, response.id, employeeId)
        return response
    }

    override suspend fun updateProduct(
        employeeId: String,
        id: Long,
        request: ProductDto.UpdateProductRequestDto,
    ): ProductDto.ProductResponseDto {
        val currency = configManager.getDefaultCurrency()
        val write =
            auditor.mutate(
                spec = AuditSpec(context = "updateProduct(id=$id, employeeId=$employeeId)", employeeId = employeeId),
                entryLog =
                    EntryLogConfig(
                        logType = ChangeEntityType.PRODUCT,
                        logOperation = LogOperation.UPDATE,
                        extractLogData = { write ->
                            EntryLogData(write.response.id.toString(), write.response.name, "Updated product '${write.response.name}'")
                        },
                    ),
            ) {
                val price = requireValidPrice(request.price)
                try {
                    request.validate()
                } catch (e: IllegalArgumentException) {
                    throw validationFailed(e.message ?: "Invalid request")
                }
                val existing = repository.findById(id) ?: throw productNotFound(id)
                requireNotSystemProduct(existing, "changed")
                requirePfandLinkChangeAllowed(existing, request.pfandTypeId)

                val change =
                    ProductChange(
                        productNumber = request.productNumber.trim().uppercase(),
                        name = request.name.trim(),
                        enName = request.en,
                        chName = request.ch,
                        description = request.description?.trim(),
                        price = price.toDecimal(),
                        categoryId = request.categoryId,
                        productType = ProductType.valueOf(request.productType),
                        isActive = request.isActive,
                        allowCustomPrice = request.allowCustomPrice,
                        imageUrl = request.imageUrl,
                        pfandTypeId = request.pfandTypeId,
                    )
                requireWritable(change, excludeId = id)
                val updated = repository.update(id, change) ?: throw productNotFound(id)
                ProductWrite(updated.toResponse(currency), staleImageUrl = existing.imageUrl?.takeIf { it != request.imageUrl })
            }
        deleteImageFile(write.staleImageUrl)
        notifyProductChanged(DataChangeOperation.UPDATED, id, employeeId)
        return write.response
    }

    override suspend fun deleteProduct(
        employeeId: String,
        id: Long,
    ): String {
        // The outcome ("DELETED" / "INACTIVE") is what the route returns; the audit row names the product,
        // read before the row disappears (admin21 NOTE-b21: a hard delete was audited as "Deleted product 'DELETED'").
        val deletion =
            auditor.mutate(
                spec = AuditSpec(context = "deleteProduct(id=$id, employeeId=$employeeId)", employeeId = employeeId),
                entryLog =
                    EntryLogConfig(
                        logType = ChangeEntityType.PRODUCT,
                        logOperation = LogOperation.DELETE,
                        extractLogData = { deleted -> deleteLogData(id, deleted.name, deleted.outcome) },
                    ),
            ) {
                val existing = repository.findById(id) ?: throw productNotFound(id)
                requireNotSystemProduct(existing, "deleted")
                if (repository.isReferencedByHistory(id)) {
                    // History must keep resolving the row: deactivate only, configuration and image kept
                    // (QA admin19 FAIL-B), so reactivating restores the product as it was.
                    repository.deactivate(id)
                    ProductDeletion(existing.name, OUTCOME_INACTIVE, staleImageUrl = null)
                } else {
                    repository.deleteWithConfiguration(id)
                    ProductDeletion(existing.name, OUTCOME_DELETED, staleImageUrl = existing.imageUrl)
                }
            }
        deleteImageFile(deletion.staleImageUrl)
        notifyProductChanged(DataChangeOperation.DELETED, id, employeeId)
        return deletion.outcome
    }

    override suspend fun getProductsUpdatedAfter(lastSyncTime: String): List<ProductDto.ProductResponseDto> {
        val parsedDateTime =
            try {
                LocalDateTime.parse(lastSyncTime)
            } catch (e: IllegalArgumentException) {
                throw validationFailed("lastSyncTime must be ISO datetime (e.g., 2024-12-01T10:30:00)")
            }
        val currency = configManager.getDefaultCurrency()
        // The repository leaves vouchers out (product_type <> 'VOUCHER').
        return tx.run { repository.updatedAfter(parsedDateTime).map { it.toResponse(currency) } }
    }

    override suspend fun importProductsCsv(
        employeeId: String,
        csvContent: ByteArray,
        overwrite: Boolean,
    ): InitialSetupDto.CsvImportResultDto {
        logger.info("importProductsCsv: starting CSV import for products")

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
                importProductRow(rowMap, overwrite) { systemSkipped++ }?.let { error ->
                    errors.add("Row $rowNumber: $error")
                    errorCount++
                } ?: run { if (systemSkipped == skippedBefore) successCount++ }
            } catch (e: Exception) {
                logger.error("importProductsCsv: error processing row $rowNumber: ${e.message}", e)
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
                dataType = "PRODUCT",
                success = errorCount == 0,
                message = buildImportMessage(successCount, errorCount, skippedCount),
            )
        return auditor.mutate(
            spec = AuditSpec(context = "importProductsCsv(employeeId=$employeeId)", employeeId = employeeId),
            entryLog = CatalogImportLog.config(ChangeEntityType.PRODUCT, "products", "products"),
        ) { result }
    }

    /** [onSystemSkip] is called when an overwrite row targets a system product, which is left untouched and counts as skipped. */
    private suspend fun importProductRow(
        rowMap: Map<String, String>,
        overwrite: Boolean,
        onSystemSkip: () -> Unit,
    ): String? {
        return try {
            val id = rowMap["id"]?.toLongOrNull()
            val productNumber = rowMap["product_number"] ?: return "Missing 'product_number' column"
            val name = rowMap["name"] ?: return "Missing 'name' column"
            val enName = rowMap["en_name"]?.takeIf { it.isNotBlank() }
            val chName = rowMap["ch_name"]?.takeIf { it.isNotBlank() }
            val description = rowMap["description"]?.takeIf { it.isNotBlank() }
            val price = rowMap["price"]?.toBigDecimalOrNull() ?: return "Invalid 'price' value"
            val categoryId = rowMap["category_id"]?.toIntOrNull() ?: return "Invalid 'category_id' value"
            // No default: the type drives the VAT/DSFinV-K mapping, so a missing one must be chosen
            // explicitly, as in the product editor (FO-54) — a silent FOOD booked drinks as food.
            val rawType = rowMap["product_type"]?.trim()
            if (rawType.isNullOrEmpty()) {
                return "Missing 'product_type' value (one of ${productTypeNames()})"
            }
            val productType =
                ProductType.entries.firstOrNull { it.name.equals(rawType, ignoreCase = true) }
                    ?: return "Invalid 'product_type' value '$rawType' (one of ${productTypeNames()})"
            val isActive = rowMap["is_active"]?.toBoolean() ?: true
            val change =
                ProductChange(
                    productNumber = productNumber,
                    name = name,
                    enName = enName,
                    chName = chName,
                    description = description,
                    price = price.toDecimal(),
                    categoryId = categoryId,
                    productType = productType,
                    isActive = isActive,
                    // A CSV row carries none of these: an overwrite clears them, as it always did.
                    allowCustomPrice = false,
                    imageUrl = null,
                    pfandTypeId = null,
                )

            tx.run(write = true) {
                if (overwrite) {
                    val targetId = id ?: throw IllegalArgumentException("Missing 'id' column")
                    val existing = repository.findById(targetId)
                    if (existing != null && SystemRecords.isSystemProduct(existing.productType.name)) {
                        logger.info("importProductRow: skipping system product id=$targetId")
                        onSystemSkip()
                    } else {
                        requireWritable(change, excludeId = targetId)
                        repository.update(targetId, change)
                    }
                } else {
                    requireWritable(change, excludeId = null)
                    repository.create(change)
                }
            }
            null
        } catch (e: IllegalStateException) {
            if (e.message?.contains("Duplicate") == true) {
                logger.info("importProductRow: product already exists, skipping: ${e.message}")
                null
            } else {
                e.message
            }
        } catch (e: Exception) {
            e.message
        }
    }

    private fun productTypeNames(): String = ProductType.entries.joinToString(", ") { it.name }

    private fun buildImportMessage(
        successCount: Int,
        errorCount: Int,
        skippedCount: Int,
    ): String {
        val parts = mutableListOf<String>()
        if (successCount > 0) parts.add("$successCount imported")
        if (skippedCount > 0) parts.add("$skippedCount skipped (duplicates)")
        if (errorCount > 0) parts.add("$errorCount failed")
        return if (parts.isEmpty()) "No products processed" else "PRODUCT: ${parts.joinToString(", ")}"
    }

    /** Audit row of a product delete: names the product, and says when it was only deactivated. */
    private fun deleteLogData(
        id: Long,
        productName: String,
        outcome: String,
    ): EntryLogData =
        if (outcome == OUTCOME_INACTIVE) {
            EntryLogData(id.toString(), productName, "Deactivated product '$productName' (still referenced by orders or promotions)")
        } else {
            EntryLogData(id.toString(), productName, "Deleted product '$productName'")
        }

    /** Parses a wire price, refusing anything that is not a non-negative decimal with [PosErrorCode.PRICE_INVALID]. */
    private fun requireValidPrice(raw: String): BigDecimal {
        val price = raw.trim().toBigDecimalOrNull()
        if (price == null || price.signum() < 0) {
            throw PosException(PosErrorCode.PRICE_INVALID, HttpStatusCode.BadRequest, "Price must be a non-negative decimal number")
        }
        return price
    }

    /** Refuses to change or delete the voucher article ([SystemRecords]); the voucher bootstrap provisions it directly. */
    private fun requireNotSystemProduct(
        product: ProductRecord,
        action: String,
    ) {
        if (SystemRecords.isSystemProduct(product.productType.name)) {
            throw SystemRecordGuard.protectedRecord("Product", product.name, action)
        }
    }

    /**
     * The shared write rules, in today's order and with today's exceptions (the CSV import recognises
     * "Duplicate"): blank number or name, negative price, unknown category, duplicate number. Must run
     * inside the write transaction, next to the insert or update.
     */
    private fun requireWritable(
        change: ProductChange,
        excludeId: Long?,
    ) {
        if (change.productNumber.isBlank()) throw IllegalArgumentException("productNumber is required")
        if (change.name.isBlank()) throw IllegalArgumentException("name is required")
        if (change.price.isNegative) throw IllegalArgumentException("price must be non-negative")
        categories.byId(change.categoryId) ?: throw NoSuchElementException("ProductCategory not found: ${change.categoryId}")
        if (repository.numberTaken(change.productNumber, excludeId)) {
            throw IllegalStateException("Duplicate product number: ${change.productNumber}")
        }
    }

    private fun productNotFound(id: Long) =
        PosException(
            PosErrorCode.PRODUCT_NOT_FOUND,
            HttpStatusCode.NotFound,
            "Product $id not found",
        )

    private fun validationFailed(msg: String) =
        PosException(
            PosErrorCode.VALIDATION_FAILED,
            HttpStatusCode.BadRequest,
            msg,
        )

    /**
     * Must run inside the write transaction. The update-side Pfand-link guard.
     *
     * - A **backing** product (the deposit charge or the return a Pfand type seeded) belongs to its
     *   type for good: `PfandTypeServiceImpl` finds it again by `pfandTypeId` + flag to reprice or
     *   deactivate it, so an edit that re-points or clears the link would orphan it and make the
     *   next repricing seed a duplicate. The link must come back unchanged.
     * - An **unchanged** link is always accepted, even to a type deactivated since: keeping an
     *   existing assignment is not assigning, and refusing it would make every later edit of the
     *   product fail until the operator clears a field they never touched.
     * - Any **new** link must name an active type, exactly as on create.
     */
    private fun requirePfandLinkChangeAllowed(
        existing: ProductRecord,
        requestedPfandTypeId: Long?,
    ) {
        val currentPfandTypeId = existing.pfandTypeId
        if (existing.isDeposit || existing.isDepositReturn) {
            if (requestedPfandTypeId != currentPfandTypeId) {
                throw validationFailed("A Pfand type's own deposit/return product cannot be moved to another Pfand type")
            }
            return
        }
        if (requestedPfandTypeId == currentPfandTypeId) return
        requireActivePfandType(requestedPfandTypeId)
    }

    /** Must run inside the transaction. Rejects an unknown or inactive Pfand-type link. */
    private fun requireActivePfandType(pfandTypeId: Long?) {
        if (pfandTypeId == null) return
        val type = pfandTypes.findById(pfandTypeId)
        if (type == null || !type.isActive) {
            throw validationFailed("pfandTypeId points to an unknown or inactive Pfand type")
        }
    }

    /** The data-change hint; called only after the write's transaction has committed. */
    private suspend fun notifyProductChanged(
        operation: DataChangeOperation,
        id: Long,
        employeeId: String,
    ) {
        NotificationService.notifyDataChange(ChangeEntityType.PRODUCT, operation, id, excludeEmployeeId = employeeId)
    }

    /** A committed create/update: the response plus the image file it replaced, deleted after the commit. */
    private data class ProductWrite(
        val response: ProductDto.ProductResponseDto,
        val staleImageUrl: String?,
    )

    /** A committed delete: the product's name, the outcome, and the image file to delete after the commit. */
    private data class ProductDeletion(
        val name: String,
        val outcome: String,
        val staleImageUrl: String?,
    )

    private companion object {
        const val OUTCOME_DELETED = "DELETED"
        const val OUTCOME_INACTIVE = "INACTIVE"
    }
}
