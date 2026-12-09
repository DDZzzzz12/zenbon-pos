package org.example.project.features.contract

import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.enums.scheduler.ScheduledJobType
import org.example.project.db.Transactor
import org.example.project.features.contract.data.service.InstalmentGenerator
import org.example.project.features.contract.domain.models.ContractInterval
import org.example.project.features.contract.domain.repository.ContractRepository
import org.example.project.features.scheduler.data.service.executors.ContractInstalmentJobExecutor
import org.example.project.testutils.seed.accounting.AccountingScopeTest
import org.example.project.testutils.seed.accounting.DbContract
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The executor is the only place a clock enters this feature — everything below it takes `today` as
 * an argument. What it owes the scheduler is a truthful count, including a zero on the re-run that
 * follows a restart.
 */
@Tag("testdb")
@DisplayName("Contract instalment job")
class ContractInstalmentJobExecutorTest : AccountingScopeTest() {
    private val executor by lazy { ContractInstalmentJobExecutor(InstalmentGenerator(repository<ContractRepository>(), repository<Transactor>())) }

    @Test
    fun `it is the executor for the contract instalment job type`() {
        assertEquals(ScheduledJobType.CONTRACT_INSTALMENTS, executor.type)
    }

    @Test
    fun `it reports what it created, and reports zero on a second run`() {
        tx { newContract() }

        val first = runBlocking { executor.execute("{}") }
        val second = runBlocking { executor.execute("{}") }

        assertTrue(first.contains("2"), "the current period plus the next, reported: $first")
        assertTrue(second.contains("0"), "a re-run after a restart creates nothing: $second")
        tx {
            assertEquals(2, fx.instalments.all().count(), "and the row count is unchanged")
        }
    }

    /** The executor opens its own transaction, so a bare call must not need one around it. */
    @Test
    fun `it opens its own transaction`() {
        tx { newContract() }

        runBlocking { executor.execute("{}") }

        tx { assertTrue(fx.instalments.all().count() > 0) }
    }

    /**
     * The contract's start date is far in the past and it has no end, so whatever "today" the clock
     * reports, the rolling window is non-empty — the assertion above does not depend on the date the
     * suite happens to run on.
     */
    private fun newContract(): DbContract =
        fx.contracts.insert {
            this.shopId = seededShopId
            name = "Miete Ladenlokal"
            interval = ContractInterval.MONTHLY.name
            dueDay = 1
            startDate = LocalDateTime(2020, 1, 1, 0, 0)
            expectedAmount = BigDecimal("1250.0000")
        }
}
