package org.example.project.database

import org.slf4j.LoggerFactory
import javax.sql.DataSource

/**
 * Compares a live database's schema with the baseline snapshot ([RESOURCE], generated from a fresh install at the current
 * schema version) and reports what differs. **Report only** (user decision 2026-11-22): it logs, stores the result in
 * [DriftReportHolder] for `/health`, and never blocks boot and never writes to the database.
 *
 * Why it exists: before step 5 S6, boot ran `SchemaUtils.create`, the cross-area foreign-key reconciler and the
 * declared-index reconciler, so a missing table or index healed itself. They are gone; an install that lacks something
 * the baseline has is now visible here instead of silently failing later.
 *
 * Both sides are [SchemaFingerprint] lines, which exclude Flyway's history table and each column's ordinal position. A
 * difference of one object is reported once: a table that is missing or extra swallows its columns, constraints and
 * indexes, and an index that backs a constraint is reported as the constraint.
 *
 * Not called at boot yet (step 5 S6 T8 wires it for an existing install).
 */
object SchemaDriftCheck {
    /** Classpath location of the snapshot. */
    const val RESOURCE: String = "db/baseline/postgres-baseline.schema.txt"

    private val logger = LoggerFactory.getLogger(SchemaDriftCheck::class.java)

    /**
     * Fingerprints [dataSource], diffs it against the snapshot, logs one WARN per kind plus a summary, stores the report
     * in [DriftReportHolder] and returns it. Never throws: a failure to read either side is a report with
     * [DriftReport.failure] set.
     */
    fun run(dataSource: DataSource): DriftReport {
        val report =
            try {
                diff(expected = snapshotLines(), actual = SchemaFingerprint.lines(dataSource))
            } catch (e: Exception) {
                logger.error("Schema drift check could not run", e)
                DriftReport(emptyList(), failure = e.message ?: e::class.simpleName)
            }
        log(report)
        DriftReportHolder.set(report)
        return report
    }

    /** The snapshot's fingerprint lines (header and blank lines dropped). */
    fun snapshotLines(): List<String> = snapshotLinesOf(snapshotText())

    /** The whole snapshot file. */
    fun snapshotText(): String =
        checkNotNull(SchemaDriftCheck::class.java.classLoader.getResourceAsStream(RESOURCE)) { "$RESOURCE is not on the classpath" }
            .use { it.readBytes().decodeToString() }

    /** The fingerprint lines of [text], a snapshot file's content. */
    fun snapshotLinesOf(text: String): List<String> = text.lines().filter { it.isNotBlank() && !it.startsWith("--") }

    /** The snapshot file text for [fingerprint] lines at schema [version]. */
    fun snapshotFileText(
        version: Int,
        fingerprint: List<String>,
    ): String =
        "-- Schema snapshot of a fresh install (PostgresBaseline + baselineAtLatest) for SchemaDriftCheck. One " +
            "SchemaFingerprint line per object.\n" +
            "-- Regenerate with REGENERATE_BASELINE_SNAPSHOT=true (SchemaSnapshotGuardTest); never edit by hand.\n" +
            "${PostgresBaseline.VERSION_PREFIX}$version\n" +
            fingerprint.sorted().joinToString("\n", postfix = "\n")

    /** The differences between [expected] (the snapshot) and [actual] (a live schema), both [SchemaFingerprint] lines. */
    fun diff(
        expected: List<String>,
        actual: List<String>,
    ): DriftReport {
        val want = Schema.parse(expected)
        val have = Schema.parse(actual)
        val missingTables = want.tables - have.tables
        val extraTables = have.tables - want.tables
        val skipped = missingTables + extraTables
        val found = mutableListOf<SchemaDifference>()
        missingTables.sorted().forEach { found += SchemaDifference(DriftKind.MISSING_TABLE, it, "missing") }
        extraTables.sorted().forEach { found += SchemaDifference(DriftKind.EXTRA_TABLE, it, "extra") }
        found += columnDifferences(want, have, skipped)
        found += constraintDifferences(want, have, skipped)
        found += indexDifferences(want, have, skipped)
        return DriftReport(found)
    }

    private fun columnDifferences(
        want: Schema,
        have: Schema,
        skipped: Set<String>,
    ): List<SchemaDifference> =
        buildList {
            for (key in (want.columns.keys + have.columns.keys).sorted()) {
                if (key.substringBefore('.') in skipped) continue
                val expected = want.columns[key]
                val actual = have.columns[key]
                when {
                    actual == null -> add(SchemaDifference(DriftKind.MISSING_COLUMN, key, "missing"))
                    expected == null -> add(SchemaDifference(DriftKind.EXTRA_COLUMN, key, "extra"))
                    else -> addAll(columnChanges(key, expected, actual))
                }
            }
        }

