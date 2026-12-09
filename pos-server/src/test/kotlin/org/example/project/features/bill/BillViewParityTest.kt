package org.example.project.features.bill

import org.example.project.features.bill.data.service.BillNumberTracker
import org.example.project.features.bill.mapper.BillViews
import org.example.project.testutils.seed.sales.SeededBillPayloadScenarios
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * One bill view, loaded alone or with the others: for every bill of [BillReadFixture] (a sale with promotions, a
 * signed and invoiced voucher sale, a Storno with re-open and the partial re-bill after it, a rebook's Storno and
 * Neubuchung, a training sale and a receivable clearing), what [BillViews] builds from the records for that bill alone
 * equals what it builds loading them all in one call, field by field, scales and child order included.
 *
 * On TestDb (step 5 S4e): the entity leg (`Bill.toBillView()`, which the views were compared with on H2) is gone with
 * the entities; the views' JSON is pinned literally by [BillReadParityTest], which was captured on the entity path.
 */
@Tag("testdb")
@DisplayName("A bill's view is the same loaded alone and in a batch")
class BillViewParityTest {
    private val scenarios = SeededBillPayloadScenarios()
    private val fixture = BillReadFixture(scenarios)

    @AfterEach
    fun reset() {
        BillNumberTracker.clearAll()
    }

    @Test
    fun `every seeded bill has the same view alone and in a batch`() =
        scenarios.app { client, db ->
            try {
                val ids = fixture.seed(client, db).ids
                val views = db.seed.repository<BillViews>()
                db.seed.read {
                    val batch = views.load(ids.values)
                    for ((name, id) in ids) {
                        assertEquals(views.load(listOf(id)).getValue(id), batch.getValue(id), "$name, loaded with the others")
                    }
                    assertTrue(batch.values.any { it.lines.isNotEmpty() && it.deletedBillId != null }, "a Storno shows its original's lines")
                    assertTrue(batch.values.any { it.redeems.isNotEmpty() }, "a redemption is covered")
                    assertTrue(batch.values.any { it.promotions.size > 1 && it.vatRows.size > 1 }, "several promotions and VAT rows are covered")
                    assertTrue(batch.values.any { it.refunds.isNotEmpty() }, "refunded payments are covered")
                    assertTrue(batch.values.any { it.firstOrderTseTransactionId != null }, "a first order is covered")
                }
            } finally {
                scenarios.resetCurrency()
            }
        }
}
