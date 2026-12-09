package org.example.project.testutils.seed.races

import com.zaxxer.hikari.HikariDataSource
import org.example.project.testutils.TestDbHandle
import java.sql.Connection
import java.sql.DriverManager

/**
 * Unpooled connections to one test's `TestDb` database, for the race harness (step 5 S4o): a side transaction holding a
 * lock, an observer polling `pg_locks`/`pg_stat_activity`, a statement committed on its own. They are opened straight
 * from the pool's JDBC URL, never from the pool itself, so a race cannot starve the engine's four pooled connections
 * and the harness never takes part in an engine transaction. The twin of what the old Postgres test helper gave the retired
 * harness (a URL, read per call).
 */
class RaceDatabase(
    private val db: TestDbHandle,
) {
    private val url: String = db.dataSource.connection.use { it.metaData.url }

    /** A new connection to this test's database as the superuser; the caller closes it. */
    fun connect(): Connection = DriverManager.getConnection(url, "postgres", "postgres")

    /**
     * Sets `lock_timeout` to [LOCK_TIMEOUT_MS] on the database and drops the pool's idle connections, so every session
     * opened from now on (the engine's writers included) carries it. Far longer than any wait a case expects, so it
     * changes no outcome; it only turns a lock wait that would never end (a mutation, a broken case) into an error.
     */
    fun boundLockWaits() {
        connect().use { c ->
            val name = c.createStatement().use { st -> st.executeQuery("SELECT current_database()").use { rs -> rs.next().let { rs.getString(1) } } }
            c.createStatement().use { it.execute("ALTER DATABASE \"$name\" SET lock_timeout = '${LOCK_TIMEOUT_MS}ms'") }
        }
        evictPooledConnections()
    }

    /** Closes the pool's idle connections now and its busy ones when they are returned; the next query reconnects. */
    fun evictPooledConnections() {
        (db.dataSource as HikariDataSource).hikariPoolMXBean?.softEvictConnections()
    }

    /** A statement run on a connection of its own and committed. */
    fun execute(sql: String) {
        connect().use { c -> c.createStatement().use { it.execute(sql) } }
    }

    /** The current transaction id of [connection], as text castable to `xid` (what `pg_locks.transactionid` holds). */
    fun xidOf(connection: Connection): String =
        connection.createStatement().use { st -> st.executeQuery("SELECT pg_current_xact_id()::xid::text").use { rs -> rs.next().let { rs.getString(1) } } }

    companion object {
        /** The `lock_timeout` [boundLockWaits] sets: longer than every wait a case expects. */
        const val LOCK_TIMEOUT_MS = 60_000L
    }
}
