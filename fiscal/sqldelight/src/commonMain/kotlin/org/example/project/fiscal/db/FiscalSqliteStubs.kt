package org.example.project.fiscal.db

/**
 * The tables the fiscal SQLite schema declares only as `-- STUB`s: other areas own them. The one list
 * `FiscalSchemaParityTest` and the installation schema (`InstallationSqliteSchema`, which skips these statements) share.
 */
object FiscalSqliteStubs {
    val TABLES: Set<String> =
        setOf("shop_info", "employees", "terminals", "vat", "payment_type", "bill", "t_order", "cancellation", "documents")
}
