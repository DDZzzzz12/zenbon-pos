package org.example.project.features.settings.presentation.viewmodel

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.example.project.core.data.remote.DsfinvkApiClient
import org.example.project.core.data.remote.TseQueueApiClient
import org.example.project.core.domain.dto.dsfinvk.DsfinvkExportDto
import org.example.project.core.domain.dto.tse.TseSigningQueueDto
import org.example.project.core.domain.enums.tse.TseEntityType
import org.example.project.core.domain.enums.tse.TseSigningStatus
import org.example.project.core.error.PosErrorCode
import org.example.project.core.network.error.PosApiException
import org.example.project.core.presentation.strings.keys.TseSettingsKeys
import org.example.project.features.settings.presentation.state.OperationResult
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs

/**
 * The server answers a queue retry or cancel with the queue entry itself. The client used to expect
 * an `EntryOperationResponseDto` (success/message) that no server code produced, so every successful
 * retry or cancel failed to decode and showed as an error; a refusal showed the raw `UiError` text.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TseQueueEntryActionsTest {
    private val dispatcher = StandardTestDispatcher()
    private val queueApi = FakeQueueApi()
    private lateinit var vm: TseSettingsViewModel

    @BeforeTest
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        vm = TseSettingsViewModel(FakeTseSettingsApi(), queueApi, unusedDsfinvkApi, FakeTerminalApi())
    }

    @AfterTest
    fun tearDown() = Dispatchers.resetMain()

    @Test
    fun a_retry_that_signed_shows_the_signed_success() =
        runTest(dispatcher) {
            queueApi.retryAnswer = entry(TseSigningStatus.SIGNED)

            vm.retryEntry(ENTRY_ID)
            advanceUntilIdle()

            assertEquals(OperationResult.Localized(TseSettingsKeys.retryEntrySigned, success = true), vm.uiState.value.operationResult)
            assertFalse(vm.uiState.value.isPerformingOperation)
        }

    @Test
    fun a_retry_that_did_not_sign_is_a_warning_not_a_success() =
        runTest(dispatcher) {
            queueApi.retryAnswer = entry(TseSigningStatus.FAILED)

            vm.retryEntry(ENTRY_ID)
            advanceUntilIdle()

            assertEquals(OperationResult.Localized(TseSettingsKeys.retryEntryNotSigned, success = false), vm.uiState.value.operationResult)
        }

    @Test
    fun a_cancel_shows_the_cancelled_success() =
        runTest(dispatcher) {
            vm.cancelEntry(ENTRY_ID, "Bon storniert, nicht signierbar")
            advanceUntilIdle()

            assertEquals(OperationResult.Localized(TseSettingsKeys.entryCancelled, success = true), vm.uiState.value.operationResult)
            assertEquals("Bon storniert, nicht signierbar", queueApi.cancelReasons.single())
        }

    @Test
    fun a_refused_retry_carries_the_typed_error_for_a_localized_message() =
        runTest(dispatcher) {
            queueApi.retryError = PosApiException(PosErrorCode.TSE_UNREACHABLE, 503, "No TSE is reachable", "trace-7")

            vm.retryEntry(ENTRY_ID)
            advanceUntilIdle()

            val result = assertIs<OperationResult.Error>(vm.uiState.value.operationResult)
            assertEquals(PosErrorCode.TSE_UNREACHABLE, result.error.code)
            assertFalse(vm.uiState.value.isPerformingOperation)
        }

    private class FakeQueueApi : TseQueueApiClient {
        var retryAnswer: TseSigningQueueDto.QueueEntryResponseDto = entry(TseSigningStatus.SIGNED)
        var retryError: PosApiException? = null
        val cancelReasons = mutableListOf<String>()

        // The refresh after an action is not under test: answer it with a handled failure.
        override suspend fun getQueueStatus(): TseSigningQueueDto.QueueStatusDto = throw refreshNotUnderTest()

        override suspend fun getQueueEntries(
            status: TseSigningStatus?,
            limit: Int,
            offset: Int,
        ): List<TseSigningQueueDto.QueueEntryResponseDto> = throw refreshNotUnderTest()

        override suspend fun retryEntry(entryId: Long): TseSigningQueueDto.QueueEntryResponseDto {
            retryError?.let { throw it }
            return retryAnswer
        }

        override suspend fun cancelEntry(
            entryId: Long,
            reason: String,
        ): TseSigningQueueDto.QueueEntryResponseDto {
            cancelReasons += reason
            return entry(TseSigningStatus.CANCELLED)
        }

        override suspend fun pauseService(): TseSigningQueueDto.ServiceControlResponseDto = TODO()

        override suspend fun resumeService(): TseSigningQueueDto.ServiceControlResponseDto = TODO()

        override suspend fun triggerRetry(): TseSigningQueueDto.TriggerRetryResponseDto = TODO()

        override suspend fun cleanupOldEntries(olderThanDays: Int): TseSigningQueueDto.CleanupResultDto = TODO()

        private fun refreshNotUnderTest() = PosApiException(PosErrorCode.INTERNAL_ERROR, 500, "not under test", null)
    }

    private companion object {
        const val ENTRY_ID = 42L

        fun entry(status: TseSigningStatus) =
            TseSigningQueueDto.QueueEntryResponseDto(
                id = ENTRY_ID,
                referenceId = "7",
                entityType = TseEntityType.BILL,
                processType = "Kassenbeleg-V1",
                clientId = "TER-001",
                signingStatus = status,
                retryCount = 1,
                maxRetries = 10,
                lastError = null,
                lastErrorCode = null,
                createdAt = "2026-11-28T10:00:00",
                lastAttemptAt = null,
                signedAt = null,
                nextRetryAt = null,
                priority = 0,
                tseTransactionId = null,
            )

        val unusedDsfinvkApi =
            object : DsfinvkApiClient {
                override suspend fun exportZip(request: DsfinvkExportDto.ExportRequestDto): ByteArray = TODO()

                override suspend fun validate(
                    startDate: String,
                    endDate: String,
                ): DsfinvkExportDto.ValidationResultDto = TODO()

                override suspend fun getStatistics(
                    startDate: String,
                    endDate: String,
                ): DsfinvkExportDto.ExportStatisticsDto = TODO()
            }
    }
}
