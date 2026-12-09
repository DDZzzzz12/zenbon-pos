package org.example.project.db.archive

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

class CsvCodecTest {
    private fun write(rows: List<List<String?>>): String {
        val sb = StringBuilder()
        val writer = CsvWriter { sb.append(it) }
        rows.forEach(writer::row)
        return sb.toString()
    }

    private fun read(text: String): List<List<String?>> = CsvReader(text.iterator()).asSequence().toList()

    @Test
    fun `values that look like CSV syntax round-trip byte for byte`() {
        val big = "x".repeat(65_536)
        val rows =
            listOf(
                listOf("id", "a", "b", "c", "d"),
                listOf("1", "a,b", "x\"y", "l1\nl2", "cr\r\nlf"),
                listOf("2", null, "", " lead", "trail "),
                listOf("3", "\\", "\\.", "€ äöü 汉字", big),
                listOf("4", "\"", ",", "\"\"", null),
            )
        assertEquals(rows, read(write(rows)))
    }

    @Test
    fun `NULL and the empty string are spelled as Postgres spells them`() {
        assertEquals("1,,\"\"\n", write(listOf(listOf("1", null, ""))))
        assertEquals("\"\\.\"\n", write(listOf(listOf("\\."))))
        assertEquals("plain,a b\n", write(listOf(listOf("plain", "a b"))))
    }

    @Test
    fun `a Postgres COPY row parses`() {
        val pg = "1,,\"\",\"a,b\",\"x\"\"y\",\"l1\nl2\"\n"
        assertEquals(listOf(listOf("1", null, "", "a,b", "x\"y", "l1\nl2")), read(pg))
    }

    @Test
    fun `CRLF line ends and a missing final line end`() {
        assertEquals(listOf(listOf("a", "b"), listOf("c", null)), read("a,b\r\nc,"))
    }

    @Test
    fun `a single-column NULL row is an empty line`() {
        assertEquals(listOf(listOf("h"), listOf<String?>(null), listOf("v")), read("h\n\nv\n"))
    }
}
