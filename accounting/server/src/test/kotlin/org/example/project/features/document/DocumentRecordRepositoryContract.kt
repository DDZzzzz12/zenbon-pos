package org.example.project.features.document

import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDateTime
import org.example.project.accounting.db.AccountingDatabases
import org.example.project.core.domain.enums.document.ProcessingStatus
import org.example.project.db.DatabaseEngine
import org.example.project.db.adapters.LocalDateTimeTextAdapter
import org.example.project.features.document.data.repository.DOCUMENT_LINK_PAIR_KEY
import org.example.project.features.document.data.repository.DocumentRecordRepositoryImpl
import org.example.project.features.document.domain.models.BankStatementMetadataValues
import org.example.project.features.document.domain.models.DocumentLinkRecord
import org.example.project.features.document.domain.models.DocumentStorageStatistics
import org.example.project.features.document.domain.models.NewDocument
import org.example.project.features.document.domain.models.NewDocumentLink
import org.example.project.features.document.domain.repository.DocumentRecordRepository
import org.example.project.features.supplier.AccountingTestRows
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Behaviour [DocumentRecordRepositoryImpl] must show on every engine. Subclasses supply a fresh, empty
 * database with the accounting schema per test through [newEngine]. Every call runs inside the engine's own
 * write transaction, as the services run it; `updated_at` comes from the mutable [now].
 */
abstract class DocumentRecordRepositoryContract {
    abstract fun newEngine(): DatabaseEngine

    /** Cleanup that must run once the engine is closed (deleting a database file). */
    protected open fun afterEngineClosed() = Unit

    protected lateinit var engine: DatabaseEngine
    private lateinit var repository: DocumentRecordRepository
    private var now = LocalDateTime.parse("2026-07-01T08:00:00")

    @BeforeEach
    fun setUpContract() {
        engine = newEngine()
        repository = DocumentRecordRepositoryImpl(engine) { now }
    }

    @AfterEach
    fun closeEngine() {
        engine.close()
        afterEngineClosed()
    }

    private fun <T> write(block: () -> T): T = runBlocking { engine.transactor.run(write = true, block = block) }

    private fun at(text: String) = LocalDateTime.parse(text)

    private fun uploader(): UUID = UUID.randomUUID().also { write { AccountingTestRows.employee(engine, it) } }

    private fun document(
        fileType: String = "INVOICE",
        isActive: Boolean = true,
        contentHash: String? = null,
        fileSize: Long = 1024,
    ): Long = write { AccountingTestRows.document(engine, fileType = fileType, isActive = isActive, contentHash = contentHash, fileSize = fileSize) }

    private fun link(
        documentId: Long,
        statementId: Long,
    ): DocumentLinkRecord = write { repository.createLink(NewDocumentLink(documentId, statementId, UUID.randomUUID(), at("2026-03-05T12:00:00"))) }

    @Test
    fun `create stores every field and returns the stored row`() {
        val by = uploader()

        val created =
            write {
                repository.create(
                    NewDocument(
                        filename = "rechnung.png",
                        fileType = "INVOICE",
                        filePath = "/documents/RECHNUNG/2026-03/rechnung.png",
                        fileSize = 2048,
                        uploadedAt = at("2026-03-02T09:15:30.123456"),
                        uploadedBy = by,
                        contentHash = "abc123",
                        metadataJson = """{"k":1}""",
                        ocrText = "Rechnung Nr. 7",
                        mediaType = "image/png",
                    ),
                )
            }

        assertEquals("rechnung.png", created.filename)
        assertEquals("INVOICE", created.fileType)
        assertEquals("/documents/RECHNUNG/2026-03/rechnung.png", created.filePath)
        assertEquals(2048, created.fileSize)
        assertEquals(at("2026-03-02T09:15:30.123456"), created.uploadedAt)
        assertEquals(by, created.uploadedBy)
        assertEquals("abc123", created.contentHash)
        assertEquals("""{"k":1}""", created.metadataJson)
        assertEquals("Rechnung Nr. 7", created.ocrText)
        assertEquals("image/png", created.mediaType)
        assertTrue(created.isActive)
        assertEquals("NONE", created.processingStatus)
        assertEquals(0, created.processingRetryCount)
        assertNull(created.processingError)
        assertNull(created.processingStartedAt)
        assertNull(created.updatedAt)
        assertEquals(created, write { repository.findById(created.id) })
        assertTrue(write { repository.exists(created.id) })
        assertFalse(write { repository.exists(created.id + 1) })
        assertNull(write { repository.findById(created.id + 1) })
    }

