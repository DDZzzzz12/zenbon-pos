package org.example.project.features.monthlyclose.checks

import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.dto.bill.BillDto
import org.example.project.core.domain.dto.monthlyclose.MonthlyCloseDetailCodes
import org.example.project.core.domain.dto.monthlyclose.MonthlyCloseDto
import org.example.project.core.domain.enums.tse.TseSigningStatus
import org.example.project.features.bill.domain.models.BillOwnLinks
import org.example.project.features.bill.domain.models.BillRecord
import org.example.project.features.bill.domain.models.BillSearchFilter
import org.example.project.features.bill.domain.models.NewBill
import org.example.project.features.bill.domain.repository.BillRepository
import org.example.project.features.monthlyclose.data.service.checks.OpenBillsCheck
import org.example.project.money.Decimal
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

class OpenBillsCheckTest {
    private val startLdt = LocalDateTime(2026, 5, 1, 0, 0, 0)
    private val endLdt = LocalDateTime(2026, 6, 1, 0, 0, 0)

    @Test
    fun `PASSED when zero open bills in window`() =
        runBlocking {
            val repo = StubBillRepository(openCount = 0)
            val check = OpenBillsCheck(repo)

            val result = check.run(startLdt, endLdt)

            assertEquals(MonthlyCloseDto.ChecklistStatus.PASSED, result.status)
            assertEquals("no_open_bills", result.id)
            assertEquals(0, result.affectedCount)
        }

    @Test
    fun `FAILED when one or more open bills in window`() =
        runBlocking {
            val repo = StubBillRepository(openCount = 3)
            val check = OpenBillsCheck(repo)

            val result = check.run(startLdt, endLdt)

            assertEquals(MonthlyCloseDto.ChecklistStatus.FAILED, result.status)
            assertEquals(3, result.affectedCount)
            assertEquals(MonthlyCloseDto.SectionId.DISCREPANCIES, result.jumpTo)
            assertEquals(MonthlyCloseDetailCodes.OPEN_BILLS, result.detailCode)
            assertEquals(listOf("3"), result.detailArgs)
        }

    // ---------------------------------------------------------------------------
    // Minimal stub repository — only countOpenInWindow is relevant
    // ---------------------------------------------------------------------------

    private class StubBillRepository(
        private val openCount: Int,
    ) : BillRepository {
        override fun countOpenInWindow(
            start: LocalDateTime,
            end: LocalDateTime,
        ) = openCount

        override fun countUnsignedTseInWindow(
            start: LocalDateTime,
            end: LocalDateTime,
        ) = 0

        override fun existsClosedBillsBetween(
            start: LocalDateTime,
            end: LocalDateTime,
        ) = false

        override fun findRecord(id: Long): BillRecord? = null

        override fun byNumber(number: String): BillRecord? = null

        override fun byIds(ids: Collection<Long>) = emptyList<BillRecord>()

        override fun bySession(sessionId: Long) = emptyList<BillRecord>()

        override fun search(filter: BillSearchFilter) = emptyList<BillRecord>()

        override fun byTseTransactionNumber(transactionNumber: Long): BillRecord? = null

        override fun ownLinks(ids: Collection<Long>) = emptyList<BillOwnLinks>()

        override fun reversalsOf(ids: Collection<Long>) = emptyMap<Long, BillDto.BillLinkDto>()

        override fun rebookedByOf(ids: Collection<Long>) = emptyMap<Long, BillDto.BillLinkDto>()

        override fun numbersOf(ids: Collection<Long>) = emptyMap<Long, String>()

        override fun generatedBillNumber() = "RE-260501-1"

        override fun insert(bill: NewBill): Long = error("not used by the check")

        override fun unclosedSince(start: LocalDateTime?) = emptyList<BillRecord>()

        override fun hasUnclosedSince(start: LocalDateTime?) = false

        override fun byZBons(zBonIds: Collection<Long>) = emptyList<BillRecord>()

        override fun stampZBon(
            ids: Collection<Long>,
            zBonId: Long,
        ) = 0

        override fun setTotals(
            id: Long,
            discount: Decimal,
            promotion: Decimal,
            paid: Decimal,
            endTime: LocalDateTime,
        ) = false

        override fun recordSigning(
            id: Long,
            tseTransactionId: Long?,
            status: TseSigningStatus,
        ) = false

        override fun markReversed(
            id: Long,
            reason: String,
        ) = false

        override fun setRebooks(
            id: Long,
            originalId: Long,
        ) = false

        override fun strandedPendingSales(before: LocalDateTime) = emptyList<Long>()

        override fun hasPendingSigningOnTerminal(terminalId: Long) = false
    }
}
