package org.example.project.db

import org.example.project.db.testing.ScratchDdl
import java.io.File
import javax.sql.DataSource

/**
 * The fiscal schema for the Postgres test legs: the `:fiscal-pgcheck` schema plus the two self-referencing
 * foreign keys it cannot declare (SQLDelight's Postgres dialect rejects a table that references itself and
 * forbids ALTER TABLE outside migrations). Names and ON DELETE actions are the ones the fresh-install
 * baseline creates in production. Every fiscal Postgres contract leg builds its database through this.
 */
object FiscalPgSchema {
    /** Constraint name to its DDL; names and actions equal the baseline's (`FiscalSchemaParityTest` compares them). */
    val SELF_REFERENCING_FKS: Map<String, String> =
        mapOf(
            "fk_kassenbuch_header_corrects_header_id__id" to
                "ALTER TABLE kassenbuch_header ADD CONSTRAINT fk_kassenbuch_header_corrects_header_id__id " +
                "FOREIGN KEY (corrects_header_id) REFERENCES kassenbuch_header(id) ON DELETE RESTRICT ON UPDATE RESTRICT",
            "fk_employee_tip_payout_reverses_payout_id__id" to
                "ALTER TABLE employee_tip_payout ADD CONSTRAINT fk_employee_tip_payout_reverses_payout_id__id " +
                "FOREIGN KEY (reverses_payout_id) REFERENCES employee_tip_payout(id) ON DELETE RESTRICT ON UPDATE RESTRICT",
        )

    /** Applies the check schema (path from the `fiscal.pgSchema` system property) and the two FKs to [dataSource]. */
    fun create(dataSource: DataSource) {
        val schema = File(requireNotNull(System.getProperty("fiscal.pgSchema")) { "system property fiscal.pgSchema is not set" })
        dataSource.connection.use { connection ->
            connection.createStatement().use { statement ->
                statement.execute(ScratchDdl.fromSq(schema))
                SELF_REFERENCING_FKS.values.forEach { statement.execute(it) }
            }
        }
    }
}
