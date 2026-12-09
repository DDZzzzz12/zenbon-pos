package org.example.project.features.supplier

import kotlinx.datetime.LocalDateTime
import org.example.project.features.supplier.domain.repository.SupplierRepository
import org.example.project.testutils.seed.accounting.AccountingScopeTest
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The supplier money aggregates against the SQL they were first written as.
 *
 * `SupplierRepository.openTotalsFor`/`ytdSpendFor` started as two SQL `SUM`s. The expected values
 * here were those queries, restated in the test; since step 5 (S4i, TestDb) they are the answers those queries gave on
 * this fixture, recorded as literals, so a re-implementation (summing detail rows in
 * Kotlin) is proven equal on every residual pattern: `open_amount` positive / zero / negative /
 * NULL, falling back to `amount_due` and then the gross, each of those NULL, a paid booking, another
 * supplier's invoice, four-decimal values, and allocations on either side of the year boundary.
 *
 * Seeded with plain row writes (`AccountingTables`) and the production repository on TestDb.
 */
@Tag("testdb")
@DisplayName("Supplier open total / YTD spend parity with the SQL sums")
class SupplierOpenTotalParityTest : AccountingScopeTest() {
    private companion object {
        val SINCE = LocalDateTime(2026, 1, 1, 0, 0)
        val CREATED = LocalDateTime(2026, 2, 1, 9, 0)
    }

    private data class Seed(
        val supplierIds: List<Long>,
    )

    @Test
    fun `open totals equal the SQL residual sum on every NULL pattern`() {
        val seed = seed()
        val (a, b, _) = seed.supplierIds
        // The answer the first SQL (`SUM(COALESCE(open_amount, amount_due, gross))` over positive residuals of unpaid
        // invoices) gave on this fixture, recorded on H2 before the Exposed leg was dropped:
        // 100 + 40.5 + 3 × 33.3333 + 25 for A; 12.3456 + 7.0001 for B; D has nothing.
        val expected = mapOf(a to BigDecimal("265.4999"), b to BigDecimal("19.3457"))

        val actual = tx { repository<SupplierRepository>().openTotalsFor(seed.supplierIds) }

        assertSameSums(expected, actual)
        assertFixtureSums(seed, expected, "265.4999", "19.3457")
    }

    @Test
    fun `ytd spend equals the SQL allocation sum at the window edge`() {
        val seed = seed()
        val (a, b, _) = seed.supplierIds
        // The answer the first SQL (`SUM(amount)` of INVOICE allocations created at or after the window start) gave,
        // recorded on H2: on-the-edge 33.3333 + 33.3333 + the paid invoice's 70 for A; 0.0001 for B.
        val expected = mapOf(a to BigDecimal("136.6666"), b to BigDecimal("0.0001"))

        val actual = tx { repository<SupplierRepository>().ytdSpendFor(seed.supplierIds, SINCE) }

        assertSameSums(expected, actual)
        assertFixtureSums(seed, expected, "136.6666", "0.0001")
    }

    /** Pins the SQL side to hand-computed values, so a weakened fixture cannot pass vacuously. */
    private fun assertFixtureSums(
        seed: Seed,
        expected: Map<Long, BigDecimal>,
        supplierA: String,
        supplierB: String,
    ) {
        val (a, b, d) = seed.supplierIds
        assertEquals(setOf(a, b), expected.keys, "supplier D has no qualifying row and must be absent")
        assertEquals(0, BigDecimal(supplierA).compareTo(expected.getValue(a)), "supplier A: ${expected[a]}")
        assertEquals(0, BigDecimal(supplierB).compareTo(expected.getValue(b)), "supplier B: ${expected[b]}")
        assertTrue(d !in expected)
    }

    private fun assertSameSums(
        expected: Map<Long, BigDecimal>,
        actual: Map<Long, BigDecimal>,
    ) {
        assertEquals(expected.keys, actual.keys, "the same suppliers carry a sum")
        expected.forEach { (id, sum) ->
            val got = actual.getValue(id)
            assertEquals(0, sum.compareTo(got), "supplier $id: expected $sum, got $got")
        }
    }

