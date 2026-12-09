package org.example.project.features.salesinvoice

import org.example.project.features.allocation.domain.service.OpenResidual
import org.junit.jupiter.api.Test
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * One spelling of "still open": every `.sq` text under `accounting/sqldelight/sql/queries` that starts a residual
 * cascade — `(COALESCE(invoice.open_amount` or `(COALESCE(sales_invoice.open_amount` — must continue as exactly
 * [OpenResidual.INVOICE_OPEN_SQL] / [OpenResidual.SALES_INVOICE_OPEN_SQL] (whitespace collapsed, comments stripped),
 * so a third spelling of the cascade cannot appear. The directory is asserted to exist, and the sales-invoice
 * spelling to be used, so moving the files cannot make this pass vacuously.
 */
class ResidualPredicateSpellingTest {
    private val queries = File("../sqldelight/sql/queries")

    private val canonical =
        mapOf(
            "(COALESCE(invoice.open_amount" to OpenResidual.INVOICE_OPEN_SQL,
            "(COALESCE(sales_invoice.open_amount" to OpenResidual.SALES_INVOICE_OPEN_SQL,
        )

    @Test
    fun `every residual cascade in the shared queries is the canonical fragment`() {
        assertTrue(queries.isDirectory, "query directory not found: ${queries.absolutePath}")
        val files = queries.walkTopDown().filter { it.isFile && it.extension == "sq" }.toList()
        assertTrue(files.size > 5, "expected the accounting query files under ${queries.absolutePath}, found ${files.size}")

        val uses = mutableMapOf<String, Int>()
        val offenders =
            files.flatMap { file ->
                val code = collapse(file.readLines().joinToString("\n") { it.substringBefore("--") })
                canonical.flatMap { (start, fragment) ->
                    Regex(Regex.escape(start)).findAll(code).mapNotNull { match ->
                        uses[start] = (uses[start] ?: 0) + 1
                        val found = code.substring(match.range.first)
                        if (found.startsWith(collapse(fragment))) null else "${file.name}: ${found.take(fragment.length + 20)}"
                    }
                }
            }

        assertTrue(offenders.isEmpty(), "a residual cascade is not spelled as OpenResidual says:\n${offenders.joinToString("\n")}")
        assertTrue(
            (uses["(COALESCE(sales_invoice.open_amount"] ?: 0) >= 2,
            "expected the sales-invoice predicate in MatchCandidates.sq and SalesInvoice.sq, saw $uses",
        )
    }

    @Test
    fun `the Kotlin twin keeps the first set value only when it is positive`() {
        fun d(v: String?) =
            v?.let {
                org.example.project.money.Decimal
                    .parse(it)
            }
        assertEquals(d("2"), OpenResidual.invoiceOpen(null, d("2"), d("3")))
        assertEquals(null, OpenResidual.salesInvoiceOpen(d("0"), d("2"), d("3")), "a settled zero stops the cascade")
        assertEquals(null, OpenResidual.salesInvoiceOpen(d("-1"), null, null))
        assertEquals(d("3"), OpenResidual.salesInvoiceOpen(null, null, d("3")))
        assertEquals(null, OpenResidual.invoiceOpen(null, null, null))
    }

    private fun collapse(text: String): String = text.replace(Regex("\\s+"), " ")
}
