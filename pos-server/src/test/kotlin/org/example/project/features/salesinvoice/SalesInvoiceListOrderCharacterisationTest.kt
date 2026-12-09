package org.example.project.features.salesinvoice

import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.enums.salesinvoice.RevenueOrigin
import org.example.project.core.domain.enums.salesinvoice.SalesInvoiceStatus
import org.example.project.features.debtor.domain.service.DebtorService
import org.example.project.features.salesinvoice.domain.service.SalesInvoiceService
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.testDbApp
import org.example.project.utils.formatter.currentTimeStamp
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.koin.core.context.GlobalContext
import java.math.BigDecimal
import kotlin.test.assertEquals

/**
 * Which rows the Rechnungsübersicht shows under each filter, and in which order (`issue_date DESC,
 * id DESC`), plus the debtor list's order by party name.
 *
 * Characterises the lists before they move onto shared queries. Services come from Koin and rows are
 * table rows (`TestRowWriter`, on TestDb since step 5 S4f), so the move cannot change this file. The debtor list has no tie-break today, so two
 * equal names are pinned as a set at their positions; the id tie-break the move adds is a recorded
 * change, which this test accepts either way.
 */
@Tag("testdb")
@DisplayName("Sales invoice and debtor list order — characterisation")
class SalesInvoiceListOrderCharacterisationTest {
    private fun invoices(): SalesInvoiceService = GlobalContext.get().get()

    private fun debtors(): DebtorService = GlobalContext.get().get()

    private lateinit var db: TestDbScope

    private fun shopId(): Long = db.sql.long("SELECT min(shop_id) FROM shop_info")

    private fun debtor(
        name: String,
        active: Boolean = true,
    ): Long {
        val partner =
            db.seed.rows.insert(
                "business_partner",
                "shop_id" to shopId(),
                "name" to name,
                "normalized_name" to name.lowercase(),
                "created_at" to currentTimeStamp(),
            )
        return db.seed.rows.insert(
            "debtor",
            "shop_id" to shopId(),
            "partner_id" to partner,
            "is_active" to active,
            "created_at" to currentTimeStamp(),
        )
    }

