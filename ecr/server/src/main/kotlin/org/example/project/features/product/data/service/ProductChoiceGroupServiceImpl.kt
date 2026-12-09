/**
 * Implementation of ProductChoiceGroupService.
 *
 * Throws [PosException] on errors; the global StatusPages handler converts to
 * application/problem+json. Reads run in one [Transactor] transaction; each write runs in
 * [OperationAuditor.mutate], which owns its transaction and writes the entry-log row, with the
 * validation inside it (a refused write still leaves its failure `ERROR` row). The data-change hint
 * leaves only after `mutate` returns, i.e. after the commit.
 */
package org.example.project.features.product.data.service

import io.ktor.http.HttpStatusCode
import kotlinx.datetime.LocalDateTime
import org.example.project.core.config.IShopConfigurationManager
import org.example.project.core.domain.dto.product.ProductChoiceGroupDto
import org.example.project.core.domain.enums.setup.LogOperation
import org.example.project.core.domain.enums.websocket.ChangeEntityType
import org.example.project.core.domain.enums.websocket.DataChangeOperation
import org.example.project.core.error.PosErrorCode
import org.example.project.core.websocket.NotificationService
import org.example.project.db.Transactor
import org.example.project.features.product.domain.models.ProductChoiceGroupRecord
import org.example.project.features.product.domain.repository.ChoiceGroupRepository
import org.example.project.features.product.domain.repository.ProductChoiceGroupRepository
import org.example.project.features.product.domain.repository.ProductRepository
import org.example.project.features.product.domain.service.ProductChoiceGroupService
import org.example.project.infrastructure.errors.PosException
import org.example.project.utils.errorHandling.AuditSpec
import org.example.project.utils.errorHandling.OperationAuditor
import org.example.project.utils.log.EntryLogConfig
import org.example.project.utils.log.EntryLogData

