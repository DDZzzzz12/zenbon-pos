package org.example.project.admin.features.settings

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.example.project.admin.core.presentation.strings.AdminStringKeys
import org.example.project.admin.features.settings.presentation.sections.VatRateField
import org.example.project.admin.features.settings.presentation.sections.VatViewModel
import org.example.project.admin.features.settings.presentation.sections.validateVatRateInput
import org.example.project.core.data.remote.VatApiClient
import org.example.project.core.domain.dto.setup.VatDto
import org.example.project.core.domain.enums.setup.GermanVatRate
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The client half of the VAT-rate reference guard (slice-5 ruling Q3 (c)): a rate the server reports as referenced
 * (`VatResponseDto.isReferenced`: order items, bills or closings use it) is never sent for deletion, and the edit form
 * refuses a change of its rate. The server refuses both with 409.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class VatReferencedRateGuardTest {
    private val dispatcher = StandardTestDispatcher()

    @BeforeTest fun setUp() = Dispatchers.setMain(dispatcher)

    @AfterTest fun tearDown() = Dispatchers.resetMain()

    @Test
    fun aReferencedRateIsNeverSentForDeletion() =
        runTest(dispatcher) {
            val api = DeletingVatApiClient()
            val vm = VatViewModel(api)
            vm.refresh()
            advanceUntilIdle()

            vm.delete("A")
            advanceUntilIdle()
            assertEquals(emptyList(), api.deleted, "the referenced rate stays")

            vm.delete("B")
            advanceUntilIdle()
            assertEquals(listOf("B"), api.deleted, "an unreferenced rate is deleted")
            assertNull(vm.state.error)
        }

    @Test
    fun aReferencedRateKeepsItsRateInTheForm() {
        val frozen = GermanVatRate.configurableRates.first()
        val other = GermanVatRate.configurableRates.first { it != frozen }
        assertEquals(
            mapOf(VatRateField.RATE to AdminStringKeys.SettingsVatRateReferenced),
            validateVatRateInput("A", "STANDARD_19", other, frozenRate = frozen),
        )
        assertTrue(validateVatRateInput("A", "RENAMED", frozen, frozenRate = frozen).isEmpty(), "a rename stays allowed")
    }

    @Test
    fun aReferencedHistoricalRateCanStillBeRenamed() {
        assertTrue(
            validateVatRateInput("A", "RENAMED", GermanVatRate.HIST_GENERAL_16, frozenRate = GermanVatRate.HIST_GENERAL_16).isEmpty(),
            "the frozen historical rate is not refused as not selectable",
        )
        assertEquals(
            mapOf(VatRateField.RATE to AdminStringKeys.SettingsVatRateNotSelectable),
            validateVatRateInput("B", "OLD_16", GermanVatRate.HIST_GENERAL_16),
            "an unreferenced historical rate is still refused",
        )
    }

    private class DeletingVatApiClient : VatApiClient {
        val deleted = mutableListOf<String>()

        override suspend fun getAllVatRates(): List<VatDto.VatResponseDto> =
            listOf(
                VatDto.VatResponseDto(vatId = "A", vatClass = "STANDARD_19", vatRate = 0.19, vatPercentage = "19.00%", isReferenced = true),
                VatDto.VatResponseDto(vatId = "B", vatClass = "REDUCED_7", vatRate = 0.07, vatPercentage = "7.00%"),
            )

        override suspend fun createVatRate(request: VatDto.CreateVatRequestDto): VatDto.VatResponseDto = throw NotImplementedError()

        override suspend fun updateVatRate(
            vatId: String,
            request: VatDto.UpdateVatRequestDto,
        ): VatDto.VatResponseDto = throw NotImplementedError()

        override suspend fun deleteVatRate(vatId: String) {
            deleted += vatId
        }
    }
}
