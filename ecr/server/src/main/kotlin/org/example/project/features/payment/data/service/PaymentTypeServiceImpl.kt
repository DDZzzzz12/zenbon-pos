package org.example.project.features.payment.data.service

import io.ktor.http.HttpStatusCode
import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.dto.payment.PaymentTypeDto
import org.example.project.core.domain.enums.setup.LogOperation
import org.example.project.core.domain.enums.websocket.ChangeEntityType
import org.example.project.core.domain.enums.websocket.DataChangeOperation
import org.example.project.core.error.PosErrorCode
import org.example.project.core.websocket.NotificationService
import org.example.project.db.Transactor
import org.example.project.features.payment.domain.repository.PaymentTypeRepository
import org.example.project.features.payment.domain.service.PaymentTypeService
import org.example.project.features.payment.mapper.toListResponse
import org.example.project.features.payment.mapper.toResponse
import org.example.project.features.payment.mapper.toSummaryList
import org.example.project.infrastructure.errors.PosException
import org.example.project.utils.errorHandling.AuditSpec
import org.example.project.utils.errorHandling.OperationAuditor
import org.example.project.utils.log.EntryLogConfig
import org.example.project.utils.log.EntryLogData
import org.slf4j.LoggerFactory

/**
 * Concrete implementation of PaymentTypeService.
 *
 * Throws [PosException] on errors; the global StatusPages handler converts to
 * application/problem+json. Reads run in one [Transactor] transaction; each write runs in
 * [OperationAuditor.mutate], which owns its transaction and writes the entry-log row. The data-change
 * hint is sent only after `mutate` returns, i.e. after the commit: a hint sent from inside the
 * transaction can reach clients before the row is visible, or announce a row the rollback removes.
 */
