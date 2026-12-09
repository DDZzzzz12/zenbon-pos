package org.example.project.features.salesinvoice

import org.example.project.core.domain.enums.salesinvoice.RevenueOrigin
import org.example.project.core.domain.enums.salesinvoice.SalesInvoiceStatus
import org.example.project.testutils.seed.TestDbScope
import org.example.project.utils.formatter.currentTimeStamp
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * The `sales_invoice` table on the fresh-install schema (TestDb): the column defaults a bare row takes and the round trip
 * of the totals and the TSE block. Rows are written with only the columns each case names (`TestRowWriter`, so the
 * database's own defaults apply) and read back with plain SQL.
 */
@Tag("testdb")
class SalesInvoiceTableTest {
    private fun TestDbScope.row(id: Long): Map<String, Any?> = sql.rows("SELECT * FROM sales_invoice WHERE id = ?", id).single()

    private fun TestDbScope.bareInvoice(
        shopId: Long,
        revenueOrigin: RevenueOrigin,
        vararg extra: Pair<String, Any?>,
    ): Long =
        seed.rows.insert(
            "sales_invoice",
            "shop_id" to shopId,
            "revenue_origin" to revenueOrigin,
            "buyer_name" to "Musterfirma GmbH",
            "service_date" to currentTimeStamp(),
            "issue_date" to currentTimeStamp(),
            "created_at" to currentTimeStamp(),
            *extra,
        )

    @Test
    fun `a draft has no number and no issue stamp`() {
        TestDbScope.open().use { db ->
            val shop = db.seed.shop().shopId
            val draft = db.row(db.bareInvoice(shop, RevenueOrigin.STANDALONE))

            assertEquals(SalesInvoiceStatus.DRAFT.name, draft["status"], "a new invoice is a draft")
            assertNull(draft["invoice_number"], "a draft consumes no number — that is what keeps the sequence gapless")
            assertNull(draft["issued_at"])
            assertEquals("380", draft["invoice_type_code"], "an invoice is an ordinary invoice unless said otherwise")
            assertEquals("EUR", draft["currency"])
        }
    }

    @Test
    fun `totals and the TSE block round-trip`() {
        TestDbScope.open().use { db ->
            val shop = db.seed.shop().shopId
            val invoice =
                db.row(
                    db.bareInvoice(
                        shop,
                        RevenueOrigin.POS_SETTLED,
                        "tax_inclusive_total" to BigDecimal("119.0000"),
                        "tax_total" to BigDecimal("19.0000"),
                        "prepaid_amount" to BigDecimal("119.0000"),
                        "amount_due" to BigDecimal.ZERO,
                        "open_amount" to BigDecimal.ZERO,
                        "tse_serial_number" to "abc123",
                        "tse_transaction_number" to 4711L,
                        "tse_signature_counter" to 99L,
                        "tse_signature" to "MEUCIQD...",
                    ),
                )

            assertEquals(0, BigDecimal("119.0000").compareTo(invoice["tax_inclusive_total"] as BigDecimal))
            assertEquals(0, BigDecimal.ZERO.compareTo(invoice["open_amount"] as BigDecimal))
            assertEquals(4711L, invoice["tse_transaction_number"])
            assertEquals("abc123", invoice["tse_serial_number"])
        }
    }

    @Test
    fun `a cancellation points at the invoice it reverses`() {
        TestDbScope.open().use { db ->
            val shop = db.seed.shop().shopId
            val original = db.bareInvoice(shop, RevenueOrigin.STANDALONE, "status" to SalesInvoiceStatus.CANCELLED)
            val storno =
                db.bareInvoice(
                    shop,
                    RevenueOrigin.STANDALONE,
                    "invoice_type_code" to "381",
                    "preceding_sales_invoice_id" to original,
                )

            assertEquals(original, db.row(storno)["preceding_sales_invoice_id"])
        }
    }
}
