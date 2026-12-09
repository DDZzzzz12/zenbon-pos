package org.example.project.features.document

import org.example.project.features.document.domain.repository.InvoiceRecordRepository
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.documents.invoice
import org.example.project.utils.formatter.currentTimeStamp
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Pins `invoice.reviewed_at` — the human-confirmation stamp that drives the Rechnungen buckets.
 *
 * Each step is its **own transaction**, so every read sees what the column actually stored.
 */
@Tag("testdb")
class InvoiceReviewedAtTest {
    @Test
    fun `a new invoice is unreviewed`() {
        TestDbScope.open().use { db ->
            val invoices = db.seed.repository<InvoiceRecordRepository>()
            val id = db.seed.invoice(sellerName = "Metro AG").id
            db.seed.read { assertNull(invoices.findById(id)!!.reviewedAt) }
        }
    }

    @Test
    fun `a stamp survives the round trip`() {
        TestDbScope.open().use { db ->
            val invoices = db.seed.repository<InvoiceRecordRepository>()
            val id = db.seed.invoice(sellerName = "Metro AG").id
            assertTrue(db.seed.write { invoices.markReviewed(id, currentTimeStamp()) })
            db.seed.read { assertNotNull(invoices.findById(id)!!.reviewedAt) }
        }
    }
}
