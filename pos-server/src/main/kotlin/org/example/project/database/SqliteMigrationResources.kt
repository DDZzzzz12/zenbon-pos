package org.example.project.database

import org.example.project.db.sqlite.SqliteMigrationStep
import java.io.File
import java.net.JarURLConnection

/**
 * Loads the SQLite upgrade steps, `db/sqlite-migration/V{N}__{description}.sql`, from the classpath: one file per
 * Flyway version above [InstallationSqliteSchema.BASELINE_VERSION]. A file holding only comments is a valid no-op step.
 */
object SqliteMigrationResources {
    private const val DIRECTORY = "db/sqlite-migration"
    private val NAME = Regex("""^V(\d+)__(.+)\.sql$""")

    /** Every step on [classLoader]'s classpath, ascending by version. A file that is not named `V<n>__<text>.sql` fails the load. */
    fun load(classLoader: ClassLoader = SqliteMigrationResources::class.java.classLoader): List<SqliteMigrationStep> {
        val steps =
            classLoader
                .getResources(DIRECTORY)
                .toList()
                .flatMap { url -> fileNames(url).map { it to { read(classLoader, it) } } }
                .filter { (name, _) -> name != ".gitkeep" }
                .map { (name, text) ->
                    val match = checkNotNull(NAME.matchEntire(name)) { "SQLite step file '$name' does not match V<n>__<description>.sql" }
                    SqliteMigrationStep(match.groupValues[1].toInt(), match.groupValues[2], split(text()))
                }
        return steps.sortedBy { it.version }
    }

    /**
     * Splits a step file into statements, on `;`. Supported syntax:
     * - `-- line` comments and slash-star block comments, recognised only outside quotes and dropped (a comment between
     *   two tokens becomes a space);
     * - single-quoted literals (`''` escapes a quote), which may span lines and hold `--`, comment openers and `;`;
     * - quoted identifiers in double quotes, backticks and square brackets, which may hold `;` and `--`;
     * - `CREATE [TEMP] TRIGGER ... BEGIN ...; ...; END` as ONE statement: after the `BEGIN` of a trigger every `;` is
     *   part of the body until the matching `END` (a `CASE ... END` inside the body is counted).
     * Empty statements are dropped; each statement is trimmed.
     */
    fun split(sql: String): List<String> = StatementScanner(sql).run()

    private class StatementScanner(
        private val sql: String,
    ) {
        private val statements = mutableListOf<String>()
        private val current = StringBuilder()
        private var pos = 0
        private var blockDepth = 0
        private var words = mutableListOf<String>()

        fun run(): List<String> {
            while (pos < sql.length) step()
            flush()
            return statements
        }

        private fun step() {
            val ch = sql[pos]
            when {
                ch == '\'' -> copyQuoted('\'', '\'')
                ch == '"' -> copyQuoted('"', '"')
                ch == '`' -> copyQuoted('`', '`')
                ch == '[' -> copyQuoted('[', ']')
                ch == '-' && sql.startsWith("--", pos) -> skipLineComment()
                ch == '/' && sql.startsWith("/*", pos) -> skipBlockComment()
                ch == ';' && blockDepth == 0 -> {
                    flush()
                    pos++
                }
                ch.isLetter() || ch == '_' -> copyWord()
                else -> {
                    current.append(ch)
                    pos++
                }
            }
        }

        /** Copies a quoted run; a doubled closing quote is an escaped quote (not for square brackets). */
        private fun copyQuoted(
            open: Char,
            close: Char,
        ) {
            current.append(open)
            pos++
            while (pos < sql.length) {
                val ch = sql[pos]
                current.append(ch)
                pos++
                if (ch != close) continue
                if (open != '[' && pos < sql.length && sql[pos] == close) {
                    current.append(close)
                    pos++
                } else {
                    return
                }
            }
        }

        private fun skipLineComment() {
            while (pos < sql.length && sql[pos] != '\n') pos++
        }

        private fun skipBlockComment() {
            val end = sql.indexOf("*/", pos + 2)
            pos = if (end < 0) sql.length else end + 2
            current.append(' ')
        }

        private fun copyWord() {
            val start = pos
            while (pos < sql.length && (sql[pos].isLetterOrDigit() || sql[pos] == '_')) pos++
            val word = sql.substring(start, pos)
            current.append(word)
            track(word.uppercase())
        }

        private fun track(word: String) {
            if (words.size < 3) words.add(word)
            when {
                word == "BEGIN" && blockDepth == 0 && isTrigger() -> blockDepth = 1
                word == "CASE" && blockDepth > 0 -> blockDepth++
                word == "END" && blockDepth > 0 -> blockDepth--
            }
        }

        private fun isTrigger(): Boolean = words.firstOrNull() == "CREATE" && words.drop(1).take(2).contains("TRIGGER")

        private fun flush() {
            val statement = current.toString().trim()
            if (statement.isNotEmpty()) statements += statement
            current.clear()
            words = mutableListOf()
            blockDepth = 0
        }
    }

    private fun fileNames(directory: java.net.URL): List<String> =
        when (directory.protocol) {
            "file" ->
                File(directory.toURI())
                    .listFiles()
                    .orEmpty()
                    .filter { it.isFile }
                    .map { it.name }
            "jar" -> {
                val connection = directory.openConnection() as JarURLConnection
                val prefix = "$DIRECTORY/"
                connection.jarFile
                    .entries()
                    .toList()
                    .map { it.name }
                    .filter { it.startsWith(prefix) && !it.endsWith("/") }
                    .map { it.removePrefix(prefix) }
            }
            else -> error("Unsupported classpath location for $DIRECTORY: $directory")
        }

    private fun read(
        classLoader: ClassLoader,
        name: String,
    ): String =
        checkNotNull(classLoader.getResourceAsStream("$DIRECTORY/$name")) { "SQLite step file '$name' vanished" }
            .use { it.readBytes().toString(Charsets.UTF_8) }
}