    @Test
    fun `create refuses an unknown uploader with IllegalArgumentException`() {
        val stranger = UUID.randomUUID()

        val error =
            assertFailsWith<IllegalArgumentException> {
                write { repository.create(NewDocument("a.pdf", "INVOICE", "/documents/a.pdf", 1, at("2026-03-02T09:00:00"), stranger, "h")) }
            }

        assertEquals("Employee not found: $stranger", error.message)
        assertEquals(0, write { repository.storageStatistics() }.totalDocuments)
    }

    @Test
    fun `findByIds chunks past 500 ids`() {
        val by = uploader()
        val ids = write { (1..501).map { AccountingTestRows.document(engine, filename = "d$it.pdf", uploadedBy = by) } }

        val found = write { repository.findByIds(ids + ids.first() + (ids.max() + 1000)) }

        assertEquals(ids.toSet(), found.keys)
        assertEquals("d501.pdf", found.getValue(ids.last()).filename)
        assertTrue(write { repository.findByIds(emptyList()) }.isEmpty())
    }

    @Test
    fun `existsActiveWithContentHash ignores inactive rows`() {
        document(isActive = false, contentHash = "same")

        assertFalse(write { repository.existsActiveWithContentHash("same") }, "an inactive row is not a duplicate")
        assertFalse(write { repository.existsActiveWithContentHash("other") })

        document(contentHash = "same")
        document(contentHash = "same")

        assertTrue(write { repository.existsActiveWithContentHash("same") }, "two active rows: the hash is not unique")
    }

    @Test
    fun `setActive, updateMetadataJson and updateProcessingStatus stamp updated_at and report a missing row as false`() {
        val id = document()

        now = at("2026-07-02T10:00:00")
        assertTrue(write { repository.setActive(id, false) })
        val deactivated = assertNotNull(write { repository.findById(id) })
        assertFalse(deactivated.isActive)
        assertEquals(now, deactivated.updatedAt)

        now = at("2026-07-03T10:00:00")
        assertTrue(write { repository.setActive(id, true) })
        val reactivated = assertNotNull(write { repository.findById(id) })
        assertTrue(reactivated.isActive)
        assertEquals(now, reactivated.updatedAt)

        now = at("2026-07-04T10:00:00")
        assertTrue(write { repository.updateMetadataJson(id, """{"tag":"x"}""") })
        val described = assertNotNull(write { repository.findById(id) })
        assertEquals("""{"tag":"x"}""", described.metadataJson)
        assertEquals(now, described.updatedAt)

        now = at("2026-07-05T10:00:00.250000")
        assertTrue(write { repository.updateProcessingStatus(id, ProcessingStatus.REVIEWED) })
        val reviewed = assertNotNull(write { repository.findById(id) })
        assertEquals("REVIEWED", reviewed.processingStatus)
        assertEquals(now, reviewed.updatedAt)

        val missing = id + 1000
        assertFalse(write { repository.setActive(missing, false) })
        assertFalse(write { repository.updateMetadataJson(missing, "{}") })
        assertFalse(write { repository.updateProcessingStatus(missing, ProcessingStatus.REVIEWED) })
    }

    @Test
    fun `processing status is stored as the constant name`() {
        val id = document()

        ProcessingStatus.entries.forEach { status ->
            write { repository.updateProcessingStatus(id, status) }

            val stored = assertNotNull(write { repository.findById(id) }).processingStatus
            assertEquals(status.name, stored)
            assertEquals(status, ProcessingStatus.valueOf(stored))
            assertEquals(status.name, rawProcessingStatus(id), "the column holds the constant name")
        }
    }

