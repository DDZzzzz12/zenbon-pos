package org.example.project.testutils.seed.accounting

import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.toKotlinLocalDate
import kotlinx.datetime.toKotlinLocalDateTime
import java.math.BigDecimal
import java.util.UUID
import kotlin.properties.ReadWriteProperty
import kotlin.reflect.KProperty

/**
 * The TestDb twin of `testutils.TestRow` (step 5 S4i): a test-only bag of column values for one row of [table], with
 * the deleted accounting entities' property names, so the accounting fixtures read as before. Not an entity: no
 * identity map, no lazy write-back, no references (a reference is its id column, a `Long`).
 *
 * As the receiver of a [DbRowTable.insert] / [DbRowTable.update] block it collects the columns the block sets; as the
 * result of a read it is an immutable snapshot (setting a property throws). Each property names its column explicitly.
 */
abstract class DbRow(
    private val table: String,
) {
    private val values = LinkedHashMap<String, Any?>()
    private var snapshot = false
    private var pending: LinkedHashMap<String, Any?>? = null
    internal var source: DbRowTable<*>? = null

    /** The tables this snapshot was read through, for derived reads of related rows. */
    protected val tables: AccountingTables get() = checkNotNull(source) { "$table: an unsaved row has no tables" }.owner

    val id: Long
        get() {
            check(snapshot) { "$table: an unsaved row has no id" }
            return (values.getValue("id") as Number).toLong()
        }

    protected fun text(column: String): ReadWriteProperty<DbRow, String?> = column(column) { it as String? }

    protected fun requiredText(column: String): ReadWriteProperty<DbRow, String> = column(column) { it as String }

    protected fun long(column: String): ReadWriteProperty<DbRow, Long?> = column(column) { (it as Number?)?.toLong() }

    protected fun requiredLong(column: String): ReadWriteProperty<DbRow, Long> = column(column) { (it as Number).toLong() }

    protected fun int(column: String): ReadWriteProperty<DbRow, Int?> = column(column) { (it as Number?)?.toInt() }

    protected fun requiredInt(column: String): ReadWriteProperty<DbRow, Int> = column(column) { (it as Number).toInt() }

    protected fun decimal(column: String): ReadWriteProperty<DbRow, BigDecimal?> =
        column(column) { it?.let { v -> v as? BigDecimal ?: BigDecimal(v.toString()) } }

    protected fun requiredDecimal(column: String): ReadWriteProperty<DbRow, BigDecimal> =
        column(column) {
            it.let { v ->
                v as? BigDecimal
                    ?: BigDecimal(v.toString())
            }
        }

    protected fun bool(column: String): ReadWriteProperty<DbRow, Boolean> = column(column) { if (it is Boolean) it else (it as Number).toLong() != 0L }

    protected fun uuid(column: String): ReadWriteProperty<DbRow, UUID?> = column(column) { it?.let { v -> v as? UUID ?: UUID.fromString(v.toString()) } }

    protected fun dateTime(column: String): ReadWriteProperty<DbRow, LocalDateTime?> = column(column) { toDateTime(it) }

    protected fun requiredDateTime(column: String): ReadWriteProperty<DbRow, LocalDateTime> = column(column) { checkNotNull(toDateTime(it)) }

    /** An enum column, stored as its name. */
    protected fun <E : Enum<E>> enumOf(
        column: String,
        parse: (String) -> E,
    ): ReadWriteProperty<DbRow, E> =
        column(column) {
            @Suppress("UNCHECKED_CAST")
            if (it is Enum<*>) it as E else parse(it as String)
        }

    protected fun date(column: String): ReadWriteProperty<DbRow, LocalDate?> =
        column(column) {
            when (it) {
                null -> null
                is LocalDate -> it
                is java.sql.Date -> it.toLocalDate().toKotlinLocalDate()
                else -> LocalDate.parse(it.toString())
            }
        }

    private fun <T> column(
        column: String,
        read: (Any?) -> T,
    ): ReadWriteProperty<DbRow, T> =
        object : ReadWriteProperty<DbRow, T> {
            override fun getValue(
                thisRef: DbRow,
                property: KProperty<*>,
            ): T {
                check(column in values) { "$table.$column was not set" }
                return read(values[column])
            }

            override fun setValue(
                thisRef: DbRow,
                property: KProperty<*>,
                value: T,
            ) {
                pending?.let { changes ->
                    changes[column] = value
                    return
                }
                check(!snapshot) { "$table.$column: a read row is a snapshot; change it through its table's update" }
                values[column] = value
            }
        }

    /** Two snapshots are equal when they are of the same row. */
    override fun equals(other: Any?): Boolean = other is DbRow && other::class == this::class && other.snapshot && snapshot && other.id == id

    override fun hashCode(): Int = if (snapshot) id.hashCode() else System.identityHashCode(this)

    override fun toString(): String = "${this::class.simpleName}(id=${if (snapshot) id else "unsaved"})"

    internal fun sent(): List<Pair<String, Any?>> = values.toList()

    internal fun load(
        stored: Map<String, Any?>,
        overrides: Map<String, Any?> = emptyMap(),
    ) {
        values.clear()
        values.putAll(stored)
        values.putAll(overrides)
        snapshot = true
    }

    /** Collects the columns [block] sets on this snapshot, for [DbRowTable.update]. */
    internal fun collect(block: () -> Unit): List<Pair<String, Any?>> {
        check(snapshot) { "$table: an unsaved row is changed through its insert block" }
        val changes = LinkedHashMap<String, Any?>()
        pending = changes
        try {
            block()
        } finally {
            pending = null
        }
        return changes.toList()
    }

    private fun toDateTime(value: Any?): LocalDateTime? =
        when (value) {
            null -> null
            is LocalDateTime -> value
            is java.sql.Timestamp -> value.toLocalDateTime().toKotlinLocalDateTime()
            is java.time.LocalDateTime -> value.toKotlinLocalDateTime()
            else -> LocalDateTime.parse(value.toString())
        }
}
