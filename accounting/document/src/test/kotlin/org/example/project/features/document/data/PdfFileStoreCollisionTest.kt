package org.example.project.features.document.data

import kotlinx.datetime.LocalDateTime
import org.example.project.features.document.data.service.PdfFileStore
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.security.MessageDigest
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Follow-up 14: two generated PDFs whose names collide (same Beleg-Nr, date and 4-hex content-hash prefix) used to
 * overwrite each other. A write now never replaces an existing file; the first name stays what it always was.
 */
class PdfFileStoreCollisionTest {
    @TempDir
    lateinit var root: File

    private val now = LocalDateTime(2026, 11, 20, 10, 0)

    private fun sha256(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun pdf(text: String) = "%PDF-1.7 $text".toByteArray()

    private fun write(bytes: ByteArray) = PdfFileStore.write(bytes, "EIGENBELEG", "Nr42", root.path, now)

    private fun fileOf(relativePath: String) = File(root, relativePath)

    @Test
    fun `a name that does not collide keeps the format Eigenbeleg_Nr_date_4hex`() {
        val bytes = pdf("a")
        val stored = write(bytes)
        assertEquals("Eigenbeleg_Nr42_2026-11-20_${sha256(bytes).take(4)}.pdf", stored.filename)
        assertContentEquals(bytes, fileOf(stored.relativePath).readBytes())
    }

    @Test
    fun `a colliding name gets 12 hex and leaves the existing file untouched`() {
        val first = pdf("first")
        val second = pdf("second")
        val stored1 = write(first)
        // Another PDF already holds the name the second would get (same 4-hex prefix in real life).
        val taken = File(fileOf(stored1.relativePath).parentFile, "Eigenbeleg_Nr42_2026-11-20_${sha256(second).take(4)}.pdf")
        taken.writeBytes(first)

        val stored2 = write(second)

        assertEquals("Eigenbeleg_Nr42_2026-11-20_${sha256(second).take(12)}.pdf", stored2.filename)
        assertContentEquals(first, taken.readBytes())
        assertContentEquals(second, fileOf(stored2.relativePath).readBytes())
        assertTrue(stored2.relativePath.endsWith("/" + stored2.filename))
    }

    @Test
    fun `identical bytes written three times give three files`() {
        val bytes = pdf("same")
        val names = List(3) { write(bytes).filename }
        val long = "Eigenbeleg_Nr42_2026-11-20_${sha256(bytes).take(12)}"
        assertEquals(listOf("Eigenbeleg_Nr42_2026-11-20_${sha256(bytes).take(4)}.pdf", "$long.pdf", "$long-2.pdf"), names)
    }
}
