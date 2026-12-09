package org.example.project.features.salesinvoice

import org.example.project.core.domain.enums.salesinvoice.RevenueOrigin
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.documents.salesInvoiceRow
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * The `sales_invoice` child tables on the fresh-install schema (TestDb): lines, the VAT breakdown and the booking row
 * hang off one invoice. Rows are written with the columns each case names (`TestRowWriter`) and read back with plain SQL.
 */
@Tag("testdb")
class SalesInvoiceChildTablesTest {
    private fun TestDbScope.draft(origin: RevenueOrigin): Long =
        seed.salesInvoiceRow(
            seed.shop().shopId,
            invoiceNumber = null,
            status = "DRAFT",
            buyerName = "Musterfirma GmbH",
            gross = null,
            revenueOrigin = origin.name,
        )

    private fun TestDbScope.line(
        invoiceId: Long,
        lineNo: Int,
        itemName: String,
        quantity: String,
        netUnitPrice: String,
        lineNetAmount: String,
        vatAmount: String,
        lineGrossAmount: String,
    ) {
        seed.rows.insert(
            "sales_invoice_line",
            "sales_invoice_id" to invoiceId,
            "line_no" to lineNo,
            "item_name" to itemName,
            "quantity" to BigDecimal(quantity),
            "unit_code" to "C62",
            "net_unit_price" to BigDecimal(netUnitPrice),
            "line_net_amount" to BigDecimal(lineNetAmount),
            "vat_rate" to BigDecimal("19.00"),
            "vat_category_code" to "S",
            "vat_amount" to BigDecimal(vatAmount),
            "line_gross_amount" to BigDecimal(lineGrossAmount),
        )
    }

    @Test
    fun `lines, vat breakdown and booking hang off one invoice`() {
        TestDbScope.open().use { db ->
            val invoice = db.draft(RevenueOrigin.POS_SETTLED)
            db.line(invoice, 1, "Wiener Schnitzel", "2.0000", "15.9200", "31.8400", "6.0500", "37.8900")
            db.seed.rows.insert(
                "sales_invoice_vat_breakdown",
                "sales_invoice_id" to invoice,
                "vat_category_code" to "S",
                "vat_rate" to BigDecimal("19.00"),
                "taxable_amount" to BigDecimal("31.8400"),
                "vat_amount" to BigDecimal("6.0500"),
            )
            val bookingId = db.seed.rows.insert("sales_invoice_booking", "sales_invoice_id" to invoice, "revenue_account_no" to "8400")

            val lines = db.sql.rows("SELECT item_name FROM sales_invoice_line WHERE sales_invoice_id = ?", invoice)
            assertEquals(1, lines.size)
            assertEquals("Wiener Schnitzel", lines.first()["item_name"])
            assertEquals(1L, db.sql.long("SELECT count(*) FROM sales_invoice_vat_breakdown WHERE sales_invoice_id = ?", invoice))
            val booking = db.sql.rows("SELECT * FROM sales_invoice_booking WHERE id = ?", bookingId).single()
            assertEquals("8400", booking["revenue_account_no"])
            assertNull(booking["posted_at"], "a booking is unposted until the export writes it")
            assertNull(booking["bp_account_no"], "the debtor account is resolved at posting time")
        }
    }

    @Test
    fun `line numbers are unique within an invoice`() {
        TestDbScope.open().use { db ->
            val invoice = db.draft(RevenueOrigin.STANDALONE)
            db.line(invoice, 1, "Erste Position", "1", "10.0000", "10.0000", "1.9000", "11.9000")
            db.line(invoice, 2, "Zweite Position", "1", "10.0000", "10.0000", "1.9000", "11.9000")

            assertEquals(listOf(1L, 2L), db.sql.longs("SELECT line_no FROM sales_invoice_line WHERE sales_invoice_id = ? ORDER BY line_no", invoice))
        }
    }
}