    /**
     * Supplier A carries every residual pattern, B a few four-decimal ones, C (not queried) an invoice
     * that must not leak in, and D (queried) nothing at all, so it must be absent from both maps.
     */
    private fun seed(): Seed =
        tx {
            fun supplier(name: String): Long {
                val partner =
                    fx.partners.insert {
                        this.shopId = seededShopId
                        this.name = name
                        normalizedName = name.lowercase()
                    }
                return fx.suppliers.insert { this.partnerId = partner.id }.id
            }

            fun invoice(
                supplierId: Long,
                open: String?,
                due: String?,
                gross: String?,
            ): Long =
                fx.invoices
                    .insert {
                        this.supplierId = supplierId
                        openAmount = open?.let(::BigDecimal)
                        amountDue = due?.let(::BigDecimal)
                        taxInclusiveTotal = gross?.let(::BigDecimal)
                        createdAt = CREATED
                    }.id

            fun booking(
                invoiceId: Long,
                paidAt: LocalDateTime?,
            ) {
                fx.bookings.insert {
                    this.invoiceId = invoiceId
                    this.paidAt = paidAt
                }
            }

            fun allocate(
                invoiceId: Long,
                amount: String,
                at: LocalDateTime,
                targetKind: String = "INVOICE",
            ) {
                alloc.insert(
                    sourceKind = "BANK_TRANSACTION",
                    targetKind = targetKind,
                    invoiceId = invoiceId,
                    amount = BigDecimal(amount),
                    matchedBy = "MANUAL",
                    createdAt = at,
                )
            }

            val a = supplier("Alpha GmbH")
            val b = supplier("Beta KG")
            val c = supplier("Gamma AG")
            val d = supplier("Delta OHG")

            // open_amount decides whenever it is set — positive counts, zero and negative do not.
            val aOpen = invoice(a, open = "100.0000", due = "999.0000", gross = "999.0000")
            invoice(a, open = "0.0000", due = "50.0000", gross = "50.0000")
            invoice(a, open = "-10.0000", due = "20.0000", gross = "20.0000")
            // open_amount NULL: amount_due decides — positive, zero, negative.
            invoice(a, open = null, due = "40.5000", gross = "999.0000")
            invoice(a, open = null, due = "0.0000", gross = "99.0000")
            invoice(a, open = null, due = "-5.0000", gross = "99.0000")
            // both NULL: the gross decides — positive (three thirds), zero, NULL.
            val aThird = invoice(a, open = null, due = null, gross = "33.3333")
            invoice(a, open = null, due = null, gross = "33.3333")
            invoice(a, open = null, due = null, gross = "33.3333")
            invoice(a, open = null, due = null, gross = "0.0000")
            invoice(a, open = null, due = null, gross = null)
            // a booking: paid drops out, an unpaid booking row does not.
            val aPaid = invoice(a, open = null, due = null, gross = "70.0000")
            booking(aPaid, paidAt = LocalDateTime(2026, 2, 10, 12, 0))
            val aBookedUnpaid = invoice(a, open = "25.0000", due = null, gross = "25.0000")
            booking(aBookedUnpaid, paidAt = null)

            val bFirst = invoice(b, open = "12.3456", due = null, gross = "12.3456")
            invoice(b, open = null, due = "7.0001", gross = null)

            val cInvoice = invoice(c, open = "500.0000", due = null, gross = "500.0000")

            // Allocations: before, exactly on and after the window start; another target kind.
            allocate(aOpen, "33.3333", LocalDateTime(2025, 12, 31, 23, 59, 59))
            allocate(aOpen, "33.3333", SINCE)
            allocate(aThird, "33.3333", LocalDateTime(2026, 3, 15, 10, 30))
            allocate(aPaid, "70.0000", LocalDateTime(2026, 2, 10, 12, 0))
            allocate(aThird, "11.1111", LocalDateTime(2026, 4, 1, 8, 0), targetKind = "SALES_INVOICE")
            allocate(bFirst, "0.0001", LocalDateTime(2026, 5, 5, 5, 5))
            allocate(cInvoice, "500.0000", LocalDateTime(2026, 6, 1, 0, 0))

            Seed(supplierIds = listOf(a, b, d))
        }
}
