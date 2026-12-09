/**
 * Implementation of ProductExtrasService.
 *
 * Throws [PosException] on errors; the global StatusPages handler converts to
 * application/problem+json. Reads run in one [Transactor] transaction; each write runs in
 * [OperationAuditor.mutate], which owns its transaction and writes the entry-log row, with the
 * validation and the duplicate-name pre-check inside it (a refused write still leaves its failure
 * `ERROR` row). Data-change hints leave only after `mutate` returns, i.e. after the commit.
 */
package org.example.project.features.product.data.service

import io.ktor.http.HttpStatusCode
import kotlinx.datetime.LocalDateTime
import org.example.project.core.config.IShopConfigurationManager
import org.example.project.core.domain.dto.product.ProductExtrasDto
import org.example.project.core.domain.dto.setup.InitialSetupDto
import org.example.project.core.domain.enums.setup.LogOperation
import org.example.project.core.domain.enums.websocket.ChangeEntityType
import org.example.project.core.domain.enums.websocket.DataChangeOperation
import org.example.project.core.error.PosErrorCode
import org.example.project.core.websocket.NotificationService
import org.example.project.db.Transactor
import org.example.project.features.product.domain.models.ProductExtrasChange
import org.example.project.features.product.domain.repository.ChoiceGroupRepository
import org.example.project.features.product.domain.repository.ProductExtrasRepository
import org.example.project.features.product.domain.service.ProductExtrasService
import org.example.project.features.product.mapper.toResponse
import org.example.project.infrastructure.errors.PosException
import org.example.project.utils.builder.CsvReader
import org.example.project.utils.errorHandling.AuditSpec
import org.example.project.utils.errorHandling.OperationAuditor
import org.example.project.utils.log.EntryLogConfig
import org.example.project.utils.log.EntryLogData
import org.example.project.utils.toDecimal
import org.slf4j.LoggerFactory
import java.math.BigDecimal

