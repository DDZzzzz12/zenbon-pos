/**
 * Main printer service orchestrating print operations.
 *
 * Coordinates between printer configuration, formatter service, factory,
 * and audit logging to execute complete print workflows. Handles high-level
 * print operations for bills, orders, and Z-Bons.
 *
 * Throws [org.example.project.infrastructure.errors.PosException] on configuration /
 * not-found errors; the global StatusPages handler converts to application/problem+json.
 * Hardware-I/O failures populate `success=false` on the response DTO so the caller can
 * decide whether to surface the message or retry. Migrated from Result<T, Error> in
 * Stage B Batch 5.
 *
 * @since 1.0.0
 */
package org.example.project.features.printer.data.service

import io.ktor.http.HttpStatusCode
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import org.example.project.core.domain.dto.bill.BillDto
import org.example.project.core.domain.dto.order.OrderDto
import org.example.project.core.domain.dto.order.OrderItemDto
import org.example.project.core.domain.dto.printer.PrinterDto
import org.example.project.core.domain.dto.setup.ShopHeaderData
import org.example.project.core.domain.enums.setup.BeepMode
import org.example.project.core.domain.enums.setup.IppDocumentFormat
import org.example.project.core.domain.enums.setup.Language
import org.example.project.core.domain.enums.setup.PrinterType
import org.example.project.core.error.PosErrorCode
import org.example.project.db.Transactor
import org.example.project.features.printer.domain.models.NewPrintJob
import org.example.project.features.printer.domain.models.PrinterLocationRecord
import org.example.project.features.printer.domain.models.PrinterSetupRecord
import org.example.project.features.printer.domain.repository.PrintJobHistoryRepository
import org.example.project.features.printer.domain.repository.PrinterConfigurationRepository
import org.example.project.features.printer.domain.repository.PrinterLocationRepository
import org.example.project.features.printer.domain.service.PrinterService
import org.example.project.features.printer.domain.service.ReceiptPdfRenderer
import org.example.project.features.setup.domain.service.ShopInfoService
import org.example.project.infrastructure.errors.PosException
import org.example.project.printer.core.domain.factory.PrinterServiceFactory
import org.example.project.printer.core.domain.service.PrintFormatterService
import org.example.project.printer.core.emitter.EscPosEmitter
import org.example.project.printer.core.enums.Alignment
import org.example.project.printer.core.enums.CutType
import org.example.project.printer.core.enums.FontSize
import org.example.project.printer.ipp.domain.service.IppPrinterService
import org.slf4j.LoggerFactory
import kotlin.time.Clock
import kotlin.time.ExperimentalTime

/**
 * Printer service implementation.
 *
 * Every print runs in three steps (slice-2 Decision 5): the printer configuration is read into a [PrinterTarget]
 * snapshot in one [Transactor] read, the document is formatted and sent to the printer with no transaction open,
 * and the job is recorded in its own write ([recordJob]; a failed insert yields `printJobId = null`). A printer
 * that blocks therefore pins no database connection.
 */
