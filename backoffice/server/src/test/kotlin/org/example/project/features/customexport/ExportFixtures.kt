package org.example.project.features.customexport

import kotlinx.datetime.LocalDateTime
import org.example.project.db.DatabaseEngine
import org.example.project.db.adapters.LocalDateTimeTextAdapter
import org.example.project.db.testing.ColumnShape
import org.example.project.db.testing.TableShape

/**
 * Portable fixture rows for [ExportRunnerContract]: one `INSERT` per row through the engine's driver,
 * identical on SQLite and PostgreSQL, every value a bound parameter in its adapter text.
 *
 * - Decimals are their plain string (`"12.50"`), timestamps `LocalDateTimeTextAdapter` text ([ts]),
 *   uuids lower-case canonical text, booleans `bindBoolean` (0/1 on SQLite), ids `Long`.
 * - Every NOT NULL column a helper does not set is filled from the production schema's shape: its
 *   literal default where it has one (`'EMPLOYEE'`, `true`, `0`), else a value unique within the
 *   fixture (a counter starting far above every explicit id), so unique indexes never collide.
 *   Both legs fill from the same Postgres shape, so both hold the same rows.
 *
 * Foreign keys are the caller's business: the SQLite mirror has none and the Postgres leg does not
 * enforce them (see [ExportRunnerPostgresTest]), so a fixture names only the rows the export reads.
 *
 * Callers run every insert inside the engine's write transaction.
 */