class ProductExtrasServiceImpl(
    private val repository: ProductExtrasRepository,
    private val configManager: IShopConfigurationManager,
    private val choiceGroupRepository: ChoiceGroupRepository,
    private val tx: Transactor,
    private val auditor: OperationAuditor,
) : ProductExtrasService {
    private val logger = LoggerFactory.getLogger(ProductExtrasServiceImpl::class.java)

    override suspend fun getAllExtras(includeInactive: Boolean): List<ProductExtrasDto.ProductExtrasResponseDto> {
        val currency = configManager.getDefaultCurrency()
        return tx.run { repository.list(includeInactive).map { it.toResponse(currency) } }
    }

    override suspend fun getExtraById(id: Int): ProductExtrasDto.ProductExtrasResponseDto {
        val currency = configManager.getDefaultCurrency()
        return tx.run {
            val extra = repository.findById(id) ?: throw extraNotFound(id.toLong())
            extra.toResponse(currency)
        }
    }

    override suspend fun createExtra(
        employeeId: String,
        request: ProductExtrasDto.CreateProductExtrasRequestDto,
    ): ProductExtrasDto.ProductExtrasResponseDto {
        val currency = configManager.getDefaultCurrency()
        val response =
            auditor.mutate(
                spec = AuditSpec(context = "createExtra(employeeId=$employeeId)", employeeId = employeeId),
                entryLog =
                    EntryLogConfig(
                        logType = ChangeEntityType.PRODUCT_EXTRA,
                        logOperation = LogOperation.CREATE,
                        extractLogData = { dto ->
                            EntryLogData(dto.id.toString(), dto.name, "Created product extra '${dto.name}'")
                        },
                    ),
            ) {
                val price = requireValidPrice(request.price)
                try {
                    request.validate()
                } catch (e: IllegalArgumentException) {
                    throw validationFailed(e.message ?: "Invalid request")
                }

                val change =
                    ProductExtrasChange(
                        name = request.name.trim(),
                        enName = null,
                        chName = null,
                        price = price.toDecimal(),
                        isActive = request.isActive,
                    )
                requireWritable(change, excludeId = null)
                repository.create(change).toResponse(currency)
            }
        notifyExtraChanged(DataChangeOperation.CREATED, response.id, employeeId)
        return response
    }

    override suspend fun updateExtra(
        employeeId: String,
        id: Int,
        request: ProductExtrasDto.UpdateProductExtrasRequestDto,
    ): ProductExtrasDto.ProductExtrasResponseDto {
        val currency = configManager.getDefaultCurrency()
        val write =
            auditor.mutate(
                spec = AuditSpec(context = "updateExtra(id=$id, employeeId=$employeeId)", employeeId = employeeId),
                entryLog =
                    EntryLogConfig(
                        logType = ChangeEntityType.PRODUCT_EXTRA,
                        logOperation = LogOperation.UPDATE,
                        extractLogData = { write ->
                            EntryLogData(write.response.id.toString(), write.response.name, "Updated product extra '${write.response.name}'")
                        },
                    ),
            ) {
                val price = requireValidPrice(request.price)
                try {
                    request.validate()
                } catch (e: IllegalArgumentException) {
                    throw validationFailed(e.message ?: "Invalid request")
                }
                val existing = repository.findById(id) ?: throw extraNotFound(id.toLong())
                val wasActive = existing.isActive
                if (wasActive && !request.isActive) requireNoRequiredGroupNeeds(id, existing.name)

                val change =
                    ProductExtrasChange(
                        name = request.name.trim(),
                        enName = request.en,
                        chName = request.ch,
                        price = price.toDecimal(),
                        isActive = request.isActive,
                    )
                requireWritable(change, excludeId = id)
                val updated = repository.update(id, change) ?: throw extraNotFound(id.toLong())

                val touchedGroupIds = if (wasActive != request.isActive) touchGroupsPlacing(id) else emptyList()
                ExtraWrite(updated.toResponse(currency), touchedGroupIds)
            }
        notifyExtraChanged(DataChangeOperation.UPDATED, id, employeeId)
        notifyGroupsChanged(write.touchedGroupIds, employeeId)
        return write.response
    }

    override suspend fun deleteExtra(
        employeeId: String,
        id: Int,
    ): String {
        val deletion =
            auditor.mutate(
                spec = AuditSpec(context = "deleteExtra(id=$id, employeeId=$employeeId)", employeeId = employeeId),
                entryLog =
                    EntryLogConfig(
                        logType = ChangeEntityType.PRODUCT_EXTRA,
                        logOperation = LogOperation.DELETE,
                        extractLogData = { deleted ->
                            EntryLogData(id.toString(), deleted.name, "Deleted product extra '${deleted.name}'")
                        },
                    ),
            ) {
                val existing = repository.findById(id) ?: throw extraNotFound(id.toLong())
                if (existing.isActive) requireNoRequiredGroupNeeds(id, existing.name)
                if (!repository.deactivate(id)) throw extraNotFound(id.toLong())
                ExtraDeletion(existing.name, touchGroupsPlacing(id))
            }
        notifyGroupsChanged(deletion.touchedGroupIds, employeeId)
        notifyExtraChanged(DataChangeOperation.DELETED, id, employeeId)
        return deletion.name
    }

    override suspend fun getExtrasUpdatedAfter(lastSyncTime: String): List<ProductExtrasDto.ProductExtrasResponseDto> {
        val parsedDateTime =
            try {
                LocalDateTime.parse(lastSyncTime)
            } catch (e: IllegalArgumentException) {
                throw validationFailed("lastSyncTime must be ISO datetime (e.g., 2024-12-01T10:30:00)")
            }
        val currency = configManager.getDefaultCurrency()
        return tx.run { repository.updatedAfter(parsedDateTime).map { it.toResponse(currency) } }
    }

    override suspend fun importExtrasCsv(
        employeeId: String,
        csvContent: ByteArray,
        overwrite: Boolean,
    ): InitialSetupDto.CsvImportResultDto {
        logger.info("importExtrasCsv: starting CSV import for product extras")

        val csvData = CsvReader.parseCsvBytes(csvContent, delimiter = ';', hasHeader = true)
        if (csvData.isEmpty()) throw validationFailed("CSV file is empty or could not be parsed")

        var successCount = 0
        var errorCount = 0
        val errors = mutableListOf<String>()

        csvData.forEachIndexed { index, rowMap ->
            val rowNumber = index + 2
            try {
                importExtrasRow(rowMap, overwrite)?.let { error ->
                    errors.add("Row $rowNumber: $error")
                    errorCount++
                } ?: run { successCount++ }
            } catch (e: Exception) {
                logger.error("importExtrasCsv: error processing row $rowNumber: ${e.message}", e)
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
                dataType = "EXTRAS",
                success = errorCount == 0,
                message = buildImportMessage(successCount, errorCount, skippedCount),
            )
        return auditor.mutate(
            spec = AuditSpec(context = "importExtrasCsv(employeeId=$employeeId)", employeeId = employeeId),
            entryLog = CatalogImportLog.config(ChangeEntityType.PRODUCT_EXTRA, "extras", "product extras"),
        ) { result }
    }

    private suspend fun importExtrasRow(
        rowMap: Map<String, String>,
        overwrite: Boolean,
    ): String? {
        return try {
            val id = rowMap["id"]?.toIntOrNull()
            val name = rowMap["name"] ?: return "Missing 'name' column"
            val enName = rowMap["en_name"]?.takeIf { it.isNotBlank() }
            val chName = rowMap["ch_name"]?.takeIf { it.isNotBlank() }
            val price = rowMap["price"]?.toBigDecimalOrNull() ?: return "Invalid 'price' value"
            val isActive = rowMap["is_active"]?.toBoolean() ?: true
            val change = ProductExtrasChange(name, enName, chName, price.toDecimal(), isActive)

            tx.run(write = true) {
                if (overwrite) {
                    val targetId = id ?: throw IllegalArgumentException("Missing 'id' column")
                    requireWritable(change, excludeId = targetId)
                    repository.update(targetId, change)
                } else {
                    requireWritable(change, excludeId = null)
                    repository.create(change)
                }
            }
            null
        } catch (e: IllegalStateException) {
            if (e.message?.contains("Duplicate") == true) {
                logger.info("importExtrasRow: extra already exists, skipping: ${e.message}")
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
        return if (parts.isEmpty()) "No extras processed" else "EXTRAS: ${parts.joinToString(", ")}"
    }

    /** Parses a wire price, refusing anything that is not a non-negative decimal with [PosErrorCode.PRICE_INVALID]. */
    private fun requireValidPrice(raw: String): BigDecimal {
        val price = raw.trim().toBigDecimalOrNull()
        if (price == null || price.signum() < 0) {
            throw PosException(PosErrorCode.PRICE_INVALID, HttpStatusCode.BadRequest, "Price must be a non-negative decimal number")
        }
        return price
    }

    /**
     * Server half of the NOTE-c21 guard: an extra that a required choice group cannot do without
     * must not stop being offered. Must run inside the write transaction.
     */
    private fun requireNoRequiredGroupNeeds(
        id: Int,
        name: String,
    ) {
        val broken = choiceGroupRepository.groupsBrokenByWithdrawingOption(id)
        if (broken.isEmpty()) return
        throw PosException(
            PosErrorCode.CHOICE_GROUP_OPTION_REQUIRED,
            HttpStatusCode.Conflict,
            "Extra '$name' is needed by required choice group(s) " +
                broken.joinToString { "'${it.name}'" } +
                ": without it they offer fewer options than their minimum",
        )
    }

    /**
     * The shared write rules (blank name, negative price, duplicate name), in today's order and with
     * today's exceptions. Must run inside the write transaction, next to the insert or update.
     */
    private fun requireWritable(
        change: ProductExtrasChange,
        excludeId: Int?,
    ) {
        if (change.name.isBlank()) throw IllegalArgumentException("name is required")
        if (change.price.isNegative) throw IllegalArgumentException("price must be non-negative")
        if (repository.nameTaken(change.name, excludeId)) throw IllegalStateException("Duplicate extra name: ${change.name}")
    }

    /**
     * The groups placing extra [id] now offer one option more or fewer: bump them for delta sync and
     * return their ids, ascending, for the hints sent after the commit. Must run inside the write transaction.
     */
    private fun touchGroupsPlacing(id: Int): List<Int> = choiceGroupRepository.touchGroupsContainingOption(id).sorted()

    /** The data-change hint; called only after the write's transaction has committed. */
    private suspend fun notifyExtraChanged(
        operation: DataChangeOperation,
        id: Int,
        employeeId: String,
    ) {
        NotificationService.notifyDataChange(ChangeEntityType.PRODUCT_EXTRA, operation, id.toLong(), excludeEmployeeId = employeeId)
    }

    private suspend fun notifyGroupsChanged(
        groupIds: List<Int>,
        employeeId: String,
    ) {
        groupIds.forEach { groupId ->
            NotificationService.notifyDataChange(
                ChangeEntityType.CHOICE_GROUP,
                DataChangeOperation.UPDATED,
                groupId.toLong(),
                excludeEmployeeId = employeeId,
            )
        }
    }

    private fun extraNotFound(id: Long) =
        PosException(
            PosErrorCode.EXTRA_NOT_FOUND,
            HttpStatusCode.NotFound,
            "Extra $id not found",
        )

    private fun validationFailed(msg: String) =
        PosException(
            PosErrorCode.VALIDATION_FAILED,
            HttpStatusCode.BadRequest,
            msg,
        )

    /** A committed create/update: the response plus the choice groups whose option list changed with it. */
    private data class ExtraWrite(
        val response: ProductExtrasDto.ProductExtrasResponseDto,
        val touchedGroupIds: List<Int>,
    )

    /** A committed delete: the deleted extra's name plus the choice groups that placed it. */
    private data class ExtraDeletion(
        val name: String,
        val touchedGroupIds: List<Int>,
    )
}
