package org.example.project.features.salesinvoice

import kotlinx.coroutines.runBlocking
import org.example.project.core.domain.dto.salesinvoice.SalesInvoiceDto
import org.example.project.core.locks.AccountingLocks
import org.example.project.db.DatabaseEngine
import org.example.project.db.LockKey
import org.example.project.db.WriteLock
import org.example.project.features.salesinvoice.data.repository.ArNumberSequenceRepositoryImpl
import org.example.project.features.salesinvoice.data.service.SalesInvoiceServiceImpl
import org.example.project.testutils.seed.testDbApp
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.koin.core.context.GlobalContext
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * The till settlement's first transaction and the AR cancellation take `AccountingLocks.ALLOCATION_LEDGER` as their
 * **first statement**: before the invoice is read (its open amount and status are what the lock protects) and before
 * the bill-number month row or the AR number row, so the lock order stays ledger key -> numbering locks.
 *
 * The lock here refuses the ledger key with a sentinel. Asked about an invoice that does not exist, each path must
 * fail with that sentinel, not with its "not found": anything read before the lock would have answered 404 first.
 * Runs on TestDb since step 5 S4j (the order of calls is engine-neutral; `AllocationLedgerLockPostgresTest` proves
 * the waiting).
 *
 * RED without `writeLock.lock(AccountingLocks.ALLOCATION_LEDGER)` at the top of `settleAtTill`'s first `dbQuery` or of
 * `cancelInTransaction`: the call answers its 404 for the missing invoice instead.
 */
@Tag("testdb")
@Tag("testdb")
class SalesInvoiceLedgerLockFirstTest {
    private class LedgerTaken : RuntimeException("ALLOCATION_LEDGER taken")

    /** Throws [LedgerTaken] for the ledger key and records every key asked for. */
    private class RefusingLedgerLock : WriteLock {
        val keys = mutableListOf<LockKey>()

        override fun lock(key: LockKey) {
            keys += key
            if (key == AccountingLocks.ALLOCATION_LEDGER) throw LedgerTaken()
        }

        override suspend fun <T> withSessionLock(
            key: LockKey,
            block: suspend () -> T,
        ): T {
            lock(key)
            return block()
        }
    }

    private fun engine(): DatabaseEngine = GlobalContext.get().get()

    private fun service(lock: WriteLock) =
        SalesInvoiceServiceImpl(
            numbers = ArNumberSequenceRepositoryImpl(engine()),
            billFacts = GlobalContext.get().get(),
            configManager = GlobalContext.get().get(),
            allocationWriter = GlobalContext.get().get(),
            dbErrors = engine().errors,
            writeLock = lock,
            invoices = GlobalContext.get().get(),
            debtors = GlobalContext.get().get(),
            shops = GlobalContext.get().get(),
            documents = GlobalContext.get().get(),
            tx = GlobalContext.get().get(),
            archiver = GlobalContext.get().get(),
            auditor = GlobalContext.get().get(),
            terminals = GlobalContext.get().get(),
            employees = GlobalContext.get().get(),
            clearingBills = GlobalContext.get().get(),
        )

    @Test
    fun `the till settlement takes the ledger key before it reads the invoice`() {
        testDbApp(setupData = { it.seed.shop() }) { _, _ ->
            val lock = RefusingLedgerLock()

            assertFailsWith<LedgerTaken> {
                runBlocking {
                    service(lock).settleAtTill(
                        invoiceId = 987_654,
                        request = SalesInvoiceDto.SettleAtTillRequestDto(paymentTypeId = 1, amount = "10.00"),
                        employeeId = UUID.randomUUID(),
                        deviceId = "till-1",
                    )
                }
            }
            assertEquals(listOf(AccountingLocks.ALLOCATION_LEDGER), lock.keys, "the ledger key is the first lock")
        }
    }

    @Test
    fun `the AR cancellation takes the ledger key before it reads the invoice`() {
        testDbApp(setupData = { it.seed.shop() }) { _, _ ->
            val lock = RefusingLedgerLock()

            assertFailsWith<LedgerTaken> {
                runBlocking { service(lock).cancel(invoiceId = 987_654, cancelledBy = UUID.randomUUID(), reason = "Doppelt") }
            }
            assertEquals(listOf(AccountingLocks.ALLOCATION_LEDGER), lock.keys, "the ledger key is the first lock")
        }
    }
}