    @Test
    fun `storage statistics count active documents per type and sum their sizes`() {
        assertEquals(DocumentStorageStatistics(0, 0, 0, 0, 0, 0), write { repository.storageStatistics() }, "no rows")

        document("INVOICE", fileSize = 100)
        document("INVOICE", isActive = false, fileSize = 5000)
        document("BANK_STATEMENT", fileSize = 20)
        document("CONTRACTS", fileSize = 30)
        document("OUTGOING_INVOICE", fileSize = 40)
        document("MEIN_TYP", fileSize = 10)
        document("EIGENBELEG", fileSize = 5)
        document("ZBON_REPORT", fileSize = 7)

        assertEquals(
            DocumentStorageStatistics(
                totalDocuments = 7,
                invoiceCount = 1,
                bankStatementCount = 1,
                contractsCount = 1,
                customCount = 2,
                totalStorageBytes = 212,
            ),
            write { repository.storageStatistics() },
            "OUTGOING_INVOICE is custom; the inactive invoice counts nowhere",
        )
    }

    @Test
    fun `createLink refuses a missing document, a non-statement and a duplicate`() {
        val invoice = document("INVOICE")
        val other = document("INVOICE")
        val statement = document("BANK_STATEMENT")
        val missing = statement + 1000
        val by = UUID.randomUUID()

        fun newLink(
            documentId: Long,
            statementId: Long,
        ) = NewDocumentLink(documentId, statementId, by, at("2026-03-05T12:00:00.5"), "Abgleich")

        val noDocument = assertFailsWith<NoSuchElementException> { write { repository.createLink(newLink(missing, other)) } }
        assertEquals("Document not found: $missing", noDocument.message, "the document end is checked first")
        val noStatement = assertFailsWith<NoSuchElementException> { write { repository.createLink(newLink(invoice, missing)) } }
        assertEquals("Document not found: $missing", noStatement.message)
        val notAStatement = assertFailsWith<IllegalArgumentException> { write { repository.createLink(newLink(invoice, other)) } }
        assertEquals("Document must be of type BANK_STATEMENT", notAStatement.message)

        val created = write { repository.createLink(newLink(invoice, statement)) }
        assertEquals(invoice, created.documentId)
        assertEquals(statement, created.bankStatementDocumentId)
        assertEquals(by.toString(), created.linkedBy)
        assertEquals(at("2026-03-05T12:00:00.5"), created.linkedAt)
        assertEquals("Abgleich", created.notes)

        val duplicate = assertFailsWith<IllegalStateException> { write { repository.createLink(newLink(invoice, statement)) } }
        assertEquals("Link already exists between these documents", duplicate.message)
        assertEquals(listOf(created), write { repository.linksOf(invoice) })
    }

    @Test
    fun `the unique key refuses a raced duplicate link`() {
        val invoice = document("INVOICE")
        val statement = document("BANK_STATEMENT")
        link(invoice, statement)
        val queries = AccountingDatabases.create(engine.driver).documentLinkQueries

        val error =
            runCatching {
                write { queries.insertLink(invoice, statement, UUID.randomUUID().toString(), at("2026-03-06T12:00:00"), null) }
            }.exceptionOrNull()

        assertNotNull(error, "the second insert is refused")
        assertTrue(engine.errors.violates(error, DOCUMENT_LINK_PAIR_KEY), "by the (document_id, bank_statement_document_id) key: $error")
        assertEquals(1, write { repository.linksOf(invoice) }.size)
    }

