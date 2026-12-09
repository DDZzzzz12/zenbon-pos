package org.example.project.testutils

import java.io.PrintWriter
import java.sql.Connection
import java.sql.DriverManager
import java.sql.SQLFeatureNotSupportedException
import java.util.Properties
import java.util.logging.Logger
import javax.sql.DataSource

/**
 * Plain JDBC connections to a SQLite file, with the pragmas of `SqliteDrivers.openFile` (foreign keys, WAL, busy
 * timeout). A `DriverManager` source because the xerial driver is a runtime, not a compile, dependency of this module.
 */
internal class SqliteFileDataSource(
    path: String,
) : DataSource {
    private val url = "jdbc:sqlite:$path"

    override fun getConnection(): Connection =
        DriverManager.getConnection(
            url,
            Properties().apply {
                setProperty("foreign_keys", "true")
                setProperty("journal_mode", "WAL")
                setProperty("busy_timeout", "5000")
            },
        )

    override fun getConnection(
        username: String?,
        password: String?,
    ): Connection = getConnection()

    override fun getLogWriter(): PrintWriter? = null

    override fun setLogWriter(out: PrintWriter?) = Unit

    override fun setLoginTimeout(seconds: Int) = Unit

    override fun getLoginTimeout(): Int = 0

    override fun getParentLogger(): Logger = throw SQLFeatureNotSupportedException()

    override fun <T : Any?> unwrap(iface: Class<T>): T = throw SQLFeatureNotSupportedException()

    override fun isWrapperFor(iface: Class<*>?): Boolean = false
}
