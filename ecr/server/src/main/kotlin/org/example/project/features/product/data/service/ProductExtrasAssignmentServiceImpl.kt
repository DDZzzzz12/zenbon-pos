/**
 * Implementation of ProductExtrasAssignmentService.
 *
 * Throws [PosException] on errors; the global StatusPages handler converts to
 * application/problem+json. Reads run in one [Transactor] transaction; each write runs in
 * [OperationAuditor.mutate], which owns its transaction and writes the entry-log row (a refused write,
 * such as the unknown pair's 404, still leaves its failure `ERROR` row). The data-change hint leaves
 * only after `mutate` returns, i.e. after the commit.
 */
package org.example.project.features.product.data.service

import io.ktor.http.HttpStatusCode
import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.dto.product.ProductExtrasAssignmentDto
import org.example.project.core.domain.enums.setup.LogOperation
import org.example.project.core.domain.enums.websocket.ChangeEntityType
import org.example.project.core.domain.enums.websocket.DataChangeOperation
import org.example.project.core.error.PosErrorCode
import org.example.project.core.websocket.NotificationService
import org.example.project.db.Transactor
import org.example.project.features.product.domain.models.ProductExtrasAssignment
import org.example.project.features.product.domain.repository.ProductExtrasAssignmentRepository
import org.example.project.features.product.domain.repository.ProductRepository
import org.example.project.features.product.domain.service.ProductExtrasAssignmentService
import org.example.project.infrastructure.errors.PosException
import org.example.project.utils.errorHandling.AuditSpec
import org.example.project.utils.errorHandling.OperationAuditor
import org.example.project.utils.log.EntryLogConfig
import org.example.project.utils.log.EntryLogData
import org.slf4j.LoggerFactory