    @Test
    fun `linksOf and linksTouching list as-document then as-statement, each by id, and a self-link twice`() {
        val invoice = document("INVOICE")
        val first = document("BANK_STATEMENT")
        val second = document("BANK_STATEMENT")
        val lonely = document("INVOICE")
        val toSecond = link(invoice, second)
        val toFirst = link(invoice, first)
        val self = link(first, first)
        val secondToFirst = link(second, first)

        assertEquals(listOf(toSecond, toFirst), write { repository.linksOf(invoice) })
        assertEquals(listOf(self, toFirst, self, secondToFirst), write { repository.linksOf(first) })
        assertEquals(listOf(secondToFirst, toSecond), write { repository.linksOf(second) })
        assertEquals(emptyList(), write { repository.linksOf(lonely) })

        val touching = write { repository.linksTouching(listOf(invoice, first, second, lonely)) }
        assertEquals(setOf(invoice, first, second), touching.keys, "a document without links is absent")
        assertEquals(write { repository.linksOf(invoice) }, touching.getValue(invoice))
        assertEquals(write { repository.linksOf(first) }, touching.getValue(first))
        assertEquals(write { repository.linksOf(second) }, touching.getValue(second))
    }

    @Test
    fun `deleteLink reports a missing link as false`() {
        val invoice = document("INVOICE")
        val statement = document("BANK_STATEMENT")
        val created = link(invoice, statement)

        assertTrue(write { repository.deleteLink(created.id) })
        assertFalse(write { repository.deleteLink(created.id) }, "already deleted")
        assertFalse(write { repository.deleteLink(created.id + 1000) })
        assertEquals(emptyList(), write { repository.linksOf(invoice) })
    }

    @Test
    fun `legacy invoice metadata reads every column at its scale`() {
        val id = document("INVOICE")
        val bare = document("INVOICE")
        val none = document("INVOICE")
        write { insertFullLegacyInvoice(id) }
        write { AccountingTestRows.legacyInvoiceMetadata(engine, bare, invoiceDate = null, gross = null, vendor = null) }

        val found = write { repository.legacyInvoiceMetadataFor(listOf(id, bare, none)) }

        assertEquals(setOf(id, bare), found.keys, "a document without a legacy row is absent")
        val row = found.getValue(id)
        assertEquals(id, row.documentId)
        assertEquals("Lieferant GmbH", row.vendorName)
        assertEquals("RE-1", row.invoiceNumber)
        assertEquals(at("2026-02-01T00:00:00"), row.invoiceDate)
        assertEquals(at("2026-02-15T00:00:00"), row.dueDate)
        assertEquals(BigDecimal("100.50"), row.netAmount)
        assertEquals(BigDecimal("119.60"), row.grossAmount)
        assertEquals(BigDecimal("19.10"), row.taxAmount)
        assertEquals(BigDecimal("19.00"), row.taxRate)
        assertEquals("CHF", row.currency)
        assertEquals("DE02120300000000202051", row.iban)
        assertEquals("REF-9", row.paymentReference)
        assertEquals("Berlin", row.supplierCity)
        assertEquals("DE123", row.vatId)
        assertEquals("4400", row.accountNo)
        assertEquals("70001", row.bpAccountNo)
        assertEquals(at("2026-01-31T00:00:00"), row.deliveryDate)
        assertEquals("Ware", row.bookingText)
        assertEquals("[1]", row.taxLineItemsJson)
        assertEquals("[2]", row.lineItemsJson)
        assertEquals("[3]", row.paymentDetailsJson)
        assertEquals("[4]", row.discountTermsJson)
        assertEquals("Rechnung", row.invoiceType)
        assertEquals("RE-0", row.draweeNo)
        assertEquals("ORD-1", row.orderId)
        assertEquals("Hauptstr. 1", row.supplierStreet)
        assertEquals("10115", row.supplierZip)
        assertEquals("DE", row.supplierCountry)
        assertEquals("030 1", row.supplierPhone)
        assertEquals("a@b.de", row.supplierEmail)
        assertEquals("AT", row.shipToCountry)
        assertEquals("FR", row.shipFromCountry)
        assertEquals("14 Tage", row.paymentConditionsText)
        assertEquals(at("2026-02-10T08:30:00.000001"), row.paidAt)
        assertTrue(row.paymentDunningBlock)
        assertEquals("K1", row.costCategoryId)
        assertEquals("K2", row.costCategoryId2)
        assertEquals(BigDecimal("5.00"), row.costAmount)
        assertEquals(BigDecimal("1.234500"), row.exchangeRate, "exchange_rate is scale 6")
        assertEquals(BigDecimal("7.70"), row.euTaxRate)
        assertEquals("9", row.buCode)
        assertEquals("R", row.typeOfReceivable)
        assertEquals(at("2026-01-01T00:00:00"), row.deliveryDateStart)
        assertEquals(at("2026-01-31T23:59:59"), row.deliveryDateEnd)
        assertEquals("""{"x":1}""", row.additionalInfoJson)

        val empty = found.getValue(bare)
        assertEquals("EUR", empty.currency, "the column default")
        assertFalse(empty.paymentDunningBlock, "the column default")
        assertNull(empty.grossAmount)
        assertNull(empty.exchangeRate)
    }

