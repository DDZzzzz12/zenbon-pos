package org.example.project.features.salesinvoice

import kotlinx.datetime.LocalDateTime
import org.example.project.accounting.db.AccountingDatabase
import org.example.project.db.DatabaseEngine
import org.example.project.db.sqlite.SqliteDrivers
import org.example.project.db.sqlite.SqliteEngine
import org.example.project.db.testing.SqliteTestFile
import org.example.project.features.salesinvoice.domain.service.InvoiceBuyer
import org.example.project.features.salesinvoice.domain.service.InvoiceSeller
import org.example.project.features.salesinvoice.domain.service.SalesInvoicePdfData
import org.example.project.features.salesinvoice.domain.service.SalesInvoicePdfLine
import org.example.project.features.salesinvoice.domain.service.SalesInvoicePdfVatRow
import org.example.project.pdf.generator.renderSalesInvoicePdf
import org.example.project.pdf.generator.renderSalesInvoiceZugferdPdf
import org.junit.jupiter.api.Test
import java.math.BigDecimal

/**
 * Runs [SalesInvoiceArchiverContract] on SQLite: a fresh file database per test, opened as the server opens it. Also
 * logs how long the single SQLite writer is held when an issue renders and archives inside its write transaction
 * (Decision 7's recorded cost): logged, not asserted.
 */
class SalesInvoiceArchiverSqliteTest : SalesInvoiceArchiverContract() {
    private lateinit var file: SqliteTestFile

    override fun newEngine(): DatabaseEngine {
        file = SqliteTestFile()
        val engine = SqliteEngine(SqliteDrivers.openFile(file.path))
        AccountingDatabase.Schema.create(engine.driver)
        return engine
    }

    override fun afterEngineClosed() = file.close()

    @Test
    fun `record the SQLite writer hold time of a plain and a ZUGFeRD render plus archive`() {
        // Warm-up: the first render loads fonts and classes.
        write { archive(renderSalesInvoicePdf(pdfData())) }
        write { archive(renderSalesInvoiceZugferdPdf(pdfData(), "<x/>".toByteArray())) }

        val plain = timed { write { archive(renderSalesInvoicePdf(pdfData())) } }
        val zugferd = timed { write { archive(renderSalesInvoiceZugferdPdf(pdfData(), "<x/>".toByteArray())) } }
        println("SalesInvoiceArchiverSqliteTest: SQLite writer held for render+archive: plain=${plain}ms zugferd=${zugferd}ms")
    }

    private fun timed(block: () -> Unit): Long {
        val start = System.nanoTime()
        block()
        return (System.nanoTime() - start) / 1_000_000
    }

    private fun pdfData() =
        SalesInvoicePdfData(
            invoiceNumber = "RE-2026-00042",
            issueDate = LocalDateTime(2026, 8, 19, 10, 0),
            serviceDate = LocalDateTime(2026, 8, 18, 20, 30),
            invoiceTypeCode = "380",
            precedingInvoiceNumber = null,
            buyer = InvoiceBuyer(name = "Musterfirma GmbH", street = "Industriestr. 5", zip = "10117", city = "Berlin", country = "DE"),
            seller =
                InvoiceSeller(
                    name = "Bella Vista GmbH",
                    vatId = "DE123456789",
                    taxNumber = null,
                    street = "Hauptstr. 12",
                    zip = "10115",
                    city = "Berlin",
                    country = "DE",
                ),
            lines = listOf(SalesInvoicePdfLine(1, "Raummiete", BigDecimal.ONE, BigDecimal("100.0000"), BigDecimal("119.0000"), BigDecimal("19.00"))),
            vatRows = listOf(SalesInvoicePdfVatRow(BigDecimal("19.00"), BigDecimal("100.0000"), BigDecimal("19.0000"))),
            netTotal = BigDecimal("100.0000"),
            vatTotal = BigDecimal("19.0000"),
            grossTotal = BigDecimal("119.0000"),
            prepaidAmount = BigDecimal.ZERO,
            amountDue = BigDecimal("119.0000"),
            paymentNote = null,
            paymentReference = "RE-2026-00042",
            dueDate = null,
            paymentTermsText = null,
            expectsTse = false,
            tse = null,
        )
}
