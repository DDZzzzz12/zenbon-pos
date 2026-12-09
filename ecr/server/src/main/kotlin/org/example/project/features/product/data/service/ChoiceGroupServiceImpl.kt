/**
 * Implementation of ChoiceGroupService.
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
import org.example.project.core.domain.dto.product.ChoiceGroupDto
import org.example.project.core.domain.enums.setup.LogOperation
import org.example.project.core.domain.enums.websocket.ChangeEntityType
import org.example.project.core.domain.enums.websocket.DataChangeOperation
import org.example.project.core.error.PosErrorCode
import org.example.project.core.websocket.NotificationService
import org.example.project.db.Transactor
import org.example.project.features.product.domain.models.ChoiceGroupChange
import org.example.project.features.product.domain.models.NewChoiceGroupOption
import org.example.project.features.product.domain.repository.ChoiceGroupRepository
import org.example.project.features.product.domain.service.ChoiceGroupService
import org.example.project.infrastructure.errors.PosException
import org.example.project.utils.errorHandling.AuditSpec
import org.example.project.utils.errorHandling.OperationAuditor
import org.example.project.utils.log.EntryLogConfig
import org.example.project.utils.log.EntryLogData
import org.example.project.utils.toDecimal

class ChoiceGroupServiceImpl(
    private val repository: ChoiceGroupRepository,
    private val assembler: ChoiceGroupResponseAssembler,
    private val configManager: IShopConfigurationManager,
    private val tx: Transactor,
    private val auditor: OperationAuditor,
) : ChoiceGroupService {
    override suspend fun getAll(includeInactive: Boolean): ChoiceGroupDto.ListResponseDto {
        val currency = configManager.getDefaultCurrency()
        return tx.run { listResponse(assembler.toResponses(repository.list(includeInactive), currency)) }
    }

    override suspend fun getById(id: Int): ChoiceGroupDto.ChoiceGroupResponseDto {
        val currency = configManager.getDefaultCurrency()
        return tx.run {
            val group = repository.findById(id) ?: throw groupNotFound(id)
            assembler.toResponse(group, currency)
        }
    }

    override suspend fun create(
        employeeId: String,
        request: ChoiceGroupDto.CreateChoiceGroupRequestDto,
    ): ChoiceGroupDto.ChoiceGroupResponseDto {
        val currency = configManager.getDefaultCurrency()
        val response =
            auditor.mutate(
                spec = AuditSpec(context = "createChoiceGroup(employeeId=$employeeId)", employeeId = employeeId),
                entryLog =
                    EntryLogConfig(
                        logType = ChangeEntityType.CHOICE_GROUP,
                        logOperation = LogOperation.CREATE,
                        extractLogData = { dto ->
                            EntryLogData(dto.id.toString(), dto.name, "Created choice group '${dto.name}'")
                        },
                    ),
            ) {
                validate { request.validate() }
                val change =
                    ChoiceGroupChange(
                        name = request.name.trim(),
                        enName = request.en,
                        chName = request.ch,
                        minSelections = request.minSelections,
                        maxSelections = request.maxSelections,
                        isActive = request.isActive,
                    )
                val group = repository.create(change)
                repository.replaceOptions(group.id, request.options.toPlacements())
                assembler.toResponse(reread(group.id), currency)
            }
        notifyGroupChanged(DataChangeOperation.CREATED, response.id, employeeId)
        return response
    }

    override suspend fun update(
        employeeId: String,
        id: Int,
        request: ChoiceGroupDto.UpdateChoiceGroupRequestDto,
    ): ChoiceGroupDto.ChoiceGroupResponseDto {
        val currency = configManager.getDefaultCurrency()
        val response =
            auditor.mutate(
                spec = AuditSpec(context = "updateChoiceGroup(id=$id, employeeId=$employeeId)", employeeId = employeeId),
                entryLog =
                    EntryLogConfig(
                        logType = ChangeEntityType.CHOICE_GROUP,
                        logOperation = LogOperation.UPDATE,
                        extractLogData = { dto ->
                            EntryLogData(dto.id.toString(), dto.name, "Updated choice group '${dto.name}'")
                        },
                    ),
            ) {
                validate { request.validate() }
                val change =
                    ChoiceGroupChange(
                        name = request.name.trim(),
                        enName = request.en,
                        chName = request.ch,
                        minSelections = request.minSelections,
                        maxSelections = request.maxSelections,
                        isActive = request.isActive,
                    )
                repository.update(id, change) ?: throw groupNotFound(id)
                repository.replaceOptions(id, request.options.toPlacements())
                assembler.toResponse(reread(id), currency)
            }
        notifyGroupChanged(DataChangeOperation.UPDATED, id, employeeId)
        return response
    }

    override suspend fun delete(
        employeeId: String,
        id: Int,
    ): String {
        val name =
            auditor.mutate(
                spec = AuditSpec(context = "deleteChoiceGroup(id=$id, employeeId=$employeeId)", employeeId = employeeId),
                entryLog =
                    EntryLogConfig(
                        logType = ChangeEntityType.CHOICE_GROUP,
                        logOperation = LogOperation.DELETE,
                        extractLogData = { name ->
                            EntryLogData(id.toString(), name, "Deleted choice group '$name'")
                        },
                    ),
            ) {
                val group = repository.findById(id) ?: throw groupNotFound(id)
                if (!repository.softDelete(id)) throw groupNotFound(id)
                group.name
            }
        notifyGroupChanged(DataChangeOperation.DELETED, id, employeeId)
        return name
    }

    override suspend fun getUpdatedAfter(lastSyncTime: String): ChoiceGroupDto.ListResponseDto {
        val parsedDateTime =
            try {
                LocalDateTime.parse(lastSyncTime)
            } catch (e: IllegalArgumentException) {
                throw validationFailed("lastSyncTime must be ISO datetime (e.g., 2024-12-01T10:30:00)")
            }
        val currency = configManager.getDefaultCurrency()
        return tx.run { listResponse(assembler.toResponses(repository.updatedAfter(parsedDateTime), currency)) }
    }

    private fun listResponse(items: List<ChoiceGroupDto.ChoiceGroupResponseDto>) = ChoiceGroupDto.ListResponseDto(items = items, totalCount = items.size)

    /** Runs a request's own `validate()`, turning its refusal into today's 400. */
    private inline fun validate(check: () -> Unit) {
        try {
            check()
        } catch (e: IllegalArgumentException) {
            throw validationFailed(e.message ?: "Invalid request")
        }
    }

    /** The wire placements as the repository writes them; the delta is parsed exactly as before. */
    private fun List<ChoiceGroupDto.OptionRequestDto>.toPlacements(): List<NewChoiceGroupOption> =
        map { NewChoiceGroupOption(it.optionId, it.priceDelta.toBigDecimal().toDecimal(), it.sortPosition, it.isDefault) }

    private fun reread(id: Int) = checkNotNull(repository.findById(id)) { "Choice group $id vanished after its write" }

    /** The data-change hint; called only after the write's transaction has committed. */
    private suspend fun notifyGroupChanged(
        operation: DataChangeOperation,
        id: Int,
        employeeId: String,
    ) {
        NotificationService.notifyDataChange(ChangeEntityType.CHOICE_GROUP, operation, id.toLong(), excludeEmployeeId = employeeId)
    }

    private fun groupNotFound(id: Int) =
        PosException(
            PosErrorCode.CHOICE_GROUP_NOT_FOUND,
            HttpStatusCode.NotFound,
            "Choice group $id not found",
        )

    private fun validationFailed(msg: String) =
        PosException(
            PosErrorCode.VALIDATION_FAILED,
            HttpStatusCode.BadRequest,
            msg,
        )
}
