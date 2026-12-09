package org.example.project.features.customexport.domain.catalogue

/**
 * Every foreign key between two tables of [ExportTableRegistry], declared rather than read from
 * schema metadata.
 *
 * The walk discards an edge to an unregistered table anyway, so a key with an unregistered end is not
 * listed. Cross-area keys (`bill.clears_sales_invoice_id`) are listed like any other: the database
 * holds the constraint all the same.
 *
 * **Order matters**: the order of this list. The walk emits edges in this order, so it fixes the order
 * of the catalogue's paths, and with it the order of the picker and of every stored definition's join
 * (pinned by `ExportCatalogueSnapshotTest`).
 *
 * Kept honest by `ExportForeignKeysTest` (`:pos-server`) against the fresh-install baseline: a new
 * foreign key between two registered tables, or a changed unique index, fails it until it is declared
 * here.
 */
object ExportForeignKeys {
    val all: List<ExportForeignKey> =
        listOf(
            ExportForeignKey("business_partner", "merged_into_partner_id", "business_partner", "id", unique = false),
            ExportForeignKey("supplier", "partner_id", "business_partner", "id", unique = true),
            ExportForeignKey("supplier_bank_account", "partner_id", "business_partner", "id", unique = false),
            ExportForeignKey("invoice", "supplier_id", "supplier", "id", unique = false),
            ExportForeignKey("invoice_booking", "invoice_id", "invoice", "id", unique = true),
            ExportForeignKey("employees", "info_id", "employee_info", "employee_info_id", unique = false),
            ExportForeignKey("employee_info", "employee_id", "employees", "employee_id", unique = true),
            ExportForeignKey("debtor", "partner_id", "business_partner", "id", unique = true),
            ExportForeignKey("debtor", "customer_id", "customers", "customer_id", unique = false),
            ExportForeignKey("product", "category_id", "product_category", "id", unique = false),
            ExportForeignKey("bill", "employee_id", "employees", "employee_id", unique = false),
            ExportForeignKey("bill", "deleted_bill_id", "bill", "id", unique = false),
            ExportForeignKey("bill", "rebooks_bill_id", "bill", "id", unique = false),
            ExportForeignKey("bill", "clears_sales_invoice_id", "sales_invoice", "id", unique = false),
            ExportForeignKey("bill_vat_detail", "bill_id", "bill", "id", unique = false),
            ExportForeignKey("sales_invoice", "preceding_sales_invoice_id", "sales_invoice", "id", unique = false),
            ExportForeignKey("sales_invoice", "bill_id", "bill", "id", unique = true),
            ExportForeignKey("sales_invoice", "debtor_id", "debtor", "id", unique = false),
            ExportForeignKey("sales_invoice", "issued_by", "employees", "employee_id", unique = false),
            ExportForeignKey("sales_invoice", "cancelled_by", "employees", "employee_id", unique = false),
            ExportForeignKey("sales_invoice_line", "sales_invoice_id", "sales_invoice", "id", unique = false),
            ExportForeignKey("sales_invoice_vat_breakdown", "sales_invoice_id", "sales_invoice", "id", unique = false),
            ExportForeignKey("sales_invoice_booking", "sales_invoice_id", "sales_invoice", "id", unique = true),
            ExportForeignKey("kassenbuch_header", "cash_book_id", "cash_book", "id", unique = false),
            ExportForeignKey("kassenbuch_header", "counterparty_book_id", "cash_book", "id", unique = false),
            ExportForeignKey("kassenbuch_header", "employee_id", "employees", "employee_id", unique = false),
            ExportForeignKey("kassenbuch_header", "corrects_header_id", "kassenbuch_header", "id", unique = false),
            ExportForeignKey("kassenbuch_line_item", "header_id", "kassenbuch_header", "id", unique = false),
        )

    /**
     * Whether [hop] follows a declared key **forwards** — from the referencing column to the row it
     * references — rather than backwards.
     *
     * A hop matching no declared key in either direction is refused rather than read as backwards: a
     * segment derived from an undeclared edge would be a stored key naming a join nobody declared.
     */
    fun isForward(hop: RelationHop): Boolean {
        val forward =
            all.any { fk ->
                fk.table == hop.fromTable && fk.column == hop.fromColumn && fk.refTable == hop.toTable && fk.refColumn == hop.toColumn
            }
        if (forward) return true
        val backward =
            all.any { fk ->
                fk.table == hop.toTable && fk.column == hop.toColumn && fk.refTable == hop.fromTable && fk.refColumn == hop.fromColumn
            }
        check(backward) {
            "Hop ${hop.fromTable}.${hop.fromColumn} -> ${hop.toTable}.${hop.toColumn} follows no declared foreign key"
        }
        return false
    }
}