    @Test
    fun `createBankStatementMetadata refuses a second row`() {
        val id = document("BANK_STATEMENT")
        val values =
            BankStatementMetadataValues(
                bankName = "Sparkasse",
                bic = "BYLADEM1001",
                iban = "DE02120300000000202051",
                accountNumber = "202051",
                statementNumber = "7",
                statementDate = at("2026-03-31T00:00:00"),
                periodStart = at("2026-03-01T00:00:00"),
                periodEnd = at("2026-03-31T00:00:00"),
                openingBalance = BigDecimal("10.5"),
                closingBalance = BigDecimal("20.25"),
                transactionsJson = "[]",
            )

        val created = write { repository.createBankStatementMetadata(id, values) }

        assertEquals(id, created.documentId)
        assertEquals("Sparkasse", created.bankName)
        assertEquals("BYLADEM1001", created.bic)
        assertEquals("DE02120300000000202051", created.iban)
        assertEquals("202051", created.accountNumber)
        assertEquals("7", created.statementNumber)
        assertEquals(at("2026-03-31T00:00:00"), created.statementDate)
        assertEquals(at("2026-03-01T00:00:00"), created.periodStart)
        assertEquals(at("2026-03-31T00:00:00"), created.periodEnd)
        assertEquals(BigDecimal("10.50"), created.openingBalance)
        assertEquals(BigDecimal("20.25"), created.closingBalance)
        assertEquals("EUR", created.currency, "no currency given: the default")
        assertEquals("[]", created.transactionsJson)
        assertEquals(mapOf(id to created), write { repository.legacyBankStatementMetadataFor(listOf(id, id + 1000)) })

        val second = assertFailsWith<IllegalStateException> { write { repository.createBankStatementMetadata(id, values) } }
        assertEquals("Bank statement metadata already exists for document: $id", second.message)
        val missing = assertFailsWith<NoSuchElementException> { write { repository.createBankStatementMetadata(id + 1000, values) } }
        assertEquals("Document not found: ${id + 1000}", missing.message)
    }

    @Test
    fun `saveBankStatementMetadata upserts, keeps the currency, overwrites transactions_json, stamps the document and rounds balances half up to scale 2`() {
        val existing = document("BANK_STATEMENT")
        val fresh = document("BANK_STATEMENT")
        write {
            repository.createBankStatementMetadata(
                existing,
                BankStatementMetadataValues(bankName = "Alt", statementNumber = "1", currency = "USD", transactionsJson = "[1,2]"),
            )
        }
        val update =
            BankStatementMetadataValues(
                bankName = "Neu",
                statementDate = at("2026-04-30T00:00:00"),
                openingBalance = BigDecimal("-2.345"),
                closingBalance = BigDecimal("100.005"),
            )

        now = at("2026-07-09T11:00:00")
        write { repository.saveBankStatementMetadata(existing, update) }
        write { repository.saveBankStatementMetadata(fresh, update.copy(closingBalance = BigDecimal("100.004"))) }

        val rows = write { repository.legacyBankStatementMetadataFor(listOf(existing, fresh)) }
        val updated = rows.getValue(existing)
        assertEquals("Neu", updated.bankName)
        assertNull(updated.statementNumber, "every field is written as given")
        assertEquals(at("2026-04-30T00:00:00"), updated.statementDate)
        assertEquals("USD", updated.currency, "a null currency keeps the stored one")
        assertNull(updated.transactionsJson, "transactions_json is overwritten with the null given")
        assertEquals(BigDecimal("100.01"), updated.closingBalance)
        assertEquals(BigDecimal("-2.35"), updated.openingBalance)
        assertEquals(now, assertNotNull(write { repository.findById(existing) }).updatedAt)

        val created = rows.getValue(fresh)
        assertEquals("Neu", created.bankName)
        assertEquals("EUR", created.currency, "a created row takes the default")
        assertEquals(BigDecimal("100.00"), created.closingBalance)
        assertEquals(now, assertNotNull(write { repository.findById(fresh) }).updatedAt)

        write { repository.saveBankStatementMetadata(fresh, update.copy(currency = "GBP")) }
        assertEquals("GBP", write { repository.legacyBankStatementMetadataFor(listOf(fresh)) }.getValue(fresh).currency)
        assertEquals(created.id, write { repository.legacyBankStatementMetadataFor(listOf(fresh)) }.getValue(fresh).id, "updated in place")
    }

