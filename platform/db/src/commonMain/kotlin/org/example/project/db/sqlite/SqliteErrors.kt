package org.example.project.db.sqlite

import org.example.project.db.DbErrorKind
import org.example.project.db.DbErrors
import org.example.project.db.UniqueKey

/**
 * Classifies SQLite failures by message along the cause chain, which works for both the xerial JDBC
 * driver and Android's SQLiteException:
 * `UNIQUE constraint failed: <table>.<col>[, <table>.<col>]` and `FOREIGN KEY constraint failed`.
 */
class SqliteErrors : DbErrors {
    override fun kindOf(error: Throwable): DbErrorKind {
        val messages = messagesOf(error)
        return when {
            messages.any { UNIQUE_PREFIX in it } -> DbErrorKind.UNIQUE_VIOLATION
            messages.any { FOREIGN_KEY_MESSAGE in it } -> DbErrorKind.FOREIGN_KEY_VIOLATION
            messages.any { "SQLITE_BUSY" in it || "database is locked" in it } -> DbErrorKind.BUSY
            else -> DbErrorKind.OTHER
        }
    }

    override fun violates(
        error: Throwable,
        key: UniqueKey,
    ): Boolean {
        val expected = key.columns.map { "${key.table}.$it" }.toSet()
        return messagesOf(error).any { message ->
            val start = message.indexOf(UNIQUE_PREFIX)
            if (start < 0) return@any false
            val reported =
                message
                    .substring(start + UNIQUE_PREFIX.length)
                    .lineSequence()
                    .first()
                    .replace(ANDROID_CODE_SUFFIX, "")
                    .split(',')
                    .map { it.trim().trimEnd(')', ']') }
                    .toSet()
            reported == expected
        }
    }

    private fun messagesOf(error: Throwable): List<String> =
        generateSequence(error) { it.cause?.takeIf { cause -> cause !== it } }
            .take(MAX_CAUSE_DEPTH)
            .mapNotNull { it.message }
            .toList()

    private companion object {
        const val UNIQUE_PREFIX = "UNIQUE constraint failed: "
        const val FOREIGN_KEY_MESSAGE = "FOREIGN KEY constraint failed"
        const val MAX_CAUSE_DEPTH = 16

        /** Android appends ` (code 2067 SQLITE_CONSTRAINT_UNIQUE)` to the column list. */
        val ANDROID_CODE_SUFFIX = Regex("""\s*\(code [^)]*\)\s*$""")
    }
}
