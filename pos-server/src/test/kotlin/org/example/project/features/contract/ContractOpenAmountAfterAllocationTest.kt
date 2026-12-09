package org.example.project.features.contract

import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.dto.allocation.AllocationDto
import org.example.project.features.allocation.domain.service.AllocationService
import org.example.project.features.contract.domain.service.ContractService
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.accounting.alloc
import org.example.project.testutils.seed.accounting.allocation
import org.example.project.testutils.seed.accounting.instalment
import org.example.project.testutils.seed.testDbApp
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.koin.core.context.GlobalContext
import java.math.BigDecimal
import kotlin.test.assertEquals

/**
 * The residual the deferred allocation path writes onto an instalment is what the contract screen
 * shows. Both services come from the running application's Koin, so the test is indifferent to how
 * the contract tables are accessed.
 */
@Tag("testdb")
@DisplayName("Contract open amount after allocation")
class ContractOpenAmountAfterAllocationTest {
    private lateinit var db: TestDbScope

    private fun bind(scope: TestDbScope) {
        db = scope
    }

    @Test
    fun `allocating onto an instalment shows its residual on the contract screen`() {
        testDbApp(setupData = { db ->
            bind(db)
            db.seed.shop()
            db.seed.manager()
        }) { _, _ ->
            val contracts = GlobalContext.get().get<ContractService>()
            val allocations = GlobalContext.get().get<AllocationService>()
            val (txId, instalmentId, contractId) =
                db.seed.write {
                    val instalment =
                        db.alloc.newInstalment(
                            expected = BigDecimal("1250.0000"),
                            // Far future on purpose: the service derives OVERDUE from the real clock, so any
                            // date a test run can reach would eventually turn PARTIAL into OVERDUE.
                            dueDate = LocalDateTime(2099, 1, 1, 0, 0),
                        )
                    Triple(
                        db.alloc.newResolvedBankTransaction(BigDecimal("1250.0000")).id,
                        instalment.id,
                        instalment.contractId,
                    )
                }

            val created =
                runBlocking {
                    allocations.create(
                        AllocationDto.CreateRequestDto(
                            sourceKind = "BANK_TRANSACTION",
                            targetKind = "CONTRACT_INSTALMENT",
                            amount = "400.0000",
                            bankTransactionId = txId,
                            contractInstalmentId = instalmentId,
                        ),
                        "tester",
                    )
                }

            val partial = runBlocking { contracts.instalments(contractId) }.items.single { it.id == instalmentId }
            assertEquals("850.0000", partial.openAmount)
            assertEquals("PARTIAL", partial.status)

            runBlocking { allocations.reverse(created.allocation.id, null) }

            val restored = runBlocking { contracts.instalments(contractId) }.items.single { it.id == instalmentId }
            assertEquals("1250.0000", restored.openAmount)
        }
    }
}