class PaymentTypeServiceImpl(
    private val paymentTypeRepository: PaymentTypeRepository,
    private val tx: Transactor,
    private val auditor: OperationAuditor,
) : PaymentTypeService {
    private val logger = LoggerFactory.getLogger(PaymentTypeServiceImpl::class.java)

    override suspend fun getAllPaymentTypes(includeInactive: Boolean): PaymentTypeDto.PaymentTypeListResponseDto =
        tx.run {
            val paymentTypes = paymentTypeRepository.getAllPaymentTypes(includeInactive)
            logger.debug("getAllPaymentTypes: retrieved {} payment types", paymentTypes.size)
            paymentTypes.toListResponse()
        }

    override suspend fun getPaymentTypeById(id: Long): PaymentTypeDto.PaymentTypeResponseDto =
        tx.run {
            val paymentType = paymentTypeRepository.getPaymentTypeById(id) ?: throw paymentTypeNotFound(id)
            paymentType.toResponse()
        }

    override suspend fun createPaymentType(
        employeeId: String,
        request: PaymentTypeDto.CreatePaymentTypeRequestDto,
    ): PaymentTypeDto.PaymentTypeResponseDto {
        val response =
            auditor.mutate(
                spec = AuditSpec(context = "createPaymentType(employeeId=$employeeId)", employeeId = employeeId),
                entryLog =
                    EntryLogConfig(
                        logType = ChangeEntityType.PAYMENT_TYPE,
                        logOperation = LogOperation.CREATE,
                        extractLogData = { dto ->
                            EntryLogData(dto.id.toString(), dto.name, "Created payment type '${dto.name}'")
                        },
                    ),
            ) {
                try {
                    request.validate()
                } catch (e: IllegalArgumentException) {
                    throw validationFailed(e.message ?: "Invalid request")
                }

                if (paymentTypeRepository.existsByName(request.name)) {
                    throw paymentTypeNameTaken(request.name)
                }

                paymentTypeRepository
                    .createPaymentType(
                        name = request.name,
                        en = request.en,
                        ch = request.ch,
                        isCash = request.isCash,
                        isActive = request.isActive,
                        createsReceivable = request.createsReceivable,
                    ).toResponse()
            }
        notifyChanged(DataChangeOperation.CREATED, response.id, employeeId)
        return response
    }

    override suspend fun updatePaymentType(
        employeeId: String,
        id: Long,
        request: PaymentTypeDto.UpdatePaymentTypeRequestDto,
    ): PaymentTypeDto.PaymentTypeResponseDto {
        val response =
            auditor.mutate(
                spec = AuditSpec(context = "updatePaymentType(id=$id, employeeId=$employeeId)", employeeId = employeeId),
                entryLog =
                    EntryLogConfig(
                        logType = ChangeEntityType.PAYMENT_TYPE,
                        logOperation = LogOperation.UPDATE,
                        extractLogData = { dto ->
                            EntryLogData(dto.id.toString(), dto.name, "Updated payment type '${dto.name}'")
                        },
                    ),
            ) {
                try {
                    request.validate()
                } catch (e: IllegalArgumentException) {
                    throw validationFailed(e.message ?: "Invalid request")
                }

                if (!request.hasUpdates()) {
                    throw validationFailed("At least one field to update is required")
                }

                paymentTypeRepository
                    .updatePaymentType(
                        id = id,
                        name = request.name,
                        en = request.en,
                        ch = request.ch,
                        isCash = request.isCash,
                        isActive = request.isActive,
                        createsReceivable = request.createsReceivable,
                    )?.toResponse() ?: throw paymentTypeNotFound(id)
            }
        notifyChanged(DataChangeOperation.UPDATED, id, employeeId)
        return response
    }

    override suspend fun deletePaymentType(
        employeeId: String,
        id: Long,
    ) {
        auditor.mutate(
            spec = AuditSpec<Unit>(context = "deletePaymentType(id=$id, employeeId=$employeeId)", employeeId = employeeId),
            entryLog =
                EntryLogConfig<Unit>(
                    logType = ChangeEntityType.PAYMENT_TYPE,
                    logOperation = LogOperation.DELETE,
                    extractLogData = { _ ->
                        EntryLogData(id.toString(), "PaymentType#$id", "Deleted payment type $id")
                    },
                ),
        ) {
            // An unknown id answers 404 (QA admin19 NOTE-b), not the 500 an unmapped exception became.
            if (!paymentTypeRepository.deletePaymentType(id)) throw paymentTypeNotFound(id)
        }
        notifyChanged(DataChangeOperation.DELETED, id, employeeId)
    }

    override suspend fun getActivePaymentTypes(): List<PaymentTypeDto.PaymentTypeSummaryDto> =
        tx.run {
            val activePaymentTypes = paymentTypeRepository.getActivePaymentTypes()
            logger.debug("getActivePaymentTypes: retrieved {} active payment types", activePaymentTypes.size)
            activePaymentTypes.toSummaryList()
        }

    override suspend fun isNameAvailable(
        name: String,
        excludeId: Long?,
    ): Boolean = tx.run { !paymentTypeRepository.existsByName(name, excludeId) }

    override suspend fun getPaymentTypeStatistics(): PaymentTypeDto.PaymentTypeStatisticsDto =
        tx.run {
            val totalCount = paymentTypeRepository.countPaymentTypes(activeOnly = false)
            val activeCount = paymentTypeRepository.countPaymentTypes(activeOnly = true)
            val inactiveCount = totalCount - activeCount
            PaymentTypeDto.PaymentTypeStatisticsDto(
                totalCount = totalCount,
                activeCount = activeCount,
                inactiveCount = inactiveCount,
                activePercentage = if (totalCount > 0) ((activeCount * 100.0) / totalCount) else 0.0,
            )
        }

    override suspend fun getPaymentTypesUpdatedAfter(lastSyncTime: String): List<PaymentTypeDto.PaymentTypeResponseDto> {
        // Parsed before the transaction: a malformed bound fails exactly as before, without opening one.
        val since = LocalDateTime.parse(lastSyncTime)
        return tx.run { paymentTypeRepository.getPaymentTypesUpdatedAfter(since).map { it.toResponse() } }
    }

    /** The data-change hint; called only after the write's transaction has committed. */
    private suspend fun notifyChanged(
        operation: DataChangeOperation,
        id: Long,
        employeeId: String,
    ) {
        NotificationService.notifyDataChange(
            ChangeEntityType.PAYMENT_TYPE,
            operation,
            id,
            excludeEmployeeId = employeeId,
        )
    }

    // --- PosException helpers ---

    private fun paymentTypeNotFound(id: Long) =
        PosException(
            PosErrorCode.PAYMENT_TYPE_NOT_FOUND,
            HttpStatusCode.NotFound,
            "PaymentType with id=$id not found",
        )

    private fun paymentTypeNameTaken(name: String) =
        PosException(
            PosErrorCode.PAYMENT_TYPE_NAME_ALREADY_TAKEN,
            HttpStatusCode.Conflict,
            "PaymentType name '$name' already taken",
        )

    private fun validationFailed(msg: String) =
        PosException(
            PosErrorCode.VALIDATION_FAILED,
            HttpStatusCode.BadRequest,
            msg,
        )
}