class ExportFixtures(
    private val engine: DatabaseEngine,
    tables: List<TableShape>,
) {
    private val shapes: Map<String, TableShape> = tables.associateBy { it.name }
    private var filler = FILLER_START

    fun insert(
        table: String,
        vararg values: Pair<String, Any?>,
    ) {
        val shape = requireNotNull(shapes[table]) { "No production table '$table'" }
        val given = values.toMap()
        given.keys.forEach { name -> require(shape.columns.any { it.name == name }) { "$table has no column '$name'" } }
        val row = given + shape.columns.filter { !it.nullable && it.name !in given }.associate { it.name to fill(it) }
        val names = row.keys.toList()
        engine.driver.execute(
            identifier = null,
            sql = "INSERT INTO \"$table\" (${names.joinToString(", ") { "\"$it\"" }}) VALUES (${names.joinToString(", ") { "?" }})",
            parameters = names.size,
        ) {
            names.forEachIndexed { index, name ->
                when (val value = row[name]) {
                    null -> bindString(index, null)
                    is Long -> bindLong(index, value)
                    is Int -> bindLong(index, value.toLong())
                    is Boolean -> bindBoolean(index, value)
                    is String -> bindString(index, value)
                    else -> error("A fixture cannot bind a ${value::class.simpleName}")
                }
            }
        }
    }

    fun partner(
        id: Long,
        name: String,
        shopId: Long = SHOP,
        createdAt: String = ts("2026-09-01T08:00"),
        mergedInto: Long? = null,
    ) = insert(
        "business_partner",
        "id" to id,
        "shop_id" to shopId,
        "name" to name,
        "normalized_name" to name.lowercase(),
        "created_at" to createdAt,
        "merged_into_partner_id" to mergedInto,
    )

    fun supplier(
        id: Long,
        partnerId: Long,
        creditorNo: String? = null,
    ) = insert("supplier", "id" to id, "partner_id" to partnerId, "creditor_no" to creditorNo, "created_at" to ts("2026-09-01T08:00"))

    fun debtor(
        id: Long,
        partnerId: Long,
        customerId: String? = null,
    ) = insert(
        "debtor",
        "id" to id,
        "shop_id" to SHOP,
        "partner_id" to partnerId,
        "customer_id" to customerId,
        "created_at" to ts("2026-09-01T08:00"),
    )

    fun bankAccount(
        id: Long,
        partnerId: Long,
        iban: String,
    ) = insert("supplier_bank_account", "id" to id, "partner_id" to partnerId, "iban" to iban)

    fun customer(
        id: String,
        number: String,
        lastName: String,
        createdAt: String = ts("2026-09-01T08:00"),
    ) = insert(
        "customers",
        "customer_id" to id,
        "customer_number" to number,
        "first_name" to "Vorname $number",
        "last_name" to lastName,
        "created_at" to createdAt,
        "updated_at" to createdAt,
    )

    /** An incoming invoice; the three amounts are the "Nur offene" cascade's inputs. */
    fun invoice(
        id: Long,
        number: String,
        supplierId: Long? = null,
        issueDate: String? = ts("2026-09-10T00:00"),
        total: String? = null,
        amountDue: String? = null,
        openAmount: String? = null,
    ) = insert(
        "invoice",
        "id" to id,
        "invoice_number" to number,
        "supplier_id" to supplierId,
        "issue_date" to issueDate,
        "tax_inclusive_total" to total,
        "amount_due" to amountDue,
        "open_amount" to openAmount,
        "created_at" to ts("2026-09-01T08:00"),
    )

    fun invoiceBooking(
        id: Long,
        invoiceId: Long,
        paidAt: String?,
    ) = insert("invoice_booking", "id" to id, "invoice_id" to invoiceId, "paid_at" to paidAt)

    fun salesInvoice(
        id: Long,
        number: String,
        issueDate: String = ts("2026-09-10T00:00"),
        status: String = "ISSUED",
        total: String? = null,
        amountDue: String? = null,
        openAmount: String? = null,
        debtorId: Long? = null,
        billId: Long? = null,
    ) = insert(
        "sales_invoice",
        "id" to id,
        "shop_id" to SHOP,
        "invoice_number" to number,
        "issue_date" to issueDate,
        "service_date" to issueDate,
        "status" to status,
        "revenue_origin" to "MANUAL",
        "buyer_name" to "Käufer $number",
        "tax_inclusive_total" to total,
        "amount_due" to amountDue,
        "open_amount" to openAmount,
        "debtor_id" to debtorId,
        "bill_id" to billId,
        "created_at" to issueDate,
    )

    fun bill(
        id: Long,
        number: String,
        endTime: String = ts("2026-09-05T12:00"),
        amount: String = "10.00",
        training: Boolean = false,
        employeeId: String = DEVICE_EMPLOYEE,
    ) = insert(
        "bill",
        "id" to id,
        "bill_number" to number,
        "bill_amount" to amount,
        "paid_amount" to amount,
        "start_time" to endTime,
        "end_time" to endTime,
        "is_training" to training,
        "employee_id" to employeeId,
    )

    fun billVat(
        id: Long,
        billId: Long,
        vatAmount: String,
    ) = insert("bill_vat_detail", "id" to id, "bill_id" to billId, "vat_amount" to vatAmount)

    fun cashBook(
        id: Long,
        name: String,
        shopId: Long = SHOP,
    ) = insert(
        "cash_book",
        "id" to id,
        "shop_id" to shopId,
        "name" to name,
        "is_fiscal" to true,
        "datev_account" to "1000",
        "created_at" to ts("2026-09-01T08:00"),
    )

    fun kassenbuch(
        id: Long,
        belegNr: String,
        total: String,
        cashBookId: Long,
        createdAt: String = ts("2026-09-05T12:00"),
        shopId: Long = SHOP,
    ) = insert(
        "kassenbuch_header",
        "id" to id,
        "shop_id" to shopId,
        "cash_book_id" to cashBookId,
        "entry_type" to "EINNAHME",
        "beleg_nr" to belegNr,
        "beleg_datum" to "05.09.2026",
        "belegtext" to "Beleg $belegNr",
        "total_amount" to total,
        "current_balance" to total,
        "created_at" to createdAt,
    )

    fun kassenbuchLine(
        id: Long,
        headerId: Long,
        lineNumber: Long,
        amount: String,
    ) = insert("kassenbuch_line_item", "id" to id, "header_id" to headerId, "line_number" to lineNumber, "vorz_betrag" to amount)

    fun category(
        id: Long,
        name: String,
    ) = insert("product_category", "id" to id, "name" to name, "sort_position" to "1", "updated_at" to ts("2026-09-01T08:00"))

    fun product(
        id: Long,
        number: String,
        name: String,
        price: String,
        categoryId: Long,
    ) = insert(
        "product",
        "id" to id,
        "product_number" to number,
        "name" to name,
        "price" to price,
        "category_id" to categoryId,
        "product_type" to "FOOD",
        "updated_at" to ts("2026-09-01T08:00"),
    )

    fun voucher(
        id: Long,
        number: String,
        original: String,
        remaining: String,
        createdAt: String = ts("2026-09-03T09:00"),
    ) = insert(
        "voucher",
        "id" to id,
        "voucher_number" to number,
        "original_value" to original,
        "remaining_value" to remaining,
        "created_at" to createdAt,
    )

    fun employee(
        id: String,
        username: String,
        number: String,
        role: String = "CASHIER",
        createdAt: String = ts("2026-09-01T08:00"),
    ) = insert(
        "employees",
        "employee_id" to id,
        "username" to username,
        "employee_number" to number,
        "role" to role,
        "created_at" to createdAt,
        "updated_at" to createdAt,
    )

    fun employeeInfo(
        id: Long,
        employeeId: String,
        firstName: String,
        lastName: String,
    ) = insert(
        "employee_info",
        "employee_info_id" to id,
        "employee_id" to employeeId,
        "first_name" to firstName,
        "last_name" to lastName,
        "created_at" to ts("2026-09-01T08:00"),
        "updated_at" to ts("2026-09-01T08:00"),
    )

    private fun fill(column: ColumnShape): Any {
        literalDefault(column)?.let { return it }
        val n = filler++
        return when (column.family) {
            "integer" -> n
            "decimal" -> "0"
            "boolean" -> false
            "timestamp", "timestamptz" -> ts("2026-01-01T00:00")
            "date" -> "2026-01-01"
            "uuid" -> uuid(n)
            "json" -> "{}"
            "text" -> "f$n"
            else -> error("No fixture value for a NOT NULL ${column.family} column '${column.name}'")
        }
    }

    /** A plain literal default (`'EMPLOYEE'`, `true`, `0`), never an expression such as `now()`. */
    private fun literalDefault(column: ColumnShape): Any? {
        val default = column.default?.takeUnless { it.contains('(') } ?: return null
        return when (column.family) {
            "boolean" -> default.toBooleanStrictOrNull()
            "integer" -> default.toLongOrNull()
            "decimal", "text" -> default
            else -> null
        }
    }

    companion object {
        const val SHOP = 1L
        const val OTHER_SHOP = 2L

        /** Far above every explicit id a fixture gives, so a filled unique value never collides with one. */
        private const val FILLER_START = 1_000_000L

        /** The employee every fixture bill is booked by unless a test names one. */
        val DEVICE_EMPLOYEE = uuid(999)

        /** `2026-09-01T08:00` as the adapter stores it: fixed width, six fraction digits. */
        fun ts(iso: String): String = LocalDateTimeTextAdapter.encode(LocalDateTime.parse(iso))

        /** A deterministic lower-case uuid. */
        fun uuid(n: Long): String = "00000000-0000-0000-0000-" + n.toString(16).padStart(12, '0')
    }
}