    @Test
    fun `every filter selects its rows in issue-date then id descending order`() {
        testDbApp(setupData = { scope ->
            db = scope
            scope.seed.shop()
        }) { _, _ ->
            val past = LocalDateTime(2020, 1, 1, 0, 0)
            val future = LocalDateTime(2099, 1, 1, 0, 0)
            var d1 = 0L
            var d2 = 0L
            val ids =
                run {
                    d1 = debtor("Erster Kunde")
                    d2 = debtor("Zweiter Kunde")

                    fun row(
                        status: SalesInvoiceStatus,
                        day: LocalDateTime,
                        open: String?,
                        due: String? = null,
                        gross: String? = null,
                        dueDate: LocalDateTime? = null,
                        typeCode: String = "380",
                        debtorId: Long? = null,
                    ): Long =
                        db.seed.rows.insert(
                            "sales_invoice",
                            "shop_id" to shopId(),
                            "revenue_origin" to RevenueOrigin.STANDALONE,
                            "status" to status,
                            "invoice_number" to if (status == SalesInvoiceStatus.DRAFT) null else "L-${day.day}-$status-$open",
                            "invoice_type_code" to typeCode,
                            "debtor_id" to debtorId,
                            "buyer_name" to "Kunde",
                            "issue_date" to day,
                            "service_date" to day,
                            "due_date" to dueDate,
                            "open_amount" to open?.let(::BigDecimal),
                            "amount_due" to due?.let(::BigDecimal),
                            "tax_inclusive_total" to gross?.let(::BigDecimal),
                            "created_at" to currentTimeStamp(),
                        )

                    fun aug(day: Int) = LocalDateTime(2026, 8, day, 10, 0)
                    listOf(
                        row(SalesInvoiceStatus.ISSUED, aug(1), "100.0000", dueDate = past, debtorId = d1),
                        row(SalesInvoiceStatus.ISSUED, aug(3), "0.0000"),
                        row(SalesInvoiceStatus.DRAFT, aug(3), null, gross = "50.0000"),
                        row(SalesInvoiceStatus.CANCELLED, aug(2), "0.0000"),
                        row(SalesInvoiceStatus.ISSUED, aug(2), "-50.0000", typeCode = "381"),
                        row(SalesInvoiceStatus.ISSUED, aug(3), null, due = "20.0000", gross = "25.0000", dueDate = future, debtorId = d1),
                        row(SalesInvoiceStatus.ISSUED, aug(4), null, gross = "30.0000", debtorId = d2),
                        row(SalesInvoiceStatus.ISSUED, LocalDateTime(2026, 7, 30, 10, 0), "5.5000", dueDate = past),
                    )
                }

            fun list(
                status: String? = null,
                typeCode: String? = null,
                open: Boolean = false,
                overdue: Boolean = false,
                debtorId: Long? = null,
                limit: Int = 50,
                offset: Long = 0,
            ): Pair<List<Int>, Long> {
                val response = runBlocking { invoices().listAsDto(status, typeCode, open, overdue, debtorId, limit, offset) }
                // 1-based positions in the seed list, so a failure reads as "row 7, then row 6, …".
                return response.items.map { ids.indexOf(it.id) + 1 } to response.total
            }

            assertEquals(listOf(7, 6, 3, 2, 5, 4, 1, 8) to 8L, list())
            assertEquals(listOf(7, 6, 2, 5, 1, 8) to 6L, list(status = "ISSUED"))
            assertEquals(listOf(4) to 1L, list(status = "CANCELLED"))
            assertEquals(listOf(5) to 1L, list(typeCode = "381"))
            assertEquals(listOf(7, 6, 1, 8) to 4L, list(open = true))
            assertEquals(listOf(1, 8) to 2L, list(overdue = true), "overdue implies open")
            assertEquals(listOf(6, 1) to 2L, list(debtorId = d1))
            assertEquals(listOf(7) to 1L, list(open = true, debtorId = d2))
            assertEquals(listOf(3, 2, 5) to 8L, list(limit = 3, offset = 2), "a page keeps the order and the full total")
        }
    }

    @Test
    fun `the debtor list is ordered by party name, equal names as a set at their positions`() {
        testDbApp(setupData = { scope ->
            db = scope
            scope.seed.shop()
        }) { _, _ ->
            val seeded =
                run {
                    mapOf(
                        "zeta" to debtor("Zeta AG"),
                        "gleich1" to debtor("Gleich KG"),
                        "alpha" to debtor("Alpha GmbH"),
                        "gleich2" to debtor("Gleich KG"),
                        "inaktiv" to debtor("Beta Inaktiv OHG", active = false),
                    )
                }

            val all = runBlocking { debtors().list(activeOnly = false, search = null, limit = 50, offset = 0) }
            assertEquals(5L, all.total)
            assertEquals(
                listOf("Alpha GmbH", "Beta Inaktiv OHG", "Gleich KG", "Gleich KG", "Zeta AG"),
                all.items.map { it.name },
            )
            assertEquals(seeded.getValue("alpha"), all.items[0].id)
            val tied = all.items.subList(2, 4).map { it.id }
            assertEquals(setOf(seeded.getValue("gleich1"), seeded.getValue("gleich2")), tied.toSet())
            assertEquals(seeded.getValue("zeta"), all.items[4].id)

            val active = runBlocking { debtors().list(activeOnly = true, search = null, limit = 50, offset = 0) }
            assertEquals(listOf("Alpha GmbH", "Gleich KG", "Gleich KG", "Zeta AG"), active.items.map { it.name })
            assertEquals(4L, active.total)

            val searched = runBlocking { debtors().list(activeOnly = false, search = "gleich", limit = 50, offset = 0) }
            assertEquals(setOf(seeded.getValue("gleich1"), seeded.getValue("gleich2")), searched.items.map { it.id }.toSet())
        }
    }
}
