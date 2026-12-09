package org.example.project.features.backup.data.service

import org.example.project.db.archive.BackupEngine

/**
 * Whether the database holds business data worth a safety backup before a restore replaces it. Probed by plain table name
 * through [BackupEngine.hasRows], so the backup feature imports no other feature's tables. A fresh install holds only
 * boot seeds (location types, cash books, the terminal device employee, release notes, permission groups), none of
 * which is in this list; any row in one of these tables is data a restore would destroy.
 */
object BusinessDataProbe {
    /** Orders, bills, TSE transactions, Kassenbuch, Z-Bons, vouchers, documents, customers, products and sales invoices. */
    val TABLES: List<String> =
        listOf(
            "t_order",
            "bill",
            "tse_transaction",
            "kassenbuch_header",
            "zbon",
            "voucher",
            "documents",
            "customers",
            "product",
            "sales_invoice",
        )

    /** The first of [TABLES] that has a row, or null for a database without business data. */
    suspend fun firstTableWithData(engine: BackupEngine): String? = TABLES.firstOrNull { engine.hasRows(it) }
}
