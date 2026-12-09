package org.example.project.features.allocation

import kotlinx.coroutines.runBlocking
import org.example.project.core.domain.dto.allocation.AllocationDto
import org.example.project.core.error.PosErrorCode
import org.example.project.infrastructure.errors.PosException
import org.example.project.testutils.seed.accounting.AccountingScopeTest
import org.example.project.testutils.seed.accounting.allocation
import org.example.project.testutils.seed.accounting.allocationService
import org.example.project.testutils.seed.accounting.instalment
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

/**
 * The target slice 3b refused on purpose. What matters is that an instalment's residual is
 * maintained by the same machinery as an invoice's — recomputed from the surviving rows, never
 * adjusted by a delta — so `ResidualInvariantTest`'s guarantee extends to it rather than being
 * duplicated beside it.
 *
 * Every reload reads in its own transaction: within one, the former Exposed identity map could serve back the
 * instance just written rather than what the column actually stored.
 */
@Tag("testdb")
@DisplayName("Instalment allocation")
class InstalmentAllocationTest : AccountingScopeTest() {
    private val service by lazy {
        seed.allocationService()
    }

    private fun setup() {
        seed.manager()
    }

    private fun request(
        transactionId: Long,
        instalmentId: Long?,
        amount: String,
    ) = AllocationDto.CreateRequestDto(
        sourceKind = "BANK_TRANSACTION",
        targetKind = "CONTRACT_INSTALMENT",
        amount = amount,
        bankTransactionId = transactionId,
        contractInstalmentId = instalmentId,
    )

    @Test
    fun `assigning part of a payment to an instalment leaves the rest open`() {
        setup()
        val (tx, instalment) =
            tx {
                alloc.newResolvedBankTransaction(BigDecimal("100.0000")).id to
                    alloc.newInstalment(expected = BigDecimal("100.0000")).id
            }

        val response = runBlocking { service.create(request(tx, instalment, "60.00"), "tester") }

        assertEquals(0, BigDecimal("40.0000").compareTo(BigDecimal(response.sourceOpenAmount!!)))
        assertEquals(0, BigDecimal("40.0000").compareTo(BigDecimal(response.targetOpenAmount!!)))
    }

    @Test
    fun `assigning the full amount settles the instalment`() {
        setup()
        val (tx, instalment) =
            tx {
                alloc.newResolvedBankTransaction(BigDecimal("100.0000")).id to
                    alloc.newInstalment(expected = BigDecimal("100.0000")).id
            }

        val response = runBlocking { service.create(request(tx, instalment, "100.00"), "tester") }

        assertEquals(0, BigDecimal.ZERO.compareTo(BigDecimal(response.targetOpenAmount!!)))
    }

    @Test
    fun `reversing restores the instalment's residual`() {
        setup()
        val (tx, instalment) =
            tx {
                alloc.newResolvedBankTransaction(BigDecimal("100.0000")).id to
                    alloc.newInstalment(expected = BigDecimal("100.0000")).id
            }
        val created = runBlocking { service.create(request(tx, instalment, "60.00"), "tester") }

        runBlocking { service.reverse(created.allocation.id, null) }

        tx {
            val reloaded = fx.instalments.findById(instalment)!!
            assertEquals(0, BigDecimal("100.0000").compareTo(reloaded.openAmount!!))
        }
    }

    /**
     * An instalment is an expectation, not a debt: a variable Strom bill genuinely comes in above
     * what was expected, so the service does not guard the target side. The residual goes negative
     * rather than clamping, which is what keeps the overshoot visible.
     */
    @Test
    fun `paying more than expected is allowed and shows as a negative residual`() {
        setup()
        val (tx, instalment) =
            tx {
                alloc.newResolvedBankTransaction(BigDecimal("200.0000")).id to
                    alloc.newInstalment(expected = BigDecimal("100.0000")).id
            }

        val response = runBlocking { service.create(request(tx, instalment, "150.00"), "tester") }

        assertEquals(0, BigDecimal("-50.0000").compareTo(BigDecimal(response.targetOpenAmount!!)))
    }

    /**
     * With nothing expected there is no residual to state. Substituting zero would render the
     * instalment settled the moment a single cent was assigned to it.
     */
    @Test
    fun `an instalment with no expected amount keeps a null residual`() {
        setup()
        val (tx, instalment) =
            tx {
                alloc.newResolvedBankTransaction(BigDecimal("100.0000")).id to
                    alloc.newInstalment(expected = null).id
            }

        val response = runBlocking { service.create(request(tx, instalment, "60.00"), "tester") }

        assertNull(response.targetOpenAmount)
        tx { assertNull(fx.instalments.findById(instalment)!!.openAmount) }
    }

    @Test
    fun `an unknown instalment id is a 404`() {
        setup()
        val tx =
            tx { alloc.newResolvedBankTransaction(BigDecimal("100.0000")).id }

        val error =
            assertFailsWith<PosException> {
                runBlocking { service.create(request(tx, 999_999, "10.00"), "tester") }
            }
        assertEquals(PosErrorCode.RESOURCE_NOT_FOUND, error.code)
    }

    @Test
    fun `CONTRACT_INSTALMENT without an id is a 400`() {
        setup()
        val tx =
            tx { alloc.newResolvedBankTransaction(BigDecimal("100.0000")).id }

        val error =
            assertFailsWith<PosException> {
                runBlocking { service.create(request(tx, instalmentId = null, amount = "10.00"), "tester") }
            }
        assertEquals(PosErrorCode.INVALID_REQUEST, error.code)
    }
}
