package org.example.project.testutils

import org.example.project.core.domain.dto.tse.TseDto
import org.example.project.core.domain.enums.tse.TseHealthState
import org.example.project.features.tse.data.provider.unavailable.UnavailableTseAdminProvider
import org.example.project.features.tse.domain.provider.TseAdminProvider
import org.example.project.infrastructure.errors.PosException
import java.io.File
import java.util.Collections

/**
 * An in-memory TSE admin device for the `/api/tse` route tests. Bound over the real provider with a Koin override, so
 * no route test ever reaches hardware or the SDK — the destructive operations (factory reset, decommission, firmware,
 * restart) only ever land here. Each answered call is appended to [calls] with its arguments, so a test can prove what
 * the route handed the device. Anything not overridden falls through to [UnavailableTseAdminProvider] (a 424).
 *
 * The filtered and full exports write a small TAR stand-in into the output directory the route passes, which the test
 * points at a temporary folder.
 */
class FakeTseAdminProvider : TseAdminProvider by UnavailableTseAdminProvider() {
    val calls: MutableList<String> = Collections.synchronizedList(mutableListOf())

    /** Thrown by [listClients] when set — the call `POST /api/tse/admin/unlock` checks the PIN with. */
    @Volatile var listClientsFailure: PosException? = null

    override suspend fun getStatus(): TseDto.StatusInfoDto {
        calls += "getStatus"
        return TseDto.StatusInfoDto(connected = true, mode = "NORMAL", mountPoint = "/fake/tse", initializationState = "INITIALIZED", timestamp = 1L)
    }

    override suspend fun getInfo(): TseDto.TseInfoDto {
        calls += "getInfo"
        return TseDto.TseInfoDto(
            initializationState = "INITIALIZED",
            hasValidTime = true,
            hasPassedSelfTest = true,
            isDevelopmentFirmware = true,
            capacity = 8_000_000_000L,
            size = 12_345L,
            hasChangedPuk = true,
            hasChangedAdminPin = true,
            hasChangedTimeAdminPin = true,
            timeUntilNextSelfTest = 3600,
            startedTransactions = 2,
            maxStartedTransactions = 512,
            createdSignatures = 77,
            maxSignatures = 20_000_000,
            remainingSignatures = 19_999_923,
            maxTimeSynchronizationDelay = 1800,
            maxUpdateDelay = 45,
            tsePublicKey = "BPUBKEY",
            timeUntilNextTimeSynchronization = 900,
            tseSerialNumberBytes = "q6s=",
            tseSerialNumberHex = SERIAL_HEX,
            tseDescription = "Fake TSE",
            registeredClients = 2,
            maxRegisteredClients = 100,
            certificateExpirationDate = 1_900_000_000_000L,
            tarExportSizeInSectors = 4,
            tarExportSize = 2048,
            hardwareVersion = 1,
            softwareVersion = 2,
            formFactor = "USB",
        )
    }

    override suspend fun healthCheck(): TseDto.HealthCheckResultDto {
        calls += "healthCheck"
        return TseDto.HealthCheckResultDto(
            healthy = true,
            health = TseHealthState.HEALTHY,
            initialized = true,
            validTime = true,
            passedSelfTest = true,
            remainingSignatures = 19_999_923L,
            availableCapacity = 7_999_987_655L,
            certificateExpirationDate = 1_900_000_000_000L,
            timestamp = 1L,
        )
    }

    override suspend fun flashHealth(): TseDto.FlashHealthResultDto {
        calls += "flashHealth"
        return TseDto.FlashHealthResultDto(
            success = true,
            uncorrectableEccErrors = 0L,
            percentageRemainingSpareBlocks = 98,
            percentageRemainingEraseCounts = 97,
            percentageRemainingTenYearsDataRetention = 96,
            needsReplacement = false,
            timestamp = 1L,
        )
    }

    override suspend fun ping(): Boolean {
        calls += "ping"
        return true
    }

    override suspend fun selfTest(clientId: String?): TseDto.SelfTestResultDto {
        calls += "selfTest($clientId)"
        return TseDto.SelfTestResultDto(success = true, message = "Self test passed", durationMs = 42L, timestamp = 1L)
    }

    override suspend fun updateTime(): TseDto.TimeUpdateResultDto {
        calls += "updateTime"
        return TseDto.TimeUpdateResultDto(success = true, tseTimestamp = 1_800_000_000L, timestamp = 1L)
    }

    override suspend fun exportFull(outputPath: String): TseDto.ExportResultDto {
        calls += "exportFull($outputPath)"
        return written(outputPath, "full.tar", "FULL")
    }

    override suspend fun exportIncremental(
        outputPath: String,
        lastState: String?,
        maxExportSize: Long,
    ): TseDto.ExportResultDto {
        calls += "exportIncremental($outputPath,$lastState,$maxExportSize)"
        return written(outputPath, "incremental.tar", "INCREMENTAL").copy(newState = "state-2")
    }

    override suspend fun exportTimeFiltered(
        outputPath: String,
        startDate: Long,
        endDate: Long,
        clientId: String?,
    ): TseDto.ExportResultDto {
        calls += "exportTimeFiltered($outputPath,$startDate,$endDate,$clientId)"
        return written(outputPath, "time.tar", "TIME_FILTERED")
    }

