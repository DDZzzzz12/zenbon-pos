package org.example.project.db.testing

object SchemaParity {
    /**
     * [sqliteFamilies] maps `"table.column"` to its logical family (`uuid`, `json`, `date`, `decimal`,
     * `timestamp` and `timestamptz` on a SQLite TEXT column, `boolean` on an INTEGER one; an override on any
     * other declared type fails naming the column); unmapped SQLite columns keep the family derived from
     * their declared type (`float` comes from a declared `REAL` and needs no override; an override to it is
     * refused as an unknown family). Tables in [stubTables] may carry extra Postgres columns and unique sets.
     */
    fun assertMatches(
        sqlite: List<TableShape>,
        postgres: List<TableShape>,
        sqliteFamilies: Map<String, String>,
        stubTables: Set<String> = emptySet(),
    ) {
        val pgByName = postgres.associateBy { it.name }
        val diffs = mutableListOf<String>()
        for (table in sqlite) {
            val pg = pgByName[table.name]
            if (pg == null) {
                diffs += "table ${table.name}: missing in Postgres"
                continue
            }
            diffs += compareColumns(table, pg, sqliteFamilies, table.name in stubTables)
            // A stub carries only some of production's columns, so production may have more unique sets.
            val uniquesMatch =
                if (table.name in stubTables) pg.uniqueColumnSets.containsAll(table.uniqueColumnSets) else table.uniqueColumnSets == pg.uniqueColumnSets
            if (!uniquesMatch) {
                diffs += "table ${table.name}: unique sets differ: sqlite=${table.uniqueColumnSets} postgres=${pg.uniqueColumnSets}"
            }
        }
        if (diffs.isNotEmpty()) throw AssertionError("Schema parity violated:\n" + diffs.joinToString("\n") { " - $it" })
    }

    private fun compareColumns(
        sqlite: TableShape,
        pg: TableShape,
        sqliteFamilies: Map<String, String>,
        stub: Boolean,
    ): List<String> {
        val diffs = mutableListOf<String>()
        val pgCols = pg.columns.associateBy { it.name }
        for (col in sqlite.columns) {
            val id = "${sqlite.name}.${col.name}"
            val other = pgCols[col.name]
            if (other == null) {
                diffs += "$id: missing in Postgres"
                continue
            }
            val override = sqliteFamilies[id]
            if (override != null) overrideStorageDiff(id, override, col.declaredType)?.let { diffs += it }
            val family = override ?: col.family
            if (family != other.family) diffs += "$id: family sqlite=$family postgres=${other.family}"
            if (col.nullable != other.nullable) diffs += "$id: nullable sqlite=${col.nullable} postgres=${other.nullable}"
            if (!defaultsMatch(family, col.default, other.default)) {
                diffs += "$id: default sqlite=${col.default} postgres=${other.default}"
            }
        }
        if (!stub) {
            val sqliteNames = sqlite.columns.map { it.name }.toSet()
            pg.columns.filter { it.name !in sqliteNames }.forEach { diffs += "${sqlite.name}.${it.name}: extra in Postgres" }
        }
        return diffs
    }

    private fun defaultsMatch(
        family: String,
        sqlite: String?,
        postgres: String?,
    ): Boolean {
        if (sqlite == null || postgres == null) return sqlite == postgres
        return when (family) {
            "boolean" -> normalizeBoolean(sqlite) == normalizeBoolean(postgres)
            "decimal", "float" -> decimalEquals(sqlite, postgres)
            "text" -> sqlite == postgres
            "timestamp", "timestamptz" -> currentTimeDefaultsMatch(zoned = family == "timestamptz", sqlite = sqlite, postgres = postgres)
            else -> sqlite.equals(postgres, ignoreCase = true)
        }
    }

