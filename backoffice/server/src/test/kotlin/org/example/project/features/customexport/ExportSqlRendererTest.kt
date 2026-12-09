package org.example.project.features.customexport

import org.example.project.db.EngineKind
import org.example.project.features.customexport.data.query.DetailQuery
import org.example.project.features.customexport.data.query.ExportQuery
import org.example.project.features.customexport.data.query.ExportSqlRenderer
import org.example.project.features.customexport.data.query.OrderItem
import org.example.project.features.customexport.data.query.SelectItem
import org.example.project.features.customexport.domain.catalogue.AggregateFunction
import org.example.project.features.customexport.domain.catalogue.ExportPredicate
import org.example.project.features.customexport.domain.catalogue.RelationHop
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The export's SQL as text: the shapes the runner emits, and the rule that every value is a bound
 * parameter while only catalogue identifiers reach the SQL text.
 */
@DisplayName("Export SQL renderer")
class ExportSqlRendererTest {
    private val postgres = ExportSqlRenderer(EngineKind.POSTGRES)
    private val sqlite = ExportSqlRenderer(EngineKind.SQLITE)

    private val toSupplier = RelationHop("supplier", "business_partner", "id", "supplier", "partner_id")
    private val toInvoice = RelationHop("invoice", "supplier", "id", "invoice", "supplier_id")
    private val toAccounts = RelationHop("supplier_bank_account", "business_partner", "id", "supplier_bank_account", "partner_id")

    private fun rootOnly(where: ExportPredicate?) =
        ExportQuery(
            root = "business_partner",
            joins = emptyList(),
            select = listOf(SelectItem.Column("business_partner", "vat_id"), SelectItem.Column("business_partner", "created_at")),
            where = where,
            orderBy = listOf(OrderItem("business_partner", "created_at", nullsLast = true), OrderItem("business_partner", "id", nullsLast = false)),
            limit = 101,
        )

    @Test
    fun `a root-only query binds every value and spells out the null ordering`() {
        val where =
            ExportPredicate.And(
                listOf(
                    ExportPredicate.Eq("business_partner", "shop_id", 7L),
                    ExportPredicate.AtLeast("business_partner", "created_at", "2026-01-01T00:00:00.000000"),
                    ExportPredicate.AtMost("business_partner", "created_at", "2026-03-31T23:59:59.000000"),
                    ExportPredicate.Neq("business_partner", "kind", "PERSON-ZZZ"),
                ),
            )
        val rendered = postgres.render(rootOnly(where))

        assertEquals(
            "SELECT business_partner.vat_id, business_partner.created_at FROM business_partner " +
                "WHERE (business_partner.shop_id = ? AND business_partner.created_at >= ? AND " +
                "business_partner.created_at <= ? AND business_partner.kind <> ?) " +
                "ORDER BY (business_partner.created_at IS NULL), business_partner.created_at, business_partner.id LIMIT ?",
            rendered.sql,
        )
        assertEquals(
            listOf(7L, "2026-01-01T00:00:00.000000", "2026-03-31T23:59:59.000000", "PERSON-ZZZ", 101L),
            rendered.parameters,
        )
        listOf("2026-01-01", "PERSON-ZZZ", "101", "7").forEach {
            assertFalse(rendered.sql.contains(it), "the value $it reached the SQL text")
        }
    }

    @Test
    fun `a query with no filter has no WHERE`() {
        val rendered = postgres.render(rootOnly(null))
        assertFalse(rendered.sql.contains("WHERE"), rendered.sql)
    }

    @Test
    fun `boolean toggles render literals, not parameters`() {
        val rendered =
            postgres.render(
                rootOnly(
                    ExportPredicate.Or(
                        listOf(ExportPredicate.IsTrue("business_partner", "is_active"), ExportPredicate.IsFalse("business_partner", "is_provisional")),
                    ),
                ),
            )
        assertTrue(
            rendered.sql.contains("WHERE (business_partner.is_active = TRUE OR business_partner.is_provisional = FALSE)"),
            rendered.sql,
        )
        assertEquals(listOf<Any?>(101L), rendered.parameters)
    }

    @Test
    fun `a to-one path renders one LEFT JOIN per distinct target table`() {
        val toPartner = RelationHop("business_partner", "supplier", "partner_id", "business_partner", "id")
        val rendered =
            postgres.render(
                ExportQuery(
                    root = "invoice",
                    joins = listOf(RelationHop("supplier", "invoice", "supplier_id", "supplier", "id"), toPartner),
                    select = listOf(SelectItem.Column("business_partner", "vat_id")),
                    where = null,
                    orderBy = listOf(OrderItem("invoice", "id", nullsLast = false)),
                    limit = 5,
                ),
            )
        assertEquals(
            "SELECT business_partner.vat_id FROM invoice " +
                "LEFT JOIN supplier ON invoice.supplier_id = supplier.id " +
                "LEFT JOIN business_partner ON supplier.partner_id = business_partner.id " +
                "ORDER BY invoice.id LIMIT ?",
            rendered.sql,
        )
    }

