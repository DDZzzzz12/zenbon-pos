package org.example.project.features.voucher

import org.example.project.db.DatabaseEngine
import org.example.project.db.DbErrorKind
import org.example.project.db.EcrTestEngines
import org.example.project.db.Isolation
import org.example.project.features.voucher.domain.models.VoucherDebit
import org.example.project.money.Decimal
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/**
 * Runs [VoucherLedgerContract] on PostgreSQL (a fresh embedded database per test with the `:ecr-pgcheck`
 * schema), plus the REPEATABLE_READ race only PostgreSQL can run: the bill transactions redeem under it.
 */
class VoucherLedgerPostgresTest : VoucherLedgerContract() {
    override fun newEngine(): DatabaseEngine = EcrTestEngines.postgres()

    /**
     * B's snapshot predates A's commit, so B's compare-and-set cannot simply miss and re-read (the re-read
     * would see the same snapshot): PostgreSQL raises a serialization failure on B's `UPDATE`, which the
     * ledger lets through for the bill's retry to run again on a fresh snapshot.
     */
    @Test
    fun `under REPEATABLE_READ the loser fails and nothing is lost`() {
        val id = voucher("50.00")

        val (a, b) = race(id, Decimal.parse("30.00"), isolationOfB = Isolation.REPEATABLE_READ)

        assertIs<VoucherDebit.Debited>(a.getOrThrow())
        val failure = b.exceptionOrNull() ?: error("B must fail, got ${b.getOrNull()}")
        assertEquals(DbErrorKind.SERIALIZATION_FAILURE, engine.errors.kindOf(failure), "a serialization failure, got $failure")
        assertEquals("20.00", remaining(id))
        assertEquals(1, redemptions(id))
    }
}
