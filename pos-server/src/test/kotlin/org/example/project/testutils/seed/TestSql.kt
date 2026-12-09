package org.example.project.testutils.seed

import kotlinx.datetime.toJavaLocalDate
import kotlinx.datetime.toJavaLocalDateTime
import org.example.project.db.EngineKind
import java.sql.PreparedStatement
import java.sql.ResultSet
import javax.sql.DataSource

/**
 * Plain JDBC reads over a test database ([org.example.project.testutils.TestDbHandle.dataSource]), for what a test
 * asserts or dumps and no production read answers: counts, a column of the rows a scenario left, an id it needs.
 * Each call takes its own connection and sees what is committed. Read-only by convention; writes go through the
 * repositories ([TestSeed]) or, where none can write the row, [TestRowWriter].
 *
 * A parameter is bound with `setObject`, a `kotlinx.datetime` value converted to its `java.time` twin first.
 */
class TestSql(
    private val dataSource: DataSource,
) {
    /** The engine behind [dataSource], read from its JDBC URL (a `jdbc:sqlite:` file is SQLite, anything else Postgres). */
    val engineKind: EngineKind by lazy {
        dataSource.connection.use { if (it.metaData.url.startsWith("jdbc:sqlite:")) EngineKind.SQLITE else EngineKind.POSTGRES }
    }

    /** Every row of [sql], column label (lower case) → `getObject` value. */
    fun rows(
        sql: String,
        vararg params: Any?,
    ): List<Map<String, Any?>> =
        query(sql, params) { rs ->
            val meta = rs.metaData
            buildList {
                while (rs.next()) add((1..meta.columnCount).associate { meta.getColumnLabel(it).lowercase() to rs.getObject(it) })
            }
        }

    /** The first column of every row of [sql], as `getString`. */
    fun strings(
        sql: String,
        vararg params: Any?,
    ): List<String?> = query(sql, params) { rs -> buildList { while (rs.next()) add(rs.getString(1)) } }

    /** The first column of every row of [sql], as `getLong`. */
    fun longs(
        sql: String,
        vararg params: Any?,
    ): List<Long> = query(sql, params) { rs -> buildList { while (rs.next()) add(rs.getLong(1)) } }

    /** The one long [sql] answers (a count, an id); fails on no row or more than one. */
    fun long(
        sql: String,
        vararg params: Any?,
    ): Long = longs(sql, *params).single()

    /** The one string [sql] answers; fails on no row or more than one. */
    fun string(
        sql: String,
        vararg params: Any?,
    ): String? = strings(sql, *params).single()

    /** [read] over the result of [sql]; for a reader that needs the `ResultSet` itself (its metadata, its types). */
    fun <T> query(
        sql: String,
        params: Array<out Any?>,
        read: (ResultSet) -> T,
    ): T =
        dataSource.connection.use { connection ->
            connection.prepareStatement(sql).use { statement ->
                params.forEachIndexed { index, value -> statement.bind(index + 1, value) }
                statement.executeQuery().use(read)
            }
        }

    private fun PreparedStatement.bind(
        index: Int,
        value: Any?,
    ) {
        when (value) {
            is kotlinx.datetime.LocalDateTime -> setObject(index, value.toJavaLocalDateTime())
            is kotlinx.datetime.LocalDate -> setObject(index, value.toJavaLocalDate())
            is Enum<*> -> setString(index, value.name)
            is Boolean -> setInt(index, if (value) 1 else 0)
            else -> setObject(index, value)
        }
    }
}
