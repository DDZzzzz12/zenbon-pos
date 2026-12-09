package org.example.project.testutils

import org.example.project.database.SchemaFingerprint
import java.sql.Connection

/**
 * A database schema as sorted text lines, read from JDBC metadata only — so the same dump works on
 * any JDBC database and says what the database holds, not what a table definition declares.
 *
 * Used to pin a fresh install's schema: a refactoring that moves a table or a foreign key between
 * modules must leave every line here unchanged. The definitions live in `SchemaFingerprint` (`:platform-server`), which
 * the boot-time drift check also uses; this object only keeps the test call sites unchanged.
 */
object SchemaDump {
    /** See [SchemaFingerprint.foreignKeys]. */
    fun foreignKeys(conn: Connection): List<String> = SchemaFingerprint.foreignKeys(conn)

    /** See [SchemaFingerprint.columnsAndIndexes]. */
    fun columnsAndIndexes(conn: Connection): List<String> = SchemaFingerprint.columnsAndIndexes(conn)

    /** See [SchemaFingerprint.postgresConstraints]. */
    fun postgresConstraints(conn: Connection): List<String> = SchemaFingerprint.postgresConstraints(conn)
}