    @Test
    fun `saveBankStatementMetadata of an unknown document throws NoSuchElementException`() {
        val missing = document("BANK_STATEMENT") + 1000

        val error =
            assertFailsWith<NoSuchElementException> {
                write { repository.saveBankStatementMetadata(missing, BankStatementMetadataValues(bankName = "X")) }
            }

        assertEquals("Document not found: $missing", error.message)
        assertTrue(write { repository.legacyBankStatementMetadataFor(listOf(missing)) }.isEmpty())
    }

    private fun rawProcessingStatus(id: Long): String? =
        write {
            engine.driver
                .executeQuery(
                    null,
                    "SELECT processing_status FROM documents WHERE id = $id",
                    { cursor ->
                        app.cash.sqldelight.db.QueryResult
                            .Value(if (cursor.next().value) cursor.getString(0) else null)
                    },
                    0,
                ).value
        }

    /** A frozen legacy row with every column set; decimals deliberately below the column scale. */
    private fun insertFullLegacyInvoice(documentId: Long) {
        fun ts(text: String) = "'${LocalDateTimeTextAdapter.encode(at(text))}'"
        engine.driver.execute(
            null,
            "INSERT INTO document_invoice_metadata (pdf_document_id, vendor_name, invoice_number, invoice_date, due_date, " +
                "net_amount, gross_amount, tax_amount, tax_rate, currency, iban, payment_reference, supplier_city, vat_id, " +
                "account_no, bp_account_no, delivery_date, booking_text, tax_line_items_json, line_items_json, " +
                "payment_details_json, discount_terms_json, invoice_type, drawee_no, order_id, supplier_street, supplier_zip, " +
                "supplier_country, supplier_phone, supplier_email, ship_to_country, ship_from_country, " +
                "payment_conditions_text, paid_at, payment_dunning_block, cost_category_id, cost_category_id2, cost_amount, " +
                "exchange_rate, eu_tax_rate, bu_code, type_of_receivable, delivery_date_start, delivery_date_end, " +
                "additional_info_json) VALUES (" +
                "$documentId, 'Lieferant GmbH', 'RE-1', ${ts("2026-02-01T00:00:00")}, ${ts("2026-02-15T00:00:00")}, " +
                "'100.5', '119.6', '19.1', '19', 'CHF', 'DE02120300000000202051', 'REF-9', 'Berlin', 'DE123', " +
                "'4400', '70001', ${ts("2026-01-31T00:00:00")}, 'Ware', '[1]', '[2]', " +
                "'[3]', '[4]', 'Rechnung', 'RE-0', 'ORD-1', 'Hauptstr. 1', '10115', " +
                "'DE', '030 1', 'a@b.de', 'AT', 'FR', " +
                "'14 Tage', ${ts("2026-02-10T08:30:00.000001")}, TRUE, 'K1', 'K2', '5', " +
                "'1.2345', '7.7', '9', 'R', ${ts("2026-01-01T00:00:00")}, ${ts("2026-01-31T23:59:59")}, " +
                "'{\"x\":1}')",
            0,
        )
    }
}