class ProductChoiceGroupServiceImpl(
    private val links: ProductChoiceGroupRepository,
    private val groups: ChoiceGroupRepository,
    private val products: ProductRepository,
    private val assembler: ChoiceGroupResponseAssembler,
    private val configManager: IShopConfigurationManager,
    private val tx: Transactor,
    private val auditor: OperationAuditor,
) : ProductChoiceGroupService {
    override suspend fun getForProduct(productId: Long): ProductChoiceGroupDto.ProductGroupsResponseDto {
        val currency = configManager.getDefaultCurrency()
        return tx.run {
            val groupIds = links.getGroupIdsForProduct(productId)
            val found = groups.findByIds(groupIds)
            val responses = assembler.toResponses(groupIds.mapNotNull { gid -> found[gid]?.takeIf { it.isActive } }, currency)
            ProductChoiceGroupDto.ProductGroupsResponseDto(productId = productId, groups = responses)
        }
    }

    override suspend fun getAll(): ProductChoiceGroupDto.ListResponseDto = tx.run { listResponse(links.list()) }

    override suspend fun attach(
        employeeId: String,
        request: ProductChoiceGroupDto.AttachRequestDto,
    ): ProductChoiceGroupDto.ListResponseDto {
        val response =
            auditor.mutate(
                spec =
                    AuditSpec(
                        context = "attachProductChoiceGroups(employeeId=$employeeId, productId=${request.productId})",
                        employeeId = employeeId,
                    ),
                entryLog =
                    EntryLogConfig(
                        logType = ChangeEntityType.PRODUCT_CHOICE_GROUP,
                        logOperation = LogOperation.UPDATE,
                        extractLogData = { dto ->
                            EntryLogData(
                                request.productId.toString(),
                                "Product ${request.productId}",
                                "Attached ${dto.totalCount} choice group(s) to product ${request.productId}",
                            )
                        },
                    ),
            ) {
                try {
                    request.validate()
                } catch (e: IllegalArgumentException) {
                    throw validationFailed(e.message ?: "Invalid request")
                }

                if (products.findById(request.productId) == null) throw validationFailed("Unknown product ${request.productId}")
                requireKnownGroups(request.groupIds)
                links.replaceForProduct(request.productId, request.groupIds)
                listResponse(links.listForProduct(request.productId))
            }
        NotificationService.notifyDataChange(
            ChangeEntityType.PRODUCT_CHOICE_GROUP,
            DataChangeOperation.UPDATED,
            request.productId,
            excludeEmployeeId = employeeId,
        )
        return response
    }

    override suspend fun bulkAttachToCategory(
        employeeId: String,
        categoryId: Int,
        groupIds: List<Int>,
    ): ProductChoiceGroupDto.BulkAttachResultDto {
        val result =
            auditor.mutate(
                spec = AuditSpec(context = "bulkAttachChoiceGroupsToCategory(categoryId=$categoryId, employeeId=$employeeId)", employeeId = employeeId),
                entryLog =
                    EntryLogConfig(
                        logType = ChangeEntityType.PRODUCT_CHOICE_GROUP,
                        logOperation = LogOperation.CREATE,
                        extractLogData = { _ ->
                            EntryLogData(
                                categoryId.toString(),
                                groupIds.joinToString(";"),
                                "Bulk attached ${groupIds.size} choice group(s) to all products in category #$categoryId",
                            )
                        },
                    ),
            ) {
                requireKnownGroups(groupIds)
                val productIds = products.idsInCategory(categoryId)
                var assigned = 0
                var skipped = 0
                for (productId in productIds) {
                    for (groupId in groupIds) {
                        if (links.attachIfAbsent(productId, groupId)) assigned++ else skipped++
                    }
                }
                ProductChoiceGroupDto.BulkAttachResultDto(assigned = assigned, skipped = skipped, totalProducts = productIds.size)
            }
        // Batch notification: null entityId tells the client to clear+resync all
        // product-choice-group links. Do NOT pass categoryId here (client would treat it as a productId).
        NotificationService.notifyDataChange(
            ChangeEntityType.PRODUCT_CHOICE_GROUP,
            DataChangeOperation.CREATED,
            entityId = null,
            excludeEmployeeId = employeeId,
        )
        return result
    }

    override suspend fun bulkRemoveFromCategory(
        employeeId: String,
        categoryId: Int,
        groupId: Int,
    ) {
        auditor.mutate(
            spec =
                AuditSpec(
                    context = "bulkRemoveChoiceGroupFromCategory(categoryId=$categoryId, groupId=$groupId, employeeId=$employeeId)",
                    employeeId = employeeId,
                ),
            entryLog =
                EntryLogConfig(
                    logType = ChangeEntityType.PRODUCT_CHOICE_GROUP,
                    logOperation = LogOperation.DELETE,
                    extractLogData = { _: Unit ->
                        EntryLogData(
                            categoryId.toString(),
                            groupId.toString(),
                            "Removed choice group #$groupId from all products in category #$categoryId",
                        )
                    },
                ),
        ) {
            links.deleteForProducts(products.idsInCategory(categoryId), groupId)
        }
        // Batch notification: null entityId → client clears+resyncs all links.
        NotificationService.notifyDataChange(
            ChangeEntityType.PRODUCT_CHOICE_GROUP,
            DataChangeOperation.DELETED,
            entityId = null,
            excludeEmployeeId = employeeId,
        )
    }

    override suspend fun getUpdatedAfter(lastSyncTime: String): ProductChoiceGroupDto.ListResponseDto {
        val parsedDateTime =
            try {
                LocalDateTime.parse(lastSyncTime)
            } catch (e: IllegalArgumentException) {
                throw validationFailed("lastSyncTime must be ISO datetime (e.g., 2024-12-01T10:30:00)")
            }
        return tx.run { listResponse(links.updatedAfter(parsedDateTime)) }
    }

    /** A link to a group that does not exist would fail on its foreign key as a 500; refuse it as a 400 instead. */
    private fun requireKnownGroups(groupIds: List<Int>) {
        val unknown = groupIds - groups.findByIds(groupIds).keys
        if (unknown.isNotEmpty()) throw validationFailed("Unknown choice group(s): ${unknown.joinToString()}")
    }

    private fun listResponse(records: List<ProductChoiceGroupRecord>): ProductChoiceGroupDto.ListResponseDto {
        val items = records.map { it.toResponse() }
        return ProductChoiceGroupDto.ListResponseDto(items = items, totalCount = items.size)
    }

    private fun ProductChoiceGroupRecord.toResponse(): ProductChoiceGroupDto.ResponseDto =
        ProductChoiceGroupDto.ResponseDto(
            productId = productId,
            groupId = groupId,
            sortPosition = sortPosition,
            updatedAt = updatedAt.toString(),
        )

    private fun validationFailed(msg: String) =
        PosException(
            PosErrorCode.VALIDATION_FAILED,
            HttpStatusCode.BadRequest,
            msg,
        )
}