    private fun columnChanges(
        key: String,
        expected: Column,
        actual: Column,
    ): List<SchemaDifference> =
        buildList {
            if (expected.shape != actual.shape) {
                add(SchemaDifference(DriftKind.COLUMN_TYPE, key, "expected ${expected.shape}, found ${actual.shape}"))
            }
            if (expected.nullable != actual.nullable) {
                add(SchemaDifference(DriftKind.COLUMN_NULLABILITY, key, "expected nullable=${expected.nullable}, found nullable=${actual.nullable}"))
            }
            if (expected.default != actual.default) {
                add(SchemaDifference(DriftKind.COLUMN_DEFAULT, key, "expected default ${expected.default}, found default ${actual.default}"))
            }
        }

    private fun constraintDifferences(
        want: Schema,
        have: Schema,
        skipped: Set<String>,
    ): List<SchemaDifference> =
        buildList {
            for (key in (want.constraints.keys + have.constraints.keys).sorted()) {
                if (key.substringBefore('.') in skipped) continue
                val expected = want.constraints[key]
                val actual = have.constraints[key]
                val kind = if ((expected ?: actual)!!.type == "f") DriftKind.FOREIGN_KEY else DriftKind.CONSTRAINT
                when {
                    actual == null -> add(SchemaDifference(kind, key, "missing: ${expected!!.definition}"))
                    expected == null -> add(SchemaDifference(kind, key, "extra: ${actual.definition}"))
                    expected != actual -> add(SchemaDifference(kind, key, "expected ${expected.describe()}, found ${actual.describe()}"))
                }
            }
        }

    private fun indexDifferences(
        want: Schema,
        have: Schema,
        skipped: Set<String>,
    ): List<SchemaDifference> {
        // An index that backs a constraint is the constraint's business (reported there), on either side.
        val constraintNames = (want.constraints.keys + have.constraints.keys).map { it.substringAfter('.') }.toSet()
        return buildList {
            for (name in (want.indexes.keys + have.indexes.keys).sorted()) {
                if (name in constraintNames) continue
                val expected = want.indexes[name]
                val actual = have.indexes[name]
                if (((expected ?: actual)!!).table in skipped) continue
                when {
                    actual == null -> add(SchemaDifference(DriftKind.INDEX, name, "missing: ${expected!!.definition}"))
                    expected == null -> add(SchemaDifference(DriftKind.INDEX, name, "extra: ${actual.definition}"))
                    expected != actual -> add(SchemaDifference(DriftKind.INDEX, name, "expected ${expected.definition}, found ${actual.definition}"))
                }
            }
        }
    }

    private fun log(report: DriftReport) {
        if (report.failure != null) {
            logger.warn("Schema drift check: could not compare the schema with the baseline snapshot ({})", report.failure)
            return
        }
        if (report.isClean) {
            logger.info("Schema drift check: the schema equals the baseline snapshot")
            return
        }
        report.byKind().forEach { (kind, differences) ->
            logger.warn("Schema drift: {} x {}: {}", differences.size, kind.label, differences.joinToString("; ") { it.text() })
        }
        logger.warn("Schema drift check: {} difference(s) from the baseline snapshot; the server does not repair them", report.count)
    }

    private class Column(
        val shape: String,
        val nullable: String,
        val default: String,
    )

    private data class Constraint(
        val type: String,
        val definition: String,
    ) {
        fun describe(): String = "type=$type $definition"
    }

    private data class Index(
        val table: String,
        val definition: String,
    )

    private class Schema(
        val columns: Map<String, Column>,
        val constraints: Map<String, Constraint>,
        val indexes: Map<String, Index>,
    ) {
        val tables: Set<String> = columns.keys.map { it.substringBefore('.') }.toSet()

        companion object {
            private val COLUMN = Regex("^column (\\S+) type=(.*) size=(.*) digits=(.*) nullable=(.*) default=(.*) autoinc=(.*)$")
            private val CONSTRAINT = Regex("^constraint (\\S+) type=(\\S+) def=(.*)$")
            private val INDEX = Regex("^indexdef (\\S+) (.*)$")
            private val INDEX_TABLE = Regex(" ON (?:ONLY )?(\\S+) ")

            fun parse(lines: List<String>): Schema {
                val columns = mutableMapOf<String, Column>()
                val constraints = mutableMapOf<String, Constraint>()
                val indexes = mutableMapOf<String, Index>()
                for (line in lines) {
                    COLUMN.matchEntire(line)?.let { m ->
                        val (key, type, size, digits, nullable, default, autoinc) = m.destructured
                        columns[key] = Column("$type($size,$digits) autoinc=$autoinc", nullable, default)
                    } ?: CONSTRAINT.matchEntire(line)?.let { m ->
                        constraints[m.groupValues[1]] = Constraint(m.groupValues[2], m.groupValues[3])
                    } ?: INDEX.matchEntire(line)?.let { m ->
                        val definition = m.groupValues[2]
                        indexes[m.groupValues[1]] = Index(INDEX_TABLE.find(definition)?.groupValues?.get(1) ?: "", definition)
                    }
                }
                return Schema(columns, constraints, indexes)
            }
        }
    }
}
