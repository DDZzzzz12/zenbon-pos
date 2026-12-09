package org.example.project.features.customexport.domain.catalogue

/**
 * One foreign key between two registered tables, as [SchemaGraph] walks it.
 *
 * @property table the table holding the foreign-key column.
 * @property column the foreign-key column.
 * @property refTable the table the key references.
 * @property refColumn the referenced column (that table's key).
 * @property unique whether [column] alone is guaranteed unique — a **single-column** primary key or
 *   unique index. It decides the cardinality of following the key backwards: unique means one
 *   referencing row per referenced row, anything else means many. A composite unique index does not
 *   qualify: `UNIQUE (partner_id, iban)` permits many rows per partner, which is precisely the
 *   `supplier_bank_account` case, and reading it as unique on `partner_id` would reintroduce the row
 *   multiplication the to-many rule exists to prevent.
 */
data class ExportForeignKey(
    val table: String,
    val column: String,
    val refTable: String,
    val refColumn: String,
    val unique: Boolean,
)
