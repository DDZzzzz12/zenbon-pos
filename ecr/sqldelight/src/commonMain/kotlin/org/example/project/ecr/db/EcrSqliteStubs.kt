package org.example.project.ecr.db

/**
 * The tables the ecr SQLite schema declares only as `-- STUB`s: other areas own them, and the stub carries just
 * the columns the ecr tables reference or read. The one list `EcrSchemaParityTest` and the installation schema
 * (`InstallationSqliteSchema`, which skips these statements) share.
 */
object EcrSqliteStubs {
    val TABLES: Set<String> = setOf("shop_info", "employees", "terminals", "tse_transaction", "zbon", "tax_group")
}