    /**
     * The current time has no common spelling. Postgres keeps `now()` or `CURRENT_TIMESTAMP` as written.
     * SQLite cannot spell `now()`, and what it stores must be exactly the text the column's adapter writes
     * (six fraction digits, `T` separator), because SQLite compares timestamps as text and text order is
     * time order only within one fixed-width form. So a SQLite current-time default matches only in its
     * canonical spelling:
     * - `timestamp` (LocalDateTimeTextAdapter): `strftime('%Y-%m-%dT%H:%M:%f', 'now') || '000'`
     * - `timestamptz` (InstantTextAdapter): `strftime('%Y-%m-%dT%H:%M:%f', 'now') || '000Z'`
     *
     * (`%f` is seconds with three fraction digits; `|| '000'` pads them to six.) Every other current-time
     * spelling (`CURRENT_TIMESTAMP`, `datetime('now')`, a bare `strftime`, the other family's form) is
     * refused against a Postgres current time; any non-time default compares as written.
     */
    private fun currentTimeDefaultsMatch(
        zoned: Boolean,
        sqlite: String,
        postgres: String,
    ): Boolean {
        val pgNow = postgres.trim().lowercase().replace(" ", "") in POSTGRES_NOW
        val canonical = canonicalNowSuffix(sqlite)?.let { suffix -> suffix == if (zoned) "000Z" else "000" } ?: false
        val sqliteSpellsNow = canonical || canonicalNowSuffix(sqlite) != null || mentionsNow(sqlite)
        return if (pgNow || sqliteSpellsNow) pgNow && canonical else sqlite.trim().equals(postgres.trim(), ignoreCase = true)
    }

    /** The padding literal (`000` or `000Z`) of a canonical current-time default, or null for anything else. */
    private fun canonicalNowSuffix(value: String): String? = CANONICAL_NOW.matchEntire(stripOuterParens(value))?.groupValues?.get(1)

    /** Whether [value] is some SQLite spelling of the current time (canonical or not). */
    private fun mentionsNow(value: String): Boolean {
        val compact = value.lowercase().replace(" ", "")
        return "'now'" in compact || "current_timestamp" in compact
    }

    /**
     * [value] trimmed, with every pair of parentheses that encloses the whole expression removed. A pair
     * is removed only when the opening parenthesis closes at the very end, so `(a) || (b)` stays intact.
     */
    private fun stripOuterParens(value: String): String {
        var current = value.trim()
        while (current.startsWith("(") && closingParenOf(current) == current.length - 1) {
            current = current.removeSurrounding("(", ")").trim()
        }
        return current
    }

    /** Index of the parenthesis closing the one at index 0, ignoring parentheses inside `'...'` literals. */
    private fun closingParenOf(text: String): Int {
        var depth = 0
        var inLiteral = false
        text.forEachIndexed { i, c ->
            when {
                c == '\'' -> inLiteral = !inLiteral
                inLiteral -> Unit
                c == '(' -> depth++
                c == ')' -> if (--depth == 0) return i
            }
        }
        return -1
    }

    private val POSTGRES_NOW = setOf("now()", "current_timestamp")
    private val CANONICAL_NOW =
        Regex("""(?i:strftime)\s*\(\s*'%Y-%m-%dT%H:%M:%f'\s*,\s*'now'\s*\)\s*\|\|\s*'(000Z?)'""")

    /**
     * An override of a column's family must fit how SQLite stores it: the TEXT-stored families
     * ([TEXT_FAMILIES]) need a column declared `TEXT`, `boolean` one declared `INTEGER`. A mismatch would
     * otherwise pass the family comparison while the adapter reads the wrong storage class.
     */
    private fun overrideStorageDiff(
        id: String,
        family: String,
        declaredType: String?,
    ): String? {
        val required =
            when (family) {
                in TEXT_FAMILIES -> "TEXT"
                "boolean" -> "INTEGER"
                else -> return "$id: override to unknown family $family"
            }
        return if (declaredType?.trim()?.uppercase() == required) {
            null
        } else {
            "$id: family override $family needs SQLite type $required, declared ${declaredType ?: "none"}"
        }
    }

    private val TEXT_FAMILIES = setOf("uuid", "json", "timestamp", "timestamptz", "date", "decimal")

    private fun normalizeBoolean(value: String): String =
        when (value.trim().lowercase()) {
            "1", "true" -> "true"
            "0", "false" -> "false"
            else -> value.trim().lowercase()
        }

    private fun decimalEquals(
        a: String,
        b: String,
    ): Boolean {
        val x = a.trim('\'').toBigDecimalOrNull()
        val y = b.trim('\'').toBigDecimalOrNull()
        return if (x != null && y != null) x.compareTo(y) == 0 else a == b
    }
}
