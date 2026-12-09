package org.example.project.db.postgres

import org.example.project.db.DbErrorKind
import org.example.project.db.DbErrors
import org.example.project.db.UniqueKey
import java.sql.SQLException

/** Classifies PostgreSQL failures by SQLState along the cause chain (it also still recognises H2's codes). */
object PostgresErrors : DbErrors {
    private const val UNIQUE_VIOLATION = "23505"

    /** 23503 is PostgreSQL's FK violation; H2 uses 23506 for a missing parent and 23503 for existing children. */
    private val FOREIGN_KEY_STATES = setOf("23503", "23506")

    /**
     * Serialization failure and deadlock detected; H2's 90131 "concurrent update" is its serialization failure.
     */
    private val SERIALIZATION_STATES = setOf("40001", "40P01", "90131")

    /** Lock not available. */
    private val BUSY_STATES = setOf("55P03")
    private const val MAX_CAUSE_DEPTH = 16

    override fun kindOf(error: Throwable): DbErrorKind {
        val states = sqlExceptions(error).mapNotNull { it.sqlState }
        return when {
            UNIQUE_VIOLATION in states -> DbErrorKind.UNIQUE_VIOLATION
            states.any { it in FOREIGN_KEY_STATES } -> DbErrorKind.FOREIGN_KEY_VIOLATION
            states.any { it in SERIALIZATION_STATES } -> DbErrorKind.SERIALIZATION_FAILURE
            states.any { it in BUSY_STATES } -> DbErrorKind.BUSY
            else -> DbErrorKind.OTHER
        }
    }

    /** True for a unique violation whose constraint name equals [UniqueKey.constraint], ignoring case. */
    override fun violates(
        error: Throwable,
        key: UniqueKey,
    ): Boolean =
        sqlExceptions(error).any { sql ->
            sql.sqlState == UNIQUE_VIOLATION &&
                (constraintOf(sql)?.equals(key.constraint, ignoreCase = true) ?: messageNames(sql, key))
        }

    private fun constraintOf(error: SQLException): String? = (error as? org.postgresql.util.PSQLException)?.serverErrorMessage?.constraint

    /** H2 and other drivers carry the constraint name only in the message text. */
    private fun messageNames(
        error: SQLException,
        key: UniqueKey,
    ): Boolean = error.message?.contains(key.constraint, ignoreCase = true) == true

    private fun sqlExceptions(error: Throwable): List<SQLException> =
        generateSequence(error) { it.cause?.takeIf { cause -> cause !== it } }
            .take(MAX_CAUSE_DEPTH)
            .filterIsInstance<SQLException>()
            .toList()
}
