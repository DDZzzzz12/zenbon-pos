package org.example.project.db

import org.example.project.db.testing.ScratchDdl
import java.io.File
import javax.sql.DataSource

/**
 * The accounting schema for the Postgres test legs: the `:accounting-pgcheck` schema plus the four
 * self-referencing foreign keys it cannot declare (SQLDelight's Postgres dialect rejects a table that
 * references itself and forbids ALTER TABLE outside migrations). Names and ON DELETE actions are the ones the
 * fresh-install baseline creates in production. Every accounting Postgres contract leg builds its database through this.
 */
object AccountingPgSchema {
    /** Constraint name to its DDL; names and actions equal the baseline's (`AccountingPgSchemaTest` compares them). */
    val SELF_REFERENCING_FKS: Map<String, String> =
        mapOf(
            "fk_business_partner_merged_into_partner_id__id" to
                "ALTER TABLE business_partner ADD CONSTRAINT fk_business_partner_merged_into_partner_id__id " +
                "FOREIGN KEY (merged_into_partner_id) REFERENCES business_partner(id) ON DELETE SET NULL ON UPDATE RESTRICT",
            "fk_bank_statement_overlapping_statement_id__id" to
                "ALTER TABLE bank_statement ADD CONSTRAINT fk_bank_statement_overlapping_statement_id__id " +
                "FOREIGN KEY (overlapping_statement_id) REFERENCES bank_statement(id) ON DELETE SET NULL ON UPDATE RESTRICT",
            "fk_bank_statement_transaction_duplicate_of_transaction_id__id" to
                "ALTER TABLE bank_statement_transaction ADD CONSTRAINT fk_bank_statement_transaction_duplicate_of_transaction_id__id " +
                "FOREIGN KEY (duplicate_of_transaction_id) REFERENCES bank_statement_transaction(id) ON DELETE SET NULL ON UPDATE RESTRICT",
            "fk_sales_invoice_preceding_sales_invoice_id__id" to
                "ALTER TABLE sales_invoice ADD CONSTRAINT fk_sales_invoice_preceding_sales_invoice_id__id " +
                "FOREIGN KEY (preceding_sales_invoice_id) REFERENCES sales_invoice(id) ON DELETE RESTRICT ON UPDATE RESTRICT",
        )

    /** Applies the check schema (path from the `accounting.pgSchema` system property) and the four FKs to [dataSource]. */
    fun create(dataSource: DataSource) {
        val schema = File(requireNotNull(System.getProperty("accounting.pgSchema")) { "system property accounting.pgSchema is not set" })
        dataSource.connection.use { connection ->
            connection.createStatement().use { statement ->
                statement.execute(ScratchDdl.fromSq(schema))
                SELF_REFERENCING_FKS.values.forEach { statement.execute(it) }
            }
        }
    }
}