class ProductExtrasAssignmentServiceImpl(
    private val repository: ProductExtrasAssignmentRepository,
    private val products: ProductRepository,
    private val tx: Transactor,
    private val auditor: OperationAuditor,
) : ProductExtrasAssignmentService {
    private val logger = LoggerFactory.getLogger(ProductExtrasAssignmentServiceImpl::class.java)

    override suspend fun getAllAssignments(includeInactive: Boolean?): ProductExtrasAssignmentDto.ListResponseDto =
        tx.run {
            listResponse(repository.list(includeInactive))
        }

    override suspend fun getAssignmentsForProduct(productId: Long): List<ProductExtrasAssignmentDto.ResponseDto> =
        tx.run {
            repository.listForProduct(productId).map { it.toResponse() }
        }

    override suspend fun assignExtrasToProduct(
        employeeId: String,
        productId: Long,
        extrasIds: List<Int>,
    ): List<ProductExtrasAssignmentDto.ResponseDto> {
        logger.info("assignExtrasToProduct: productId={}, extrasCount={}, employeeId={}", productId, extrasIds.size, employeeId)
        val created =
            auditor.mutate(
                spec = AuditSpec(context = "assignExtrasToProduct(productId=$productId, employeeId=$employeeId)", employeeId = employeeId),
                entryLog =
                    EntryLogConfig(
                        logType = ChangeEntityType.PRODUCT_EXTRAS_ASSIGNMENT,
                        logOperation = LogOperation.CREATE,
                        extractLogData = { _ ->
                            EntryLogData(
                                productId.toString(),
                                extrasIds.joinToString(";"),
                                "Assigned ${extrasIds.size} extras to product #$productId",
                            )
                        },
                    ),
            ) {
                extrasIds.filter { extrasId -> repository.createIfAbsent(productId, extrasId) }
            }
        notifyAssignmentChanged(DataChangeOperation.CREATED, productId.toString(), employeeId)
        return created.map { extrasId -> ProductExtrasAssignment(productId, extrasId).toResponse() }
    }

    override suspend fun bulkAssignExtrasToCategory(
        employeeId: String,
        categoryId: Int,
        extrasIds: List<Int>,
    ): ProductExtrasAssignmentDto.BulkAssignResultDto {
        logger.info("bulkAssignExtrasToCategory: categoryId={}, extrasCount={}, employeeId={}", categoryId, extrasIds.size, employeeId)
        val result =
            auditor.mutate(
                spec = AuditSpec(context = "bulkAssignExtrasToCategory(categoryId=$categoryId, employeeId=$employeeId)", employeeId = employeeId),
                entryLog =
                    EntryLogConfig(
                        logType = ChangeEntityType.PRODUCT_EXTRAS_ASSIGNMENT,
                        logOperation = LogOperation.CREATE,
                        extractLogData = { _ ->
                            EntryLogData(
                                categoryId.toString(),
                                extrasIds.joinToString(";"),
                                "Bulk assigned ${extrasIds.size} extras to all products in category #$categoryId",
                            )
                        },
                    ),
            ) {
                val productIds = products.idsInCategory(categoryId)
                var assigned = 0
                var skipped = 0
                for (productId in productIds) {
                    for (extrasId in extrasIds) {
                        if (repository.createIfAbsent(productId, extrasId)) assigned++ else skipped++
                    }
                }
                ProductExtrasAssignmentDto.BulkAssignResultDto(assigned = assigned, skipped = skipped, totalProducts = productIds.size)
            }
        notifyAssignmentChanged(DataChangeOperation.CREATED, categoryId.toString(), employeeId)
        return result
    }

    override suspend fun removeExtrasFromProduct(
        employeeId: String,
        productId: Long,
        extrasId: Int,
    ) {
        logger.info("removeExtrasFromProduct: productId={}, extrasId={}, employeeId={}", productId, extrasId, employeeId)
        auditor.mutate(
            spec = AuditSpec(context = "removeExtrasFromProduct(productId=$productId, extrasId=$extrasId, employeeId=$employeeId)", employeeId = employeeId),
            entryLog =
                EntryLogConfig(
                    logType = ChangeEntityType.PRODUCT_EXTRAS_ASSIGNMENT,
                    logOperation = LogOperation.DELETE,
                    extractLogData = { _: Unit ->
                        EntryLogData(
                            productId.toString(),
                            extrasId.toString(),
                            "Removed extras #$extrasId from product #$productId",
                        )
                    },
                ),
        ) {
            if (!repository.delete(productId, extrasId)) throw assignmentNotFound(productId, extrasId)
        }
        notifyAssignmentChanged(DataChangeOperation.DELETED, productId.toString(), employeeId)
    }

    override suspend fun bulkRemoveExtrasFromCategory(
        employeeId: String,
        categoryId: Int,
        extrasId: Int,
    ) {
        logger.info("bulkRemoveExtrasFromCategory: categoryId={}, extrasId={}, employeeId={}", categoryId, extrasId, employeeId)
        auditor.mutate(
            spec =
                AuditSpec(
                    context = "bulkRemoveExtrasFromCategory(categoryId=$categoryId, extrasId=$extrasId, employeeId=$employeeId)",
                    employeeId = employeeId,
                ),
            entryLog =
                EntryLogConfig(
                    logType = ChangeEntityType.PRODUCT_EXTRAS_ASSIGNMENT,
                    logOperation = LogOperation.DELETE,
                    extractLogData = { _: Unit ->
                        EntryLogData(
                            categoryId.toString(),
                            extrasId.toString(),
                            "Removed extras #$extrasId from all products in category #$categoryId",
                        )
                    },
                ),
        ) {
            repository.deleteForProducts(products.idsInCategory(categoryId), extrasId)
        }
        notifyAssignmentChanged(DataChangeOperation.DELETED, categoryId.toString(), employeeId)
    }

    override suspend fun getAssignmentsUpdatedAfter(lastSyncTime: String): ProductExtrasAssignmentDto.ListResponseDto {
        val localDateTime =
            try {
                LocalDateTime.parse(lastSyncTime)
            } catch (e: IllegalArgumentException) {
                throw validationFailed("lastSyncTime must be ISO-8601 datetime")
            }
        return tx.run { listResponse(repository.updatedAfter(localDateTime)) }
    }

    private suspend fun notifyAssignmentChanged(
        operation: DataChangeOperation,
        entityId: String,
        employeeId: String,
    ) = NotificationService.notifyDataChange(
        ChangeEntityType.PRODUCT_EXTRAS_ASSIGNMENT,
        operation,
        entityId = entityId,
        excludeEmployeeId = employeeId,
    )

    private fun listResponse(assignments: List<ProductExtrasAssignment>): ProductExtrasAssignmentDto.ListResponseDto {
        val items = assignments.map { it.toResponse() }
        return ProductExtrasAssignmentDto.ListResponseDto(items = items, totalCount = items.size)
    }

    private fun ProductExtrasAssignment.toResponse() = ProductExtrasAssignmentDto.ResponseDto(productId = productId, extrasId = extrasId, updatedAt = "")

    // emu20 FAIL-A: an unknown pair used to escape as NoSuchElementException → 500 + ERROR log.
    private fun assignmentNotFound(
        productId: Long,
        extrasId: Int,
    ) = PosException(
        PosErrorCode.RESOURCE_NOT_FOUND,
        HttpStatusCode.NotFound,
        "Extra #$extrasId is not assigned to product #$productId",
    )

    private fun validationFailed(msg: String) =
        PosException(
            PosErrorCode.VALIDATION_FAILED,
            HttpStatusCode.BadRequest,
            msg,
        )
}