@OptIn(ExperimentalTime::class)
class PrinterServiceImpl(
    private val printerConfigRepository: PrinterConfigurationRepository,
    private val printerLocationRepository: PrinterLocationRepository,
    private val printJobHistoryRepository: PrintJobHistoryRepository,
    private val printFormatterService: PrintFormatterService,
    private val printerServiceFactory: PrinterServiceFactory,
    private val shopInfoService: ShopInfoService,
    private val ippPrinterService: IppPrinterService,
    private val pdfGenerationService: ReceiptPdfRenderer,
    private val tx: Transactor,
) : PrinterService {
    private val logger = LoggerFactory.getLogger(PrinterServiceImpl::class.java)

    /** The printer a job goes to and the location using its setup (the two are 1:1), read in one transaction. */
    private data class PrinterTarget(
        val setup: PrinterSetupRecord,
        val location: PrinterLocationRecord?,
    )

    /**
     * Build ShopHeaderData from the default shop info record.
     */
    private suspend fun getShopHeader(): ShopHeaderData {
        val shopInfo = shopInfoService.getShopInfoById(1L) ?: error("No default shop found")
        return ShopHeaderData(
            shopName = shopInfo.shopName,
            shopAddress = shopInfo.shopAddress,
            shopCity = shopInfo.shopCity,
            zipCode = shopInfo.zipCode?.toString(),
            shopPhone = shopInfo.shopPhone,
            shopTaxNumber = shopInfo.shopTaxNumber,
        )
    }

    /** The printer [printerId] (or the default printer) with its location; null when there is none. Runs inside the caller's `tx.run`. */
    private fun findTarget(printerId: Long?): PrinterTarget? {
        val setup =
            (if (printerId != null) printerConfigRepository.getPrinterById(printerId) else printerConfigRepository.getDefaultPrinter())
                ?: return null
        return PrinterTarget(setup, printerLocationRepository.findBySetupId(setup.id))
    }

    /** [findTarget] in its own read transaction; no printer configured throws today's 404. */
    private suspend fun readTarget(printerId: Long?): PrinterTarget = tx.run { findTarget(printerId) } ?: throw printerNotConfigured()

    /** Records [job] in its own write transaction; a failure to record yields null, as it always has. */
    private suspend fun recordJob(job: NewPrintJob): Long? =
        try {
            tx.run(write = true) { printJobHistoryRepository.createPrintJob(job) }
        } catch (_: Exception) {
            null
        }

    /** Sends [data] to [setup] as ESC/POS: over IPP, or through the transport of its type. */
    private suspend fun sendEscPos(
        data: ByteArray,
        setup: PrinterSetupRecord,
    ): String =
        if (setup.printerType == PrinterType.IPP) {
            val uri = setup.printerIp ?: throw ippUriNotConfigured()
            ippPrinterService.printViaIpp(data, uri, IppDocumentFormat.ESC_POS)
        } else {
            val printService = printerServiceFactory.getPrintService(setup.printerType)
            val printerIdentifier =
                buildPrinterIdentifier(setup)
                    ?: throw printerIdentifierNotConfigured()
            printService.print(data, printerIdentifier)
        }

    /** Sends a PDF to [setup], an IPP printer. */
    private suspend fun sendPdf(
        data: ByteArray,
        setup: PrinterSetupRecord,
    ): String {
        val uri = setup.printerIp ?: throw ippUriNotConfigured()
        return ippPrinterService.printViaIpp(data, uri, IppDocumentFormat.PDF)
    }

    private fun PrinterSetupRecord.printsPdf(): Boolean = printerType == PrinterType.IPP && ippDocumentFormat == IppDocumentFormat.PDF

    private fun Result<String>.jobStatus(): PrinterDto.PrintJobStatus = if (isSuccess) PrinterDto.PrintJobStatus.SUCCESS else PrinterDto.PrintJobStatus.FAILED

    /** The response for [printResult]: the printer's message, or the failure's ([failureFallback] if it has none). */
    private fun Result<String>.toResponse(
        jobId: Long?,
        failureFallback: String = "Unknown error occurred",
    ): PrinterDto.PrintResponseDto =
        PrinterDto.PrintResponseDto(
            success = isSuccess,
            message = if (isSuccess) getOrNull() ?: "OK" else exceptionOrNull()?.message ?: failureFallback,
            printJobId = jobId,
            timestamp = Clock.System.now().toString(),
        )

    /**
     * Print a bill to a thermal printer.
     *
     * The checks (no printer 404, no location 400, bill printing disabled 400) run in that order in the read
     * transaction; the shop header is read in its own before the I/O.
     */
    override suspend fun printBill(
        bill: BillDto.BillResponseDto,
        printedBy: String,
        printerId: Long?,
        bewirtungsbeleg: Boolean,
    ): PrinterDto.PrintResponseDto {
        logger.info(
            "PrinterServiceImpl.printBill: printing bill billId={}, printerId={}, employee={}",
            bill.billId,
            printerId,
            printedBy,
        )
        val (printer, location) =
            tx.run {
                val target = findTarget(printerId) ?: throw printerNotConfigured()
                val location = target.location ?: throw printerLocationNotConfigured()
                if (!location.printBill) throw billPrintingDisabled()
                target.setup to location
            }
        val shopHeader = getShopHeader()

        val printResult: Result<String> =
            runCatching {
                if (printer.printsPdf()) {
                    sendPdf(pdfGenerationService.generateBillReceiptPdf(bill, shopHeader), printer)
                } else {
                    sendEscPos(printFormatterService.formatBill(bill, shopHeader, Language.GERMAN, bewirtungsbeleg), printer)
                }
            }

        val errorMessage = printResult.exceptionOrNull()?.message
        val jobId =
            recordJob(
                NewPrintJob(
                    printType = PrinterDto.PrintType.BILL,
                    printerType = printer.printerType,
                    documentId = bill.billId.toString(),
                    status = printResult.jobStatus(),
                    errorMessage = errorMessage,
                    printedBy = printedBy,
                    printerLocationId = location.id,
                ),
            )

        if (printResult.isSuccess) {
            logger.info("PrinterServiceImpl.printBill: successfully printed bill billId={}, jobId={}", bill.billId, jobId)
        } else {
            logger.warn("PrinterServiceImpl.printBill: failed to print bill billId={}, error={}", bill.billId, errorMessage)
        }
        return printResult.toResponse(jobId)
    }

    /**
     * Print an order to a kitchen/bar printer.
     */
    override suspend fun printOrder(
        order: OrderDto.OrderResponseDto,
        printerId: Long?,
        language: Language?,
        takeAway: Boolean,
    ): PrinterDto.PrintResponseDto {
        logger.info("PrinterServiceImpl.printOrder: printing order orderId={}, printerId={}", order.orderId, printerId)
        val (printer, location) = readTarget(printerId)

        val effectiveLanguage =
            language ?: location?.language
                ?: throw printerLocationLanguageNotConfigured()

        val printResult: Result<String> =
            runCatching {
                if (printer.printsPdf()) {
                    sendPdf(pdfGenerationService.generateOrderReceiptPdf(order, takeAway), printer)
                } else {
                    val beepMode = location?.beepMode ?: BeepMode.DISABLED
                    sendEscPos(printFormatterService.formatOrder(order, effectiveLanguage, beepMode, takeAway), printer)
                }
            }

        val errorMessage = printResult.exceptionOrNull()?.message
        val jobId =
            recordJob(
                NewPrintJob(
                    printType = PrinterDto.PrintType.ORDER,
                    printerType = printer.printerType,
                    documentId = order.orderId.toString(),
                    status = printResult.jobStatus(),
                    errorMessage = errorMessage,
                    printedBy = order.employeeId,
                    printerLocationId = location?.id,
                ),
            )

        if (printResult.isSuccess) {
            logger.info("PrinterServiceImpl.printOrder: successfully printed order orderId={}, jobId={}", order.orderId, jobId)
        } else {
            logger.warn("PrinterServiceImpl.printOrder: failed to print order orderId={}, error={}", order.orderId, errorMessage)
        }
        return printResult.toResponse(jobId)
    }

    /**
     * Print a Z-Bon (end-of-day report) to a printer. No print job is recorded for a Z-Bon (as before).
     */
    override suspend fun printZBon(
        format: suspend () -> ByteArray,
        printerId: Long?,
    ): PrinterDto.PrintResponseDto {
        logger.info("PrinterServiceImpl.printZBon: printing Z-Bon, printerId={}", printerId)
        val printer = readTarget(printerId).setup

        val printResult: Result<String> = runCatching { sendEscPos(format(), printer) }

        if (printResult.isSuccess) {
            logger.info("PrinterServiceImpl.printZBon: successfully printed Z-Bon")
        } else {
            logger.warn("PrinterServiceImpl.printZBon: failed to print Z-Bon, error={}", printResult.exceptionOrNull()?.message ?: "Unknown error")
        }
        return printResult.toResponse(jobId = null, failureFallback = "Unknown error")
    }

    /**
     * Print a reference print (Referenzdruck) for a table order.
     */
    override suspend fun printReferencePrint(
        shopHeader: ShopHeaderData,
        tableNumber: String,
        employeeNumber: String,
        dateTime: String,
        items: List<OrderItemDto.OrderItemResponseDto>,
        printerId: Long?,
    ): PrinterDto.PrintResponseDto {
        logger.info("PrinterServiceImpl.printReferencePrint: printing reference for table={}", tableNumber)
        val (printer, location) = readTarget(printerId)

        val printResult: Result<String> =
            runCatching {
                if (printer.printsPdf()) {
                    sendPdf(pdfGenerationService.generateReferencePrintPdf(shopHeader, tableNumber, employeeNumber, dateTime, items), printer)
                } else {
                    val formattedData =
                        printFormatterService.formatReferencePrint(shopHeader, tableNumber, employeeNumber, dateTime, items, Language.GERMAN)
                    sendEscPos(formattedData, printer)
                }
            }

        val errorMessage = printResult.exceptionOrNull()?.message
        val jobId =
            recordJob(
                NewPrintJob(
                    printType = PrinterDto.PrintType.REFERENCE_PRINT,
                    printerType = printer.printerType,
                    documentId = "table-$tableNumber",
                    status = printResult.jobStatus(),
                    errorMessage = errorMessage,
                    printedBy = employeeNumber,
                    printerLocationId = location?.id,
                ),
            )

        if (printResult.isSuccess) {
            logger.info("PrinterServiceImpl.printReferencePrint: success for table={}, jobId={}", tableNumber, jobId)
        } else {
            logger.warn("PrinterServiceImpl.printReferencePrint: failed for table={}, error={}", tableNumber, errorMessage)
        }
        return printResult.toResponse(jobId)
    }

    /**
     * Build printer identifier string from printer setup entity.
     */
    private fun buildPrinterIdentifier(printer: PrinterSetupRecord): String? =
        when (printer.printerType) {
            PrinterType.USB -> printer.printerName
            PrinterType.NETWORK -> "${printer.printerIp}:${printer.printerPort ?: 9100}"
            PrinterType.IPP -> printer.printerIp
        }

    /**
     * Send a test print page to the printer configured for the given location.
     */
    override suspend fun testPrint(
        printerLocationId: Long,
        printedBy: String,
    ): PrinterDto.PrintResponseDto {
        logger.info(
            "PrinterServiceImpl.testPrint: sending test print to location {}, requestedBy={}",
            printerLocationId,
            printedBy,
        )
        val location =
            tx.run { printerLocationRepository.findById(printerLocationId) }
                ?: throw printerLocationNotFound(printerLocationId)
        val printerSetup = location.setup
        val printerType = printerSetup.printerType
        val ippFormat = printerSetup.ippDocumentFormat

        val testPageBytes =
            generateTestPage(
                locationName = location.printerLocation,
                printerType = printerType,
                printerSetup = printerSetup,
                ippFormat = ippFormat,
            )

        val printResult: Result<String> =
            runCatching {
                if (printerType == PrinterType.IPP) {
                    val uri = printerSetup.printerIp ?: throw ippUriNotConfigured()
                    val format = ippFormat ?: IppDocumentFormat.ESC_POS
                    ippPrinterService.printViaIpp(testPageBytes, uri, format)
                } else {
                    val identifier =
                        buildPrinterIdentifier(printerSetup)
                            ?: throw printerIdentifierNotConfigured()
                    val printService = printerServiceFactory.getPrintService(printerType)
                    printService.print(testPageBytes, identifier)
                }
            }

        val errorMessage = printResult.exceptionOrNull()?.message
        val jobId =
            recordJob(
                NewPrintJob(
                    printType = PrinterDto.PrintType.TEST_PRINT,
                    printerType = printerType,
                    documentId = "test-print-$printerLocationId",
                    status = printResult.jobStatus(),
                    errorMessage = errorMessage,
                    printedBy = printedBy,
                    printerLocationId = printerLocationId,
                ),
            )

        if (printResult.isSuccess) {
            logger.info(
                "PrinterServiceImpl.testPrint: successfully sent test print to location {}, jobId={}",
                printerLocationId,
                jobId,
            )
        } else {
            logger.warn(
                "PrinterServiceImpl.testPrint: failed to send test print to location {}, error={}",
                printerLocationId,
                errorMessage,
            )
        }
        return printResult.map { "Test print sent successfully" }.toResponse(jobId, failureFallback = "Test print failed")
    }

    /**
     * Generate test page bytes based on printer type and document format.
     */
    private suspend fun generateTestPage(
        locationName: String,
        printerType: PrinterType,
        printerSetup: PrinterSetupRecord,
        ippFormat: IppDocumentFormat?,
    ): ByteArray =
        if (printerType == PrinterType.IPP && ippFormat == IppDocumentFormat.PDF) {
            generatePdfTestPage(locationName, printerSetup)
        } else {
            generateEscPosTestPage(locationName, printerType, printerSetup)
        }

    /**
     * Generate ESC/POS test receipt for thermal printers.
     */
    private fun generateEscPosTestPage(
        locationName: String,
        printerType: PrinterType,
        printerSetup: PrinterSetupRecord,
    ): ByteArray {
        val printerIdentifier = buildPrinterIdentifier(printerSetup) ?: "Unknown"
        val timestamp =
            Clock.System
                .now()
                .toLocalDateTime(TimeZone.currentSystemDefault())
                .toString()
                .replace("T", " ")
                .substringBefore(".")

        return EscPosEmitter()
            .initialize()
            .align(Alignment.CENTER)
            .fontSize(FontSize.DOUBLE)
            .bold(true)
            .textLine("TEST PRINT")
            .bold(false)
            .fontSize(FontSize.NORMAL)
            .textLine("")
            .textLine("================================")
            .align(Alignment.LEFT)
            .textLine("Location: $locationName")
            .textLine("Type:     ${printerType.name}")
            .textLine("Printer:  $printerIdentifier")
            .textLine("Date:     $timestamp")
            .textLine("================================")
            .textLine("")
            .align(Alignment.CENTER)
            .bold(true)
            .textLine("Print successful!")
            .bold(false)
            .textLine("")
            .cut(CutType.FULL)
            .build()
    }

    /**
     * Generate PDF test page for IPP printers using PDF format.
     */
    private suspend fun generatePdfTestPage(
        locationName: String,
        printerSetup: PrinterSetupRecord,
    ): ByteArray {
        val timestamp =
            Clock.System
                .now()
                .toLocalDateTime(TimeZone.currentSystemDefault())
                .toString()
                .replace("T", " ")
                .substringBefore(".")
        val uri = printerSetup.printerIp ?: "N/A"

        return pdfGenerationService.generateTestPage(
            locationName = locationName,
            printerUri = uri,
            timestamp = timestamp,
        )
    }

    // ---- PosException helpers ----

    private fun printerNotConfigured() =
        PosException(
            PosErrorCode.PRINTER_NOT_FOUND,
            HttpStatusCode.NotFound,
            "No printer configured. Please set up a printer first.",
        )

    private fun printerLocationNotConfigured() =
        PosException(
            PosErrorCode.PRINTER_CONNECTION_INVALID,
            HttpStatusCode.BadRequest,
            "Printer location not configured",
        )

    private fun printerLocationLanguageNotConfigured() =
        PosException(
            PosErrorCode.PRINTER_CONNECTION_INVALID,
            HttpStatusCode.BadRequest,
            "Printer location language not configured",
        )

    private fun billPrintingDisabled() =
        PosException(
            PosErrorCode.PRINTER_CONNECTION_INVALID,
            HttpStatusCode.BadRequest,
            "Bill printing is disabled for this printer location.",
        )

    private fun ippUriNotConfigured() =
        PosException(
            PosErrorCode.PRINTER_CONNECTION_INVALID,
            HttpStatusCode.BadRequest,
            "IPP URI not configured",
        )

    private fun printerIdentifierNotConfigured() =
        PosException(
            PosErrorCode.PRINTER_CONNECTION_INVALID,
            HttpStatusCode.BadRequest,
            "Printer identifier not configured",
        )

    private fun printerLocationNotFound(id: Long) =
        PosException(
            PosErrorCode.PRINTER_NOT_FOUND,
            HttpStatusCode.NotFound,
            "Printer location not found: $id",
        )
}
