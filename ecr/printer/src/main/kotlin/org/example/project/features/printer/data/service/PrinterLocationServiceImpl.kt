/**
 * Implementation of PrinterLocationService for printer location business logic.
 *
 * Throws [org.example.project.infrastructure.errors.PosException] on errors;
 * the global StatusPages handler converts to application/problem+json.
 * Migrated from Result<T, Error> in Stage B Batch 5.
 */
package org.example.project.features.printer.data.service

import io.ktor.http.HttpStatusCode
import org.example.project.core.domain.dto.printer.PrinterDto
import org.example.project.core.domain.enums.setup.IppDocumentFormat
import org.example.project.core.domain.enums.setup.LogOperation
import org.example.project.core.domain.enums.setup.PrinterType
import org.example.project.core.domain.enums.websocket.ChangeEntityType
import org.example.project.core.error.PosErrorCode
import org.example.project.db.Transactor
import org.example.project.features.printer.domain.models.PrinterLocationChange
import org.example.project.features.printer.domain.models.PrinterLocationRecord
import org.example.project.features.printer.domain.models.PrinterSetupChange
import org.example.project.features.printer.domain.repository.PrinterLocationRepository
import org.example.project.features.printer.domain.service.PrinterLocationService
import org.example.project.infrastructure.errors.PosException
import org.example.project.utils.errorHandling.AuditSpec
import org.example.project.utils.errorHandling.OperationAuditor
import org.example.project.utils.log.EntryLogConfig
import org.example.project.utils.log.EntryLogData
import org.slf4j.LoggerFactory

/**
 * Implementation of PrinterLocationService for printer location business logic.
 *
 * Reads run in one [Transactor] transaction; create, update and deactivate run in [OperationAuditor.mutate],
 * which owns the transaction and writes the entry-log row (the `ERROR` row on failure).
 */