    @Test
    fun `a count renders a correlated subquery over the hop chain`() {
        val rendered =
            postgres.render(
                rootOnly(null).copy(
                    select =
                        listOf(
                            SelectItem.Count(listOf(toSupplier, toInvoice), scope = null),
                            SelectItem.Count(
                                listOf(toSupplier, toInvoice),
                                scope = ExportPredicate.AtLeast("invoice", "issue_date", "2026-01-01T00:00:00.000000"),
                            ),
                        ),
                ),
            )
        assertTrue(
            rendered.sql.startsWith(
                "SELECT (SELECT COUNT(*) FROM supplier INNER JOIN invoice ON supplier.id = invoice.supplier_id " +
                    "WHERE supplier.partner_id = business_partner.id), " +
                    "(SELECT COUNT(*) FROM supplier INNER JOIN invoice ON supplier.id = invoice.supplier_id " +
                    "WHERE supplier.partner_id = business_partner.id AND invoice.issue_date >= ?) FROM business_partner",
            ),
            rendered.sql,
        )
        assertEquals(listOf("2026-01-01T00:00:00.000000", 101L), rendered.parameters, "the subquery's bound comes before LIMIT")
    }

    @Test
    fun `a date bound renders MIN or MAX in a correlated subquery`() {
        val rendered =
            postgres.render(
                rootOnly(null).copy(
                    select = listOf(SelectItem.DateBound(AggregateFunction.MAX, listOf(toSupplier, toInvoice), "invoice", "issue_date", scope = null)),
                ),
            )
        assertTrue(
            rendered.sql.startsWith(
                "SELECT (SELECT MAX(invoice.issue_date) FROM supplier INNER JOIN invoice ON supplier.id = invoice.supplier_id " +
                    "WHERE supplier.partner_id = business_partner.id) FROM business_partner",
            ),
            rendered.sql,
        )
    }

    @Test
    fun `a decimal sign test differs between Postgres and SQLite`() {
        val positive = ExportPredicate.Positive("invoice", "open_amount")
        assertTrue(postgres.render(rootOnly(positive)).sql.contains("WHERE invoice.open_amount > 0 "))
        assertTrue(sqlite.render(rootOnly(positive)).sql.contains("WHERE CAST(invoice.open_amount AS REAL) > 0 "))
    }

    @Test
    fun `a detail query binds its anchors in one IN list`() {
        val rendered =
            postgres.render(
                DetailQuery(
                    hops = listOf(toAccounts),
                    valueTable = "supplier_bank_account",
                    valueColumn = "iban",
                    orderTable = "supplier_bank_account",
                    orderColumn = "iban",
                    scope = null,
                    anchors = listOf("1", "2", "3"),
                ),
            )
        assertEquals(
            "SELECT supplier_bank_account.partner_id, supplier_bank_account.iban FROM supplier_bank_account " +
                "WHERE supplier_bank_account.partner_id IN (?, ?, ?) " +
                "ORDER BY supplier_bank_account.partner_id, (supplier_bank_account.iban IS NULL), " +
                "supplier_bank_account.iban, supplier_bank_account.iban",
            rendered.sql,
        )
        assertEquals(listOf<Any?>("1", "2", "3"), rendered.parameters)
    }

    @Test
    fun `a scoped detail query bounds its rows after the anchors`() {
        val rendered =
            postgres.render(
                DetailQuery(
                    hops = listOf(toSupplier, toInvoice),
                    valueTable = "invoice",
                    valueColumn = "tax_inclusive_total",
                    orderTable = null,
                    orderColumn = null,
                    scope = ExportPredicate.AtMost("invoice", "issue_date", "2026-03-31T23:59:59.000000"),
                    anchors = listOf("9"),
                ),
            )
        assertEquals(
            "SELECT supplier.partner_id, invoice.tax_inclusive_total FROM supplier " +
                "INNER JOIN invoice ON supplier.id = invoice.supplier_id " +
                "WHERE supplier.partner_id IN (?) AND invoice.issue_date <= ? " +
                "ORDER BY supplier.partner_id, invoice.tax_inclusive_total",
            rendered.sql,
        )
        assertEquals(listOf<Any?>("9", "2026-03-31T23:59:59.000000"), rendered.parameters)
    }

    @Test
    fun `an H2 keyword is quoted and table-qualified`() {
        val rendered = postgres.render(rootOnly(null).copy(select = listOf(SelectItem.Column("business_partner", "name"))))
        assertTrue(rendered.sql.startsWith("SELECT business_partner.\"name\" FROM"), rendered.sql)
    }
}
