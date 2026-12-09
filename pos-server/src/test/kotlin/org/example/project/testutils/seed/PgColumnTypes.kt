package org.example.project.testutils.seed

/**
 * The PostgreSQL type of every `table.column`, read from the fresh-install schema snapshot (`type=bool`,
 * `type=timestamp`, ...). The fiscal row goldens spell values the way PostgreSQL's `getString` does, so a dump on SQLite,
 * whose columns are all `TEXT`/`INTEGER`, asks this catalog what the Postgres column was.
 */
object PgColumnTypes {
    private val COLUMN = Regex("""^column (\w+)\.(\w+) type=(\w+) """)

    private val types: Map<String, String> by lazy {
        val resource =
            requireNotNull(PgColumnTypes::class.java.classLoader.getResourceAsStream("fresh-install-schema.pg.snapshot.txt")) {
                "fresh-install-schema.pg.snapshot.txt missing from the test classpath"
            }
        resource.bufferedReader().useLines { lines ->
            lines
                .mapNotNull { COLUMN.find(it) }
                .associate { "${it.groupValues[1]}.${it.groupValues[2]}" to it.groupValues[3] }
        }
    }

    /** The Postgres type name (`bool`, `timestamp`, `int8`, ...) of [table].[column]; fails for an unknown column. */
    fun of(
        table: String,
        column: String,
    ): String = requireNotNull(types["$table.$column"]) { "no Postgres column $table.$column in the schema snapshot" }
}
