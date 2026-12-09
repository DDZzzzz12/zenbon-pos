package org.example.project.features.setup

import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.runBlocking
import org.example.project.core.domain.dto.setup.InitialSetupDto
import org.example.project.core.domain.enums.setup.SetupSteps
import org.example.project.features.setup.data.service.InitialSetupServiceImpl
import org.example.project.infrastructure.errors.PosException
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.platform.initialSetupService
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Round-3 STAM-4 — primary rate-config path. The setup wizard's custom-rate step
 * ([InitialSetupServiceImpl.executeVatSetup]) creates rates DIRECTLY via the repository, bypassing
 * [org.example.project.features.setup.data.service.VatServiceImpl]. This test locks the same
 * mappability guard onto that path: an unmappable custom rate (10 %) is rejected with 422, while a
 * mapped custom rate (7.8 %) is accepted.
 */
@Tag("testdb")
@DisplayName("InitialSetup wizard — reject unmappable custom VAT rates (STAM-4)")
class InitialSetupVatRateMappingTest {
    private lateinit var db: TestDbScope
    private val service by lazy { db.initialSetupService() }

    @BeforeEach
    fun setup() {
        db = TestDbScope.open()
    }

    @AfterEach
    fun teardown() {
        db.close()
    }

    private fun vatCount(): Long = db.sql.long("SELECT COUNT(*) FROM vat")

    private fun vatSetupRequest(vararg custom: InitialSetupDto.VatRateDto) =
        InitialSetupDto.InitialSetupRequestDto(
            setupStep = SetupSteps.VAT_SETUP,
            data =
                InitialSetupDto.VatSetupRequestDto(
                    createStandardGermanRates = false,
                    customRates = custom.toList(),
                ),
        )

    @Test
    fun `wizard rejects an unmapped 10 percent custom rate with 422`() {
        val ex =
            assertFailsWith<PosException> {
                runBlocking {
                    service.executeSetupStep(
                        vatSetupRequest(
                            InitialSetupDto.VatRateDto(vatClass = "X", vatRate = 0.10, description = "custom"),
                        ),
                    )
                }
            }
        assertEquals(HttpStatusCode.UnprocessableEntity, ex.httpStatus, "unmappable custom rate must be 422")
        assertTrue(
            ex.message?.contains("not a DSFinV-K-mappable rate") == true,
            "message must explain the rate is unmappable; got: ${ex.message}",
        )
        // No rate should have been persisted (the guard fires before create).
        assertEquals(0, vatCount(), "no VAT rate must be persisted on rejection")
    }

    @Test
    fun `wizard accepts a mapped 7,8 percent custom rate`() {
        runBlocking {
            service.executeSetupStep(
                vatSetupRequest(
                    InitialSetupDto.VatRateDto(vatClass = "AVG3", vatRate = 0.078, description = "avgthree"),
                ),
            )
        }
        assertEquals(1, vatCount(), "the mapped custom rate must be persisted")
    }

    @Test
    fun `wizard standard German rates path succeeds`() {
        runBlocking {
            service.executeSetupStep(
                InitialSetupDto.InitialSetupRequestDto(
                    setupStep = SetupSteps.VAT_SETUP,
                    data = InitialSetupDto.VatSetupRequestDto(createStandardGermanRates = true),
                ),
            )
        }
        // Standard German rates (19/7/0) are all mapped — normal setup is unaffected by the guard.
        assertTrue(vatCount() > 0, "standard German rates must be created")
    }
}
