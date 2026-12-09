package org.example.project.db.sqlite

import java.sql.Connection
import java.sql.Driver
import java.sql.DriverPropertyInfo
import java.util.Properties
import java.util.logging.Logger

/**
 * A JDBC driver for the URL prefix [PREFIX] that opens a plain sqlite-jdbc connection and installs
 * [UnicodeLowerFunction] on it. [PooledSqliteDriver] opens its connections through
 * `DriverManager.getConnection`, so the one place every connection passes through is the driver the URL selects.
 */
internal class UnicodeSqliteJdbcDriver : Driver {
    private val delegate = org.sqlite.JDBC()

    override fun acceptsURL(url: String?): Boolean = url?.startsWith(PREFIX) == true

    override fun connect(
        url: String?,
        info: Properties?,
    ): Connection? {
        if (!acceptsURL(url)) return null
        val connection = delegate.connect(PLAIN_PREFIX + url!!.removePrefix(PREFIX), info) ?: return null
        try {
            UnicodeLowerFunction.install(connection)
        } catch (e: Exception) {
            connection.close()
            throw e
        }
        return connection
    }

    override fun getPropertyInfo(
        url: String?,
        info: Properties?,
    ): Array<DriverPropertyInfo> = delegate.getPropertyInfo(PLAIN_PREFIX + url.orEmpty().removePrefix(PREFIX), info)

    override fun getMajorVersion(): Int = delegate.majorVersion

    override fun getMinorVersion(): Int = delegate.minorVersion

    override fun jdbcCompliant(): Boolean = delegate.jdbcCompliant()

    override fun getParentLogger(): Logger = delegate.parentLogger

    companion object {
        const val PREFIX = "jdbc:sqlite-unicode:"
        private const val PLAIN_PREFIX = "jdbc:sqlite:"
    }
}
