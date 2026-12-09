package org.example.project.features.document.data.service

import io.ktor.http.HttpStatusCode
import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.enums.document.DocumentType
import org.example.project.core.error.PosErrorCode
import org.example.project.infrastructure.errors.PosException
import org.example.project.pdf.util.FileStorageHelper
import org.slf4j.LoggerFactory
import java.io.File
import java.io.IOException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.StandardOpenOption
import java.security.MessageDigest

/**
 * The one place a generated PDF is written to the document storage: hash, `FileStorageHelper` filename and paths, the
 * `{root}/{type}/{YYYY-MM}/` month folder, the write. **Blocking and non-suspend**, so a caller inside a non-suspend
 * `tx.run` block (the sales-invoice archive) can call it; `PdfGenerationServiceImpl` calls it inside
 * `withContext(Dispatchers.IO)`. It writes no database row — each caller inserts the `documents` row itself, in its
 * own transaction.
 *
 * [documentType] is a [DocumentType] name or a free type name (`EIGENBELEG`, `ZBON_REPORT`), each with its own
 * filename and folder rules. A failed write is a 500 `PDF generation failed`; a month folder that cannot be created
 * throws `IllegalStateException` from `FileStorageHelper`, as before the extraction.
 *
 * A write never replaces an existing file: when the name is taken, a longer content-hash suffix (and then a counter) is
 * used instead ([candidateNames]); a file already on disk keeps its name.
 */
object PdfFileStore {
    private val logger = LoggerFactory.getLogger(PdfFileStore::class.java)

    fun write(
        pdfBytes: ByteArray,
        documentType: String,
        identifier: String,
        storageRoot: String,
        now: LocalDateTime,
    ): StoredPdfFile {
        val contentHash = sha256(pdfBytes)
        val enumType = DocumentType.fromStringOrNull(documentType)
        val baseName =
            if (enumType != null) {
                FileStorageHelper.generateFilename(type = enumType, timestamp = now, contentHash = contentHash, identifier = identifier)
            } else {
                FileStorageHelper.generateFilename(documentType, now, identifier)
            }
        val monthDir =
            File(
                if (enumType != null) {
                    FileStorageHelper.generateFilePath(storageRoot, enumType, now, baseName)
                } else {
                    FileStorageHelper.generateFilePath(storageRoot, documentType, now, baseName)
                },
            ).parentFile
        try {
            if (enumType != null) {
                FileStorageHelper.ensureMonthDirectoryExists(storageRoot, enumType, now)
            } else {
                FileStorageHelper.ensureMonthDirectoryExists(storageRoot, documentType, now)
            }
        } catch (e: IOException) {
            throw writeFailed(monthDir.path, e)
        }
        val filename = writeNew(monthDir, candidateNames(baseName, contentHash), pdfBytes)
        val relativePath =
            if (enumType != null) {
                FileStorageHelper.generateRelativePath(enumType, now, filename)
            } else {
                FileStorageHelper.generateRelativePath(documentType, now, filename)
            }
        return StoredPdfFile(filename = filename, relativePath = relativePath, contentHash = contentHash, size = pdfBytes.size.toLong())
    }

    /**
     * Writes [pdfBytes] under the first of [names] that does not exist in [dir] yet and returns that name. Each file is
     * opened with `CREATE_NEW`, so an existing file is never overwritten, not even by a concurrent write: two PDFs whose
     * names collide (the same Beleg-Nr, date and 4-hex hash prefix, follow-up 14) both survive.
     */
    private fun writeNew(
        dir: File,
        names: Sequence<String>,
        pdfBytes: ByteArray,
    ): String {
        for (name in names) {
            val path = dir.toPath().resolve(name)
            try {
                Files.newOutputStream(path, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE).use { it.write(pdfBytes) }
                return name
            } catch (_: FileAlreadyExistsException) {
                logger.warn("savePdfToDisk: {} already exists in {}; trying the next name", name, dir)
            } catch (e: IOException) {
                runCatching { Files.deleteIfExists(path) }
                throw writeFailed(path.toString(), e)
            }
        }
        throw writeFailed(dir.path, IOException("no free file name after $MAX_NAME_ATTEMPTS attempts"))
    }

    /**
     * The names a PDF is tried under, in order: the name [FileStorageHelper] gives it (unchanged, so a name that does not
     * collide is what it always was), then the same name with 12 hex of the content hash in place of the 4-hex suffix
     * (or appended, for a type whose name carries no hash), then that name with `-2`, `-3`, … for identical bytes.
     */
    internal fun candidateNames(
        baseName: String,
        contentHash: String,
    ): Sequence<String> {
        val ext = baseName.substringAfterLast('.', "pdf")
        val stem = baseName.substringBeforeLast('.')
        val hash4 = "_" + contentHash.take(4)
        val longStem = (if (stem.endsWith(hash4)) stem.dropLast(hash4.length) else stem) + "_" + contentHash.take(LONG_HASH_LENGTH)
        return sequenceOf(baseName, "$longStem.$ext") + (2..MAX_NAME_ATTEMPTS - 1).asSequence().map { "$longStem-$it.$ext" }
    }

    private fun writeFailed(
        where: String,
        e: IOException,
    ): PosException {
        logger.error("savePdfToDisk: I/O failure writing PDF to {}", where, e)
        return PosException(
            PosErrorCode.INTERNAL_ERROR,
            HttpStatusCode.InternalServerError,
            "PDF generation failed: ${e.message ?: "I/O failure writing PDF"}",
            cause = e,
        )
    }

    private const val LONG_HASH_LENGTH = 12
    private const val MAX_NAME_ATTEMPTS = 100

    private fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}
