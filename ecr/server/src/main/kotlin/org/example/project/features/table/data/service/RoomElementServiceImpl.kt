/**
 * Implementation of RoomElementService.
 *
 * Throws [PosException] on errors. Migrated from Result<T, Error> in Stage B Batch 10.
 */
package org.example.project.features.table.data.service

import io.ktor.http.HttpStatusCode
import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.dto.table.RoomElementDto
import org.example.project.core.domain.enums.room.RoomElementType
import org.example.project.core.domain.enums.setup.LogOperation
import org.example.project.core.domain.enums.websocket.ChangeEntityType
import org.example.project.core.domain.enums.websocket.DataChangeOperation
import org.example.project.core.error.PosErrorCode
import org.example.project.core.websocket.NotificationService
import org.example.project.db.Transactor
import org.example.project.features.table.domain.models.RoomElementFilter
import org.example.project.features.table.domain.models.RoomElementRecord
import org.example.project.features.table.domain.models.RoomElementValues
import org.example.project.features.table.domain.repository.LocationTypeRepository
import org.example.project.features.table.domain.repository.RoomElementRepository
import org.example.project.features.table.domain.service.RoomElementService
import org.example.project.features.table.mapper.toResponse
import org.example.project.infrastructure.errors.PosException
import org.example.project.utils.errorHandling.AuditSpec
import org.example.project.utils.errorHandling.OperationAuditor
import org.example.project.utils.log.EntryLogConfig
import org.example.project.utils.log.EntryLogData
import org.slf4j.LoggerFactory

/**
 * Reads run in one [Transactor] transaction. Create, update and delete run in [OperationAuditor.mutate], which
 * owns the transaction and writes the entry-log row (the `ERROR` row on failure); validation runs inside it.
 * The position and dimension updates are plain write transactions without an entry-log row. A data-change
 * notification is sent after the transaction has committed, never for a failed write.
 */
