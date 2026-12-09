package org.example.project.database

import java.io.File

/** JDBC URLs for opening a SQLite file read-only, with the path escaped as a SQLite URI requires. */
object SqliteReadOnlyUri {
    /**
     * `jdbc:sqlite:file:<escaped path>?mode=ro` (plus [extra] query parameters, each starting with `&`). In a SQLite
     * URI path `%`, `?` and `#` are special, so they are percent-encoded; a space is accepted as it is.
     */
    fun of(
        file: File,
        extra: String = "",
    ): String {
        val escaped =
            file.absolutePath
                .replace("%", "%25")
                .replace("?", "%3f")
                .replace("#", "%23")
        return "jdbc:sqlite:file:$escaped?mode=ro$extra"
    }
}
