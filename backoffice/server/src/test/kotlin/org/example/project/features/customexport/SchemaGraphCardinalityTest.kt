package org.example.project.features.customexport

import org.example.project.features.customexport.domain.catalogue.Cardinality
import org.example.project.features.customexport.domain.catalogue.ExportForeignKey
import org.example.project.features.customexport.domain.catalogue.ExportForeignKeys
import org.example.project.features.customexport.domain.catalogue.RelationHop
import org.example.project.features.customexport.domain.catalogue.SchemaGraph
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Cardinality follows from the declared foreign keys' `unique` flag, never from a hand-written
 * `cardinality = ONE`.
 *
 * That is the whole safety argument for deriving relations: a to-many path joined like a to-one
 * multiplies rows into a file whose recipient cannot tell it is wrong. The flag is a fact of the
 * schema, checked against the schema's unique indexes by `ExportForeignKeysTest` and against the live
 * Postgres catalogue by `ExportForeignKeysPostgresTest`, so it cannot be wrong the way a hand-written
 * cardinality can.
 */
@DisplayName("Schema graph cardinality")
class SchemaGraphCardinalityTest {
    private fun fk(
        table: String,
        column: String,
    ): ExportForeignKey = ExportForeignKeys.all.single { it.table == table && it.column == column }

    /** `supplier.partner_id` references one partner row, so following it forwards is to-one. */
    @Test
    fun `an outgoing foreign key is to-one`() {
        assertEquals(Cardinality.ONE, SchemaGraph.cardinalityOfOutgoing(fk("supplier", "partner_id")))
    }

    /** `supplier` carries UNIQUE(partner_id), so a partner has at most one creditor role. */
    @Test
    fun `an incoming foreign key with a unique child column is to-one`() {
        assertEquals(Cardinality.ONE, SchemaGraph.cardinalityOfIncoming(fk("supplier", "partner_id")))
    }

    /**
     * `debtor` carries UNIQUE(partner_id) too, so a partner has at most one debtor role —
     * the AR mirror of the creditor case above.
     *
     * This expectation used to be MANY. `debtor.partner_id` carried a plain index, which was an
     * omission and not a decision, and it made the graph derive the relation as to-many so the
     * Debitorennummer could never be offered on a partner export. The migration and `DebtorTable`'s
     * `uniqueIndex(partnerId)` landed together and this flipped with them, deliberately, in the
     * commit that changed the schema.
     */
    @Test
    fun `an incoming foreign key with a unique child column is to-one on the debtor side too`() {
        assertEquals(Cardinality.ONE, SchemaGraph.cardinalityOfIncoming(fk("debtor", "partner_id")))
    }

    /**
     * The MANY case still has a real example, and needs one: a rule that only ever answers ONE would
     * pass with `unique` declared true everywhere. `supplier_bank_account.partner_id` carries a plain
     * index plus a *composite* unique index, which is not a uniqueness guarantee on the column.
     */
    @Test
    fun `an incoming foreign key without a unique child column is to-many`() {
        assertEquals(Cardinality.MANY, SchemaGraph.cardinalityOfIncoming(fk("supplier_bank_account", "partner_id")))
    }

    /**
     * A composite unique index is NOT a uniqueness guarantee on either column alone.
     *
     * `supplier_bank_account` is UNIQUE(partner_id, iban), which permits many rows per partner —
     * reading that as unique on `partner_id` would reintroduce exactly the row multiplication this
     * class exists to prevent. (The primary-key rule — a single-column primary key counts as unique —
     * lives with the derivation `ExportForeignKeysTest` compares the declaration against.)
     */
    @Test
    fun `a composite unique index does not make its columns unique`() {
        assertTrue(fk("supplier_bank_account", "partner_id").unique.not())
    }

    /** A hop matching no declared key, in either direction, is refused rather than read as `by`. */
    @Test
    fun `a hop over no declared foreign key is refused`() {
        val undeclared =
            RelationHop(
                target = "voucher",
                fromTable = "order_item",
                fromColumn = "id",
                toTable = "voucher",
                toColumn = "order_item_id",
            )
        assertFailsWith<IllegalStateException> { ExportForeignKeys.isForward(undeclared) }
        val supplier = fk("supplier", "partner_id")
        val forward = RelationHop(supplier.refTable, supplier.table, supplier.column, supplier.refTable, supplier.refColumn)
        val backward = RelationHop(supplier.table, supplier.refTable, supplier.refColumn, supplier.table, supplier.column)
        assertTrue(ExportForeignKeys.isForward(forward))
        assertTrue(!ExportForeignKeys.isForward(backward))
    }
}
