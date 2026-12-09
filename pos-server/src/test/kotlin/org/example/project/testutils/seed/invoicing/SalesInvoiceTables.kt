package org.example.project.testutils.seed.invoicing

import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.TestSql

/**
 * Plain-SQL reads of the sales-invoice family (`sales_invoice` and its four child tables) on a TestDb database
 * (step 5 S4j): the read half of `testutils.SalesInvoiceFixtures`, returning the snapshot rows of this package. Each
 * call reads what is committed; rows come back in id order (the H2 fixture's reads carried no order of their own).
 * Writes go through the production repositories or, for a shape no repository writes, `TestSeed.rows`.
 */
class SalesInvoiceTables(
    private val sql: TestSql,
) {
    fun findById(id: Long): SalesInvoiceRow? = invoicesWhere("id = ?", id).singleOrNull()

    operator fun get(id: Long): SalesInvoiceRow = findById(id) ?: throw NoSuchElementException("sales_invoice row $id not found")

    fun all(): List<SalesInvoiceRow> = invoicesWhere("TRUE")

    /** The invoices matching [condition] (an SQL condition over `sales_invoice`, `?` bound to [params]). */
    fun invoicesWhere(
        condition: String,
        vararg params: Any?,
    ): List<SalesInvoiceRow> = sql.rows("SELECT * FROM sales_invoice WHERE $condition ORDER BY id", *params).map(SalesInvoiceRow::of)

    fun count(): Long = sql.long("SELECT count(*) FROM sales_invoice")

    /** [invoiceId]'s lines, in id order. */
    fun lines(invoiceId: Long): List<SalesInvoiceLineRow> =
        sql.rows("SELECT * FROM sales_invoice_line WHERE sales_invoice_id = ? ORDER BY id", invoiceId).map(SalesInvoiceLineRow::of)

    /** [invoiceId]'s VAT breakdown rows, in id order. */
    fun vatBreakdown(invoiceId: Long): List<SalesInvoiceVatBreakdownRow> =
        sql.rows("SELECT * FROM sales_invoice_vat_breakdown WHERE sales_invoice_id = ? ORDER BY id", invoiceId).map(SalesInvoiceVatBreakdownRow::of)

    /** [invoiceId]'s document-level allowances and charges, in id order; sort by `position`. */
    fun allowanceCharges(invoiceId: Long): List<SalesInvoiceAllowanceChargeRow> =
        sql
            .rows("SELECT * FROM sales_invoice_allowance_charge WHERE sales_invoice_id = ? ORDER BY id", invoiceId)
            .map(SalesInvoiceAllowanceChargeRow::of)

    /** [invoiceId]'s booking rows (`sales_invoice_booking` is unique per invoice). */
    fun bookings(invoiceId: Long): List<SalesInvoiceBookingRow> =
        sql.rows("SELECT * FROM sales_invoice_booking WHERE sales_invoice_id = ? ORDER BY id", invoiceId).map(SalesInvoiceBookingRow::of)
}

/** The sales-invoice reads of this scope's database. */
val TestDbScope.salesInvoices: SalesInvoiceTables get() = SalesInvoiceTables(sql)
