package org.example.project.features.document

import app.cash.sqldelight.db.SqlDriver
import kotlinx.datetime.LocalDateTime
import org.example.project.db.DatabaseEngine
import org.example.project.features.document.data.repository.InvoiceRecordRepositoryImpl
import org.example.project.features.document.data.service.InvoiceAggregateLoader
import org.example.project.features.document.data.service.InvoiceStornoResolver
import org.example.project.features.document.domain.repository.AllowanceChargeRow
import org.example.project.features.document.domain.repository.InvoiceLineRow
import org.example.project.features.document.domain.repository.VatBreakdownRow
import org.example.project.testutils.CountingSqlDriver
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.TestSeed
import org.example.project.testutils.seed.documents.createDocument
import org.example.project.testutils.seed.documents.invoice
import org.example.project.testutils.seed.documents.replaceAllowancesCharges
import org.example.project.testutils.seed.documents.replaceInvoiceLines
import org.example.project.testutils.seed.documents.replaceVatBreakdown
import org.example.project.testutils.seed.documents.upsertInvoiceBooking
import org.example.project.utils.formatter.currentTimeStamp
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * [InvoiceAggregateLoader.load] issues a fixed number of statements per batch, whatever its size: the lazy
 * referrers of the entity mapper it replaces cost four child queries and a Storno lookup per invoice.
 *
 * Every seeded invoice has the same shape (a line, a VAT row, an allowance and a booking, each on its own
 * document), and each batch holds one original whose correction lies **outside** the batch, so the two
 * partner reads (its record and its booking, for the Storno's time and reason) run on both sides and the
 * counts are directly comparable.
 *
 * Statements are counted by a [CountingSqlDriver] under the invoice repository, on TestDb (step 5 S4f). On H2 an
 * Exposed interceptor counted a second side as well; with the entity mapper gone and no Exposed on this path, every
 * statement the loader runs goes through the shared queries this driver sees.
 */
@Tag("testdb")
@DisplayName("InvoiceAggregateLoader — fixed query count per batch")
class InvoiceAggregateLoaderQueryCountTest {
    private lateinit var db: TestDbScope
    private lateinit var legacy: TestSeed
    private lateinit var bridged: CountingSqlDriver
    private lateinit var invoices: InvoiceRecordRepositoryImpl
    private lateinit var loader: InvoiceAggregateLoader
    private lateinit var adminId: UUID

    @BeforeEach
    fun setup() {
        db = TestDbScope.open()
        legacy = db.seed
        bridged = CountingSqlDriver(db.engine.driver)
        val counted =
            object : DatabaseEngine by db.engine {
                override val driver: SqlDriver = bridged
            }
        invoices = InvoiceRecordRepositoryImpl(counted, ::currentTimeStamp)
        loader = InvoiceAggregateLoader(invoices, InvoiceStornoResolver(invoices))
        adminId = db.seed.admin().id
    }

    @AfterEach
    fun teardown() {
        if (::db.isInitialized) db.close()
    }

    @Test
    fun `one invoice and forty invoices cost the same number of statements, on the shared queries`() {
        val ids = seed(count = 41)
        // Invoices 1 and 2 are cancelled; each batch below holds exactly one of them.
        val single = statementsFor(ids.take(1))
        val forty = statementsFor(ids.drop(1))

        assertTrue(single.bridged.any { "invoice_line" in it }, "the child reads are bridged:\n${single.bridged}")
        assertTrue(single.bridged.any { "invoice_booking" in it }, "the booking read is bridged:\n${single.bridged}")
        assertEquals(single.bridged.size, forty.bridged.size, "bridged statements for 1 invoice:\n${single.bridged}\nfor 40:\n${forty.bridged}")
    }

    @Test
    fun `the aggregate carries the children, the booking and the Storno the correction outside the batch names`() {
        val ids = seed(count = 1)
        val aggregate =
            db.seed.read {
                val record = invoices.findById(ids.single())!!
                loader.load(listOf(record)).getValue(record.id)
            }

        assertEquals(listOf("1"), aggregate.lines.map { it.lineId })
        assertEquals(1, aggregate.vatBreakdown.size)
        assertEquals(1, aggregate.allowancesCharges.size)
        assertEquals("70000", aggregate.booking?.accountNo)
        val storno = assertNotNull(aggregate.storno)
        assertEquals(ids.single(), storno.originalId)
        assertEquals("Doppelt erfasst", storno.reason)
    }

    /** The SQL [InvoiceAggregateLoader.load] ran for [ids]. */
    private data class Statements(
        val bridged: List<String>,
    )

    private fun statementsFor(ids: List<Long>): Statements =
        db.seed.read {
            val batch = invoices.findByIds(ids).values.toList()
            assertEquals(ids.size, batch.size)
            bridged.clear()
            val aggregates = loader.load(batch)
            assertEquals(ids.toSet(), aggregates.keys)
            assertEquals(1, aggregates.values.count { it.storno != null }, "exactly one Storno per batch")
            Statements(bridged = bridged.captured.toList())
        }

    /** [count] originals with every child; the first two are cancelled by a correction created after all of them. */
    private fun seed(count: Int): List<Long> {
        val originals =
            (1..count).map { n ->
                val document = document("rechnung-$n.pdf")
                val id = legacy.invoice(sourceDocumentId = document, invoiceNumber = "RE-$n").id
                legacy.replaceInvoiceLines(id, listOf(line()))
                legacy.replaceVatBreakdown(id, listOf(vatRow()))
                legacy.replaceAllowancesCharges(id, listOf(allowance()))
                legacy.upsertInvoiceBooking(id, accountNo = "70000", bookingText = "Ware")
                Triple(id, document, "RE-$n")
            }
        originals.take(2).forEach { (_, document, number) ->
            val correction =
                legacy
                    .invoice(
                        sourceDocumentId = document,
                        extractionSource = "STORNO",
                        invoiceTypeCode = "381",
                        precedingInvoiceReference = number,
                    ).id
            legacy.upsertInvoiceBooking(correction, bookingText = "Doppelt erfasst")
        }
        return originals.map { it.first }
    }

    private fun document(filename: String): Long =
        legacy
            .createDocument(
                filename = filename,
                fileType = "INVOICE",
                filePath = "documents/$filename",
                fileSize = 1_024L,
                uploadedAt = AT,
                uploadedBy = adminId,
                contentHash = "hash-$filename",
            ).id

    private fun line() =
        InvoiceLineRow(
            lineId = "1",
            itemName = "Mehl",
            quantity = BigDecimal("2"),
            unitCode = "KGM",
            netUnitPrice = BigDecimal("1.5000"),
            lineNetAmount = BigDecimal("3.00"),
            vatCategoryCode = "S",
            vatRate = BigDecimal("7.00"),
        )

    private fun vatRow() =
        VatBreakdownRow(
            vatCategoryCode = "S",
            vatRate = BigDecimal("7.00"),
            taxableAmount = BigDecimal("3.00"),
            vatAmount = BigDecimal("0.21"),
        )

    private fun allowance() =
        AllowanceChargeRow(
            isCharge = false,
            amount = BigDecimal("0.50"),
            vatCategoryCode = "S",
            vatRate = BigDecimal("7.00"),
        )

    private companion object {
        val AT = LocalDateTime(2026, 3, 1, 10, 0)
    }
}
