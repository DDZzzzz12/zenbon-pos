package org.example.project.accounting.db

/**
 * The tables the accounting SQLite schema declares only as `-- STUB`s: other areas own them. The one list
 * `AccountingSchemaParityTest` and the installation schema (`InstallationSqliteSchema`, which skips these statements) share.
 */
object AccountingSqliteStubs {
    val TABLES: Set<String> =
        setOf("shop_info", "employees", "customers", "bill", "t_order_item", "bill_promotion", "kassenbuch_header")
}