class RoomElementServiceImpl(
    private val roomElementRepository: RoomElementRepository,
    private val locationTypes: LocationTypeRepository,
    private val tx: Transactor,
    private val auditor: OperationAuditor,
) : RoomElementService {
    private val logger = LoggerFactory.getLogger(RoomElementServiceImpl::class.java)

    override suspend fun getAllElements(
        limit: Int?,
        offset: Int?,
        elementType: RoomElementType?,
        locationTypeId: Long?,
    ): RoomElementDto.RoomElementListResponseDto =
        tx.run {
            val elements =
                roomElementRepository
                    .list(RoomElementFilter(elementType, locationTypeId), limit, offset)
                    .map { it.toResponse() }
            logger.debug(
                "getAllElements: returned {} room elements (type={}, locationTypeId={})",
                elements.size,
                elementType,
                locationTypeId,
            )
            RoomElementDto.RoomElementListResponseDto(
                elements = elements,
                totalCount = elements.size,
                returnedCount = elements.size,
                appliedFilters =
                    RoomElementDto.FilterInfo(
                        elementType = elementType?.name,
                        locationType = locationTypeId?.toString(),
                        limit = limit,
                        offset = offset,
                    ),
            )
        }

    override suspend fun getElementById(id: Long): RoomElementDto.RoomElementResponseDto =
        tx.run {
            val element = roomElementRepository.findById(id) ?: throw roomElementNotFound(id)
            element.toResponse()
        }

    override suspend fun createElement(
        employeeId: String,
        request: RoomElementDto.CreateRoomElementRequestDto,
    ): RoomElementDto.RoomElementResponseDto {
        val response =
            auditor.mutate(
                spec = AuditSpec(context = "createElement(employeeId=$employeeId)", employeeId = employeeId),
                entryLog =
                    EntryLogConfig(
                        logType = ChangeEntityType.ROOM_ELEMENT,
                        logOperation = LogOperation.CREATE,
                        extractLogData = { dto ->
                            EntryLogData(dto.id.toString(), dto.elementType, "Created room element '${dto.elementType}'")
                        },
                    ),
            ) {
                request.validate()
                requireLocationType(request.locationTypeId)
                val values =
                    RoomElementValues(
                        elementType = request.getElementType(),
                        positionX = request.positionX,
                        positionY = request.positionY,
                        width = request.width,
                        height = request.height,
                        rotation = request.rotation,
                        locationTypeId = request.locationTypeId,
                        metadata = request.metadata,
                    )
                requirePositiveDimensions(values)
                val element = roomElementRepository.create(values)
                logger.info(
                    "createElement: created room element type={} at ({}, {})",
                    request.elementType,
                    request.positionX,
                    request.positionY,
                )
                element.toResponse()
            }
        notifyChanged(DataChangeOperation.CREATED, response.id, employeeId)
        return response
    }

    override suspend fun updateElement(
        employeeId: String,
        id: Long,
        request: RoomElementDto.UpdateRoomElementRequestDto,
    ): RoomElementDto.RoomElementResponseDto {
        if (!request.hasChanges()) {
            logger.debug("updateElement: no changes provided for room element id={}", id)
            return getElementById(id)
        }
        val response =
            auditor.mutate(
                spec = AuditSpec(context = "updateElement(id=$id, employeeId=$employeeId)", employeeId = employeeId),
                entryLog =
                    EntryLogConfig(
                        logType = ChangeEntityType.ROOM_ELEMENT,
                        logOperation = LogOperation.UPDATE,
                        extractLogData = { dto ->
                            EntryLogData(dto.id.toString(), dto.elementType, "Updated room element '${dto.elementType}'")
                        },
                    ),
            ) {
                request.validate()
                val current = roomElementRepository.findById(id) ?: throw roomElementNotFound(id)
                request.locationTypeId?.let(::requireLocationType)
                val values =
                    current.toValues().copy(
                        elementType = request.getElementType() ?: current.elementType,
                        positionX = request.positionX ?: current.positionX,
                        positionY = request.positionY ?: current.positionY,
                        width = request.width ?: current.width,
                        height = request.height ?: current.height,
                        rotation = request.rotation ?: current.rotation,
                        locationTypeId = request.locationTypeId ?: current.locationTypeId,
                        metadata = request.metadata ?: current.metadata,
                    )
                val element = roomElementRepository.update(id, values) ?: throw roomElementNotFound(id)
                logger.info("updateElement: updated room element id={}", id)
                element.toResponse()
            }
        notifyChanged(DataChangeOperation.UPDATED, id, employeeId)
        return response
    }

    override suspend fun updateElementPosition(
        id: Long,
        request: RoomElementDto.UpdateRoomElementPositionRequestDto,
    ): RoomElementDto.RoomElementResponseDto {
        val response =
            tx.run(write = true) {
                request.validate()
                val current = roomElementRepository.findById(id) ?: throw roomElementNotFound(id)
                val values =
                    current.toValues().copy(
                        positionX = request.positionX,
                        positionY = request.positionY,
                        rotation = request.rotation ?: current.rotation,
                    )
                val element = roomElementRepository.update(id, values) ?: throw roomElementNotFound(id)
                logger.info(
                    "updateElementPosition: updated room element id={} to ({}, {})",
                    id,
                    request.positionX,
                    request.positionY,
                )
                element.toResponse()
            }
        notifyChanged(DataChangeOperation.UPDATED, id, excludeEmployeeId = null)
        return response
    }

    override suspend fun updateElementDimensions(
        id: Long,
        request: RoomElementDto.UpdateRoomElementDimensionsRequestDto,
    ): RoomElementDto.RoomElementResponseDto {
        val response =
            tx.run(write = true) {
                request.validate()
                val current = roomElementRepository.findById(id) ?: throw roomElementNotFound(id)
                val values = current.toValues().copy(width = request.width, height = request.height)
                requirePositiveDimensions(values)
                val element = roomElementRepository.update(id, values) ?: throw roomElementNotFound(id)
                logger.info(
                    "updateElementDimensions: updated room element id={} to {}x{}",
                    id,
                    request.width,
                    request.height,
                )
                element.toResponse()
            }
        notifyChanged(DataChangeOperation.UPDATED, id, excludeEmployeeId = null)
        return response
    }

    override suspend fun deleteElement(
        employeeId: String,
        id: Long,
    ) {
        auditor.mutate(
            spec = AuditSpec(context = "deleteElement(id=$id, employeeId=$employeeId)", employeeId = employeeId),
            entryLog =
                EntryLogConfig(
                    logType = ChangeEntityType.ROOM_ELEMENT,
                    logOperation = LogOperation.DELETE,
                    extractLogData = { _: Unit ->
                        EntryLogData(id.toString(), "Room element", "Deleted room element #$id")
                    },
                ),
        ) {
            if (!roomElementRepository.delete(id)) throw roomElementNotFound(id)
            logger.info("deleteElement: deleted room element id={}", id)
        }
        notifyChanged(DataChangeOperation.DELETED, id, employeeId)
    }

    override suspend fun getElementsByType(elementType: RoomElementType): List<RoomElementDto.RoomElementResponseDto> =
        tx.run {
            val elements =
                roomElementRepository
                    .list(RoomElementFilter(elementType = elementType), null, null)
                    .map { it.toResponse() }
            logger.debug("getElementsByType: found {} elements with type={}", elements.size, elementType.name)
            elements
        }

    override suspend fun getElementsByLocationTypeId(locationTypeId: Long): List<RoomElementDto.RoomElementResponseDto> =
        tx.run {
            val elements =
                roomElementRepository
                    .list(RoomElementFilter(locationTypeId = locationTypeId), null, null)
                    .map { it.toResponse() }
            logger.debug(
                "getElementsByLocationTypeId: found {} elements for locationTypeId={}",
                elements.size,
                locationTypeId,
            )
            elements
        }

    override suspend fun getElementsUpdatedAfter(lastSyncTime: String): List<RoomElementDto.RoomElementResponseDto> {
        val parsedDateTime =
            try {
                LocalDateTime.parse(lastSyncTime)
            } catch (e: IllegalArgumentException) {
                throw validationFailed("lastSyncTime must be ISO datetime (e.g., 2024-12-01T10:30:00)")
            }
        return tx.run {
            val elements = roomElementRepository.updatedAfter(parsedDateTime).map { it.toResponse() }
            logger.debug(
                "getElementsUpdatedAfter: returned {} elements updated after {}",
                elements.size,
                lastSyncTime,
            )
            elements
        }
    }

    private fun requireLocationType(locationTypeId: Long) {
        locationTypes.getById(locationTypeId) ?: throw NoSuchElementException("LocationType not found: $locationTypeId")
    }

    private fun requirePositiveDimensions(values: RoomElementValues) {
        require(values.width > 0) { "Width must be positive" }
        require(values.height > 0) { "Height must be positive" }
    }

    private suspend fun notifyChanged(
        operation: DataChangeOperation,
        id: Long,
        excludeEmployeeId: String?,
    ) {
        NotificationService.notifyDataChange(
            ChangeEntityType.ROOM_ELEMENT,
            operation,
            id,
            excludeEmployeeId = excludeEmployeeId,
        )
    }

    private fun RoomElementRecord.toValues() =
        RoomElementValues(
            elementType = elementType,
            positionX = positionX,
            positionY = positionY,
            width = width,
            height = height,
            rotation = rotation,
            locationTypeId = locationTypeId,
            metadata = metadata,
        )

    private fun roomElementNotFound(id: Long) =
        PosException(
            PosErrorCode.ROOM_ELEMENT_NOT_FOUND,
            HttpStatusCode.NotFound,
            "Room element $id not found",
        )

    private fun validationFailed(msg: String) =
        PosException(
            PosErrorCode.VALIDATION_FAILED,
            HttpStatusCode.BadRequest,
            msg,
        )
}
