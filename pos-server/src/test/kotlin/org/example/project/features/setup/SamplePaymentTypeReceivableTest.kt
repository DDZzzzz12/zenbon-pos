package org.example.project.features.setup

import kotlinx.coroutines.runBlocking
import org.example.project.core.domain.dto.setup.InitialSetupDto
import org.example.project.core.domain.enums.setup.SetupSteps
import org.example.project.features.payment.domain.repository.PaymentTypeRepository
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.platform.initialSetupService
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Slice 4c-3: the sample seed is the first place a tender is marked receivable. ÜBERWEISUNG means
 * "auf Rechnung" — settling with it opens a receivable rather than taking money — and by this slice
 * both ways to clear one (bank reconciliation, till clearing) already exist. Every other default
 * tender takes money and must stay non-receivable, or an ordinary card sale would be booked as an
 * open debt.
 */
@Tag("testdb")
@DisplayName("Sample seed — ÜBERWEISUNG is the only receivable default tender (4c-3)")
class SamplePaymentTypeReceivableTest {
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

    private val samplePaymentTypes =
        InitialSetupDto.InitialSetupRequestDto(
            setupStep = SetupSteps.PAYMENT_TYPES_SETUP,
            data = InitialSetupDto.PaymentTypesSetupRequestDto(useSamplePaymentTypes = true),
        )

    @Test
    fun `the seed marks only the bank transfer receivable`() =
        runBlocking {
            service.executeSetupStep(samplePaymentTypes)

            val all = db.seed.read { db.seed.repository<PaymentTypeRepository>().getAllPaymentTypes(includeInactive = true) }
            val transfer =
                assertNotNull(
                    all.firstOrNull { it.name == "ÜBERWEISUNG" },
                    "the sample seed must create ÜBERWEISUNG",
                )
            assertTrue(transfer.createsReceivable, "a bank transfer is settled auf Rechnung")

            val takingTenders = all.filter { it.name != "ÜBERWEISUNG" }
            assertTrue(takingTenders.isNotEmpty(), "the seed also creates cash and card tenders")
            assertTrue(
                takingTenders.none { it.createsReceivable },
                "every money-taking tender must stay non-receivable, got " +
                    takingTenders.filter { it.createsReceivable }.map { it.name },
            )
        }
}
