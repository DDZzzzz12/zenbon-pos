package org.example.project.backoffice.db

/**
 * The tables the backoffice SQLite schema declares only as `-- STUB`s: other areas own them. The one list
 * `BackofficeSchemaParityTest` and the installation schema (`InstallationSqliteSchema`, which skips these statements) share.
 */
object BackofficeSqliteStubs {
    val TABLES: Set<String> = setOf("shop_info", "employees", "cost_center")
}
