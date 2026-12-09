package org.example.project.features.document

import org.junit.jupiter.api.Test
import java.io.File
import kotlin.test.assertTrue

/**
 * `document_invoice_metadata` is frozen legacy: the shared queries may read it, never write it. Fails on any
 * `INSERT INTO`, `UPDATE` or `DELETE FROM` naming the table in any `.sq` file under
 * `accounting/sqldelight/sql/queries`.
 * The directory is asserted to exist and hold the query files, so moving it cannot make this pass vacuously.
 */
class LegacyInvoiceMetadataFrozenTest {
    private val queries = File("../sqldelight/sql/queries")

    private val write = Regex("""\b(INSERT\s+INTO|UPDATE|DELETE\s+FROM)\s+"?document_invoice_metadata"?\b""", RegexOption.IGNORE_CASE)

    @Test
    fun `no shared query writes document_invoice_metadata`() {
        assertTrue(queries.isDirectory, "query directory not found: ${queries.absolutePath}")
        val files = queries.walkTopDown().filter { it.isFile && it.extension == "sq" }.toList()
        assertTrue(files.size > 5, "expected the accounting query files under ${queries.absolutePath}, found ${files.size}")

        // Comments stripped, then the whole file at once, so a statement split across lines is still seen.
        val offenders =
            files.flatMap { file ->
                val code = file.readLines().joinToString("\n") { it.substringBefore("--") }
                write.findAll(code).map { match ->
                    val line = code.substring(0, match.range.first).count { it == '\n' } + 1
                    "${file.name}:$line: ${match.value.replace(Regex("\\s+"), " ")}"
                }
            }

        assertTrue(offenders.isEmpty(), "document_invoice_metadata is frozen (read-only); these statements write it:\n${offenders.joinToString("\n")}")
    }
}
