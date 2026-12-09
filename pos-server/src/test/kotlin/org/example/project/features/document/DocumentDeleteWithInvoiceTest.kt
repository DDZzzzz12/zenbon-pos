package org.example.project.features.document

import kotlinx.coroutines.runBlocking
import org.example.project.core.error.PosErrorCode
import org.example.project.features.document.domain.service.DocumentManagementService
import org.example.project.infrastructure.errors.PosException
import org.example.project.testutils.seed.documents.documentRow
import org.example.project.testutils.seed.documents.invoice
import org.example.project.testutils.seed.testDbApp
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.koin.core.context.GlobalContext
import java.math.BigDecimal
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * T9-19: deleting a Beleg used to leave the invoice read from it live — still counted in the
 * supplier's open total, the Rechnungen OFFEN bucket and the Zuordnung suggestions, now without its
 * evidence. An incoming invoice has no void state, so the deletion is refused while an invoice
 * references the document (`DELETE_HAS_REFERENCES`, the same answer a linked document gets), and the
 * document stays active.
 */
@Tag("testdb")
@DisplayName("Document delete is refused while an invoice references it (T9-19)")
class DocumentDeleteWithInvoiceTest {
    private fun documentService(): DocumentManagementService = GlobalContext.get().get()

    @Test
    fun `a document with an invoice cannot be deleted and stays active`() {
        var documentId = 0L
        testDbApp(
            setupData = { db ->
                val adminId = db.seed.admin().id
                documentId = db.seed.documentRow("rechnung-mit-beleg.pdf", adminId)
                db.seed.invoice(
                    sourceDocumentId = documentId,
                    invoiceNumber = "RE-T919-1",
                    currency = "EUR",
                    sellerName = "Lieferant GmbH",
                    taxInclusiveTotal = BigDecimal("119.00"),
                )
            },
        ) { _, db ->
            val error = assertFailsWith<PosException> { runBlocking { documentService().deleteDocument(documentId) } }
            assertEquals(PosErrorCode.DELETE_HAS_REFERENCES, error.code)

            assertTrue(
                db.sql.rows("SELECT is_active FROM documents WHERE id = ?", documentId).single()["is_active"] == true,
                "the refused delete must leave the Beleg active",
            )
            val dto = runBlocking { documentService().getDocumentById(documentId) }
            assertTrue(dto.invoiceId != null, "the DTO names the invoice so the client can disable the action")
        }
    }

    @Test
    fun `a document without an invoice reports no invoice id`() {
        var documentId = 0L
        testDbApp(
            setupData = { db -> documentId = db.seed.documentRow("nur-ein-scan.pdf", db.seed.admin().id) },
        ) { _, _ ->
            assertNull(runBlocking { documentService().getDocumentById(documentId) }.invoiceId)
        }
    }
}