class PrinterLocationServiceImpl(
    private val printerLocationRepository: PrinterLocationRepository,
    private val tx: Transactor,
    private val auditor: OperationAuditor,
) : PrinterLocationService {
    private val logger = LoggerFactory.getLogger(PrinterLocationServiceImpl::class.java)

    override suspend fun createPrinterLocation(
        employeeId: String,
        request: PrinterDto.CreatePrinterLocationRequestDto,
    ): PrinterDto.PrinterLocationResponseDto {
        logger.info(
            "createPrinterLocation: creating location='{}' by employeeId={}",
            request.printerLocation,
            employeeId,
        )
        return auditor.mutate(
            spec = AuditSpec(context = "createPrinterLocation(employeeId=$employeeId)", employeeId = employeeId),
            entryLog =
                EntryLogConfig(
                    logType = ChangeEntityType.PRINTER_LOCATION,
                    logOperation = LogOperation.CREATE,
                    extractLogData = { dto ->
                        EntryLogData(dto.id.toString(), dto.printerLocation, "Created printer location '${dto.printerLocation}'")
                    },
                ),
        ) {
            try {
                request.validate()
            } catch (e: IllegalArgumentException) {
                throw validationFailed(e.message ?: "Invalid request")
            }

            if (printerLocationRepository.nameExists(request.printerLocation)) {
                throw printerLocationNameTaken(request.printerLocation)
            }

            val location =
                printerLocationRepository.create(
                    PrinterLocationChange(
                        printerLocation = request.printerLocation,
                        printBill = request.printBill,
                        language = request.language,
                        beepMode = request.beepMode,
                        setup =
                            setupChange(
                                request.printerSetup.printerType,
                                request.printerSetup.printerName,
                                request.printerSetup.printerIp,
                                request.printerSetup.printerPort,
                                request.printerSetup.defaultPrinter,
                                request.printerSetup.ippDocumentFormat,
                            ),
                        categoryIds = request.categoryIds,
                    ),
                )

            location.toResponseDto()
        }
    }

    override suspend fun getPrinterLocationById(id: Long): PrinterDto.PrinterLocationResponseDto =
        tx.run {
            logger.debug("getPrinterLocationById: fetching location id={}", id)
            val location =
                printerLocationRepository.findById(id)
                    ?: throw printerLocationNotFound(id)
            location.toResponseDto()
        }

    override suspend fun getAllPrinterLocations(includeInactive: Boolean): List<PrinterDto.PrinterLocationResponseDto> =
        tx.run {
            logger.debug("getAllPrinterLocations: includeInactive={}", includeInactive)
            printerLocationRepository.list(includeInactive).map { it.toResponseDto() }
        }

    override suspend fun updatePrinterLocation(
        employeeId: String,
        id: Long,
        request: PrinterDto.UpdatePrinterLocationRequestDto,
    ): PrinterDto.PrinterLocationResponseDto {
        logger.info("updatePrinterLocation: updating location id={} by employeeId={}", id, employeeId)
        return auditor.mutate(
            spec = AuditSpec(context = "updatePrinterLocation(id=$id, employeeId=$employeeId)", employeeId = employeeId),
            entryLog =
                EntryLogConfig(
                    logType = ChangeEntityType.PRINTER_LOCATION,
                    logOperation = LogOperation.UPDATE,
                    extractLogData = { dto ->
                        EntryLogData(dto.id.toString(), dto.printerLocation, "Updated printer location '${dto.printerLocation}'")
                    },
                ),
        ) {
            try {
                request.validate()
            } catch (e: IllegalArgumentException) {
                throw validationFailed(e.message ?: "Invalid request")
            }

            if (printerLocationRepository.nameExists(name = request.printerLocation, excludeId = id)) {
                throw printerLocationNameTaken(request.printerLocation)
            }

            val location =
                printerLocationRepository.update(
                    id,
                    PrinterLocationChange(
                        printerLocation = request.printerLocation,
                        printBill = request.printBill,
                        language = request.language,
                        beepMode = request.beepMode,
                        setup =
                            setupChange(
                                request.printerSetup.printerType,
                                request.printerSetup.printerName,
                                request.printerSetup.printerIp,
                                request.printerSetup.printerPort,
                                request.printerSetup.defaultPrinter,
                                request.printerSetup.ippDocumentFormat,
                            ),
                        categoryIds = request.categoryIds,
                    ),
                ) ?: throw printerLocationNotFound(id)

            location.toResponseDto()
        }
    }

    override suspend fun deactivatePrinterLocation(
        employeeId: String,
        id: Long,
    ) {
        logger.info("deactivatePrinterLocation: deactivating location id={} by employeeId={}", id, employeeId)
        auditor.mutate(
            spec = AuditSpec(context = "deactivatePrinterLocation(id=$id, employeeId=$employeeId)", employeeId = employeeId),
            entryLog =
                EntryLogConfig<Unit>(
                    logType = ChangeEntityType.PRINTER_LOCATION,
                    logOperation = LogOperation.DELETE,
                    extractLogData = { _ ->
                        EntryLogData(id.toString(), "PrinterLocation#$id", "Deactivated printer location $id")
                    },
                ),
        ) {
            if (!printerLocationRepository.setActive(id, active = false)) throw printerLocationNotFound(id)
        }
    }

    override suspend fun activatePrinterLocation(id: Long) {
        logger.info("activatePrinterLocation: activating location id={}", id)
        tx.run(write = true) {
            if (!printerLocationRepository.setActive(id, active = true)) throw printerLocationNotFound(id)
        }
    }

    /** Maps the request's enum strings with `valueOf` (an unknown name is an [IllegalArgumentException], as it always was). */
    private fun setupChange(
        printerType: String,
        printerName: String,
        printerIp: String?,
        printerPort: Int?,
        defaultPrinter: Boolean,
        ippDocumentFormat: String?,
    ) = PrinterSetupChange(
        printerType = PrinterType.valueOf(printerType),
        printerName = printerName,
        printerIp = printerIp,
        printerPort = printerPort,
        defaultPrinter = defaultPrinter,
        ippDocumentFormat = ippDocumentFormat?.let { IppDocumentFormat.valueOf(it) },
    )

    private fun PrinterLocationRecord.toResponseDto(): PrinterDto.PrinterLocationResponseDto =
        PrinterDto.PrinterLocationResponseDto(
            id = id,
            printerLocation = printerLocation,
            printBill = printBill,
            isActive = isActive,
            language = language,
            beepMode = beepMode,
            printerSetup =
                PrinterDto.PrinterSetupResponseDto(
                    id = setup.id,
                    printerType = setup.printerType.name,
                    printerName = setup.printerName,
                    printerIp = setup.printerIp,
                    printerPort = setup.printerPort,
                    defaultPrinter = setup.defaultPrinter ?: false,
                    ippDocumentFormat = setup.ippDocumentFormat?.name,
                ),
            categoryIds = categoryIds,
        )

    // --- PosException helpers ---

    private fun printerLocationNotFound(id: Long) =
        PosException(
            PosErrorCode.RESOURCE_NOT_FOUND,
            HttpStatusCode.NotFound,
            "Printer location with id=$id not found",
        )

    private fun printerLocationNameTaken(name: String) =
        PosException(
            PosErrorCode.VALIDATION_FAILED,
            HttpStatusCode.Conflict,
            "Printer location '$name' already exists",
        )

    private fun validationFailed(msg: String) =
        PosException(
            PosErrorCode.VALIDATION_FAILED,
            HttpStatusCode.BadRequest,
            msg,
        )
}
