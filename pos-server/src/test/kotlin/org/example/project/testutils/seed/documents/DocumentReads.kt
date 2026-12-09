package org.example.project.testutils.seed.documents

import org.example.project.features.bank.domain.models.BankAccountRecord
import org.example.project.features.bank.domain.repository.BankAccountRepository
import org.example.project.features.document.domain.models.BankStatementRecord
import org.example.project.features.document.domain.models.BankStatementTransactionRecord
import org.example.project.features.document.domain.models.DocumentRecord
import org.example.project.features.document.domain.models.InvoiceRecord
import org.example.project.features.document.domain.repository.BankStatementRecordRepository
import org.example.project.features.document.domain.repository.DocumentRecordRepository
import org.example.project.features.document.domain.repository.InvoiceRecordRepository
import org.example.project.testutils.seed.TestDbScope

// Assertion reads of documents, incoming invoices and bank statements on a TestDb scope (step 5 S4f), through the
// production repositories, each one read transaction: the twins of `LegacyDocumentFixtures.findById`,
// `.getInvoiceBySourceDocument`, `.getInvoiceMetadata`, `.getBankStatementBySourceDocument`, `.getTransactions` and
// the entity's `processingStatus`/`vatBreakdown`.

/** The document row, or null. */
fun TestDbScope.documentRecord(id: Long): DocumentRecord? = seed.read { seed.repository<DocumentRecordRepository>().findById(id) }

/** The first invoice read from document [documentId], or null. */
fun TestDbScope.invoiceOf(documentId: Long): InvoiceRecord? = seed.read { seed.repository<InvoiceRecordRepository>().firstBySourceDocument(documentId) }

/** How many VAT breakdown rows invoice [invoiceId] has. */
fun TestDbScope.vatBreakdownCount(invoiceId: Long): Int =
    seed.read {
        seed
            .repository<InvoiceRecordRepository>()
            .vatBreakdownFor(listOf(invoiceId))[invoiceId]
            .orEmpty()
            .size
    }

/** Whether document [documentId] carries a legacy `document_invoice_metadata` row. */
fun TestDbScope.hasLegacyInvoiceMetadata(documentId: Long): Boolean =
    sql.long("SELECT count(*) FROM document_invoice_metadata WHERE pdf_document_id = ?", documentId) > 0

/** `documents.processing_status` of [documentId], as stored. */
fun TestDbScope.processingStatus(documentId: Long): String? = sql.string("SELECT processing_status FROM documents WHERE id = ?", documentId)

/** The first bank statement read from document [documentId], or null. */
fun TestDbScope.statementOf(documentId: Long): BankStatementRecord? =
    seed.read { seed.repository<BankStatementRecordRepository>().firstBySourceDocument(documentId) }

/** The transactions of statement [statementId], in id order. */
fun TestDbScope.transactionsOf(statementId: Long): List<BankStatementTransactionRecord> =
    seed.read { seed.repository<BankStatementRecordRepository>().transactionsOf(statementId) }

/** The bank account with [iban], or null. */
fun TestDbScope.bankAccountByIban(iban: String): BankAccountRecord? = seed.read { seed.repository<BankAccountRepository>().findByIban(iban) }