    override suspend fun exportTransactionFiltered(
        outputPath: String,
        startTransaction: Long,
        endTransaction: Long,
        clientId: String?,
    ): TseDto.ExportResultDto {
        calls += "exportTransactionFiltered($outputPath,$startTransaction,$endTransaction,$clientId)"
        return written(outputPath, "transactions.tar", "TRANSACTION_FILTERED")
    }

    override suspend fun getExportSize(lastState: String?): TseDto.ExportSizeDto {
        calls += "getExportSize($lastState)"
        return TseDto.ExportSizeDto(
            fullExportSizeBytes = 2048L,
            fullExportSizeSectors = 4L,
            incrementalExportSizeBytes = if (lastState == null) 0L else 512L,
            incrementalExportSizeSectors = if (lastState == null) 0L else 1L,
            hasStateForIncremental = lastState != null,
            timestamp = 1L,
        )
    }

    override suspend fun factoryReset(): TseDto.AdminResultDto {
        calls += "factoryReset"
        return TseDto.AdminResultDto(success = true, message = "Factory reset done", timestamp = 1L)
    }

    override suspend fun restartServer(): TseDto.AdminResultDto {
        calls += "restartServer"
        return TseDto.AdminResultDto(success = true, message = "restarting", timestamp = 1L)
    }

    override suspend fun decommission(): TseDto.AdminResultDto {
        calls += "decommission"
        return TseDto.AdminResultDto(success = true, message = "Decommissioned", timestamp = 1L)
    }

    override suspend fun disableExportIfCspTestFails(): TseDto.AdminResultDto {
        calls += "disableExportIfCspTestFails"
        return TseDto.AdminResultDto(success = true, message = "CSP test passed, export stays enabled", timestamp = 1L)
    }

    override suspend fun browseEntries(request: TseDto.LogEntryBrowseRequestDto): TseDto.LogEntryBrowseResultDto {
        calls += "browseEntries(${request.direction},${request.entryId},${request.count})"
        return TseDto.LogEntryBrowseResultDto(
            entries =
                listOf(
                    TseDto.LogEntryDto(
                        id = 7L,
                        type = "TRANSACTION",
                        logMessageHex = "3081",
                        processDataHex = "",
                        logMessageSize = 2L,
                        processDataSize = 0L,
                    ),
                ),
            totalCount = 1,
            hasMore = false,
        )
    }

    override suspend fun exportLcm(): TseDto.LcmExportResultDto {
        calls += "exportLcm"
        return TseDto.LcmExportResultDto(success = true, message = "LCM exported", formatVersion = "v1", filePath = "/fake/lcm.bin")
    }

    override suspend fun checkFirmwareUpdate(): TseDto.FirmwareUpdateCheckResultDto {
        calls += "checkFirmwareUpdate"
        return TseDto.FirmwareUpdateCheckResultDto(
            updateAvailable = true,
            bundledUpdateAvailable = true,
            bundledVersion = "5.10.2",
            message = "Update available",
            timestamp = 1L,
        )
    }

    override suspend fun applyBundledFirmwareUpdate(): TseDto.FirmwareApplyResultDto {
        calls += "applyBundledFirmwareUpdate"
        return TseDto.FirmwareApplyResultDto(success = true, message = "Firmware applied", previousVersion = "5.9.0", newVersion = "5.10.2")
    }

    override suspend fun listClients(): TseDto.ClientListResultDto {
        calls += "listClients"
        listClientsFailure?.let { throw it }
        return TseDto.ClientListResultDto(success = true, clients = listOf("TER-001", "TER-002"), count = 2, timestamp = 1L)
    }

    override suspend fun listTransactions(clientId: String?): TseDto.TransactionListResultDto {
        calls += "listTransactions($clientId)"
        return TseDto.TransactionListResultDto(success = true, transactionNumbers = listOf(41L, 42L), count = 2, timestamp = 1L)
    }

    override suspend fun lastTransaction(clientId: String?): TseDto.LastTransactionResultDto {
        calls += "lastTransaction($clientId)"
        return TseDto.LastTransactionResultDto(
            success = true,
            transactionNumber = 42L,
            signatureCounter = 99L,
            logTime = 1_800_000_000L,
            serialNumberHex = SERIAL_HEX,
            signatureBase64 = "c2ln",
            timestamp = 1L,
        )
    }

    override suspend fun logoutAdmin(): TseDto.AdminResultDto {
        calls += "logoutAdmin"
        return TseDto.AdminResultDto(success = true, message = "logged out", timestamp = 1L)
    }

    /** Writes a stand-in TAR into [outputPath] so a sidecar can be recorded beside it. */
    private fun written(
        outputPath: String,
        name: String,
        type: String,
    ): TseDto.ExportResultDto {
        val dir = File(outputPath).apply { mkdirs() }
        val file = File(dir, name).apply { writeBytes(TAR_BYTES) }
        return TseDto.ExportResultDto(
            success = true,
            exportType = type,
            filePath = file.absolutePath,
            fileName = file.name,
            fileSize = TAR_BYTES.size.toLong(),
            bytesExported = TAR_BYTES.size.toLong(),
            timestamp = 1L,
            allDataExported = true,
            message = "exported",
        )
    }

    companion object {
        const val SERIAL_HEX = "ABAB"
        val TAR_BYTES: ByteArray = "fake-tar-content".toByteArray()
    }
}
