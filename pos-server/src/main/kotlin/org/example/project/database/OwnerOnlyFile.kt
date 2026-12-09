package org.example.project.database

import org.slf4j.LoggerFactory
import java.io.File
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions

/** Owner-only (POSIX `rw-------`) files for database files, best effort and silent where the file system is not POSIX. */
object OwnerOnlyFile {
    private val logger = LoggerFactory.getLogger(OwnerOnlyFile::class.java)
    private const val OWNER_ONLY = "rw-------"

    /** Sets `rw-------` on [file]; a file system without POSIX permissions is left as it is. */
    fun restrict(file: File) {
        runCatching { Files.setPosixFilePermissions(file.toPath(), PosixFilePermissions.fromString(OWNER_ONLY)) }
            .onFailure { logger.debug("Owner-only permissions not applied to {}: {}", file.path, it.message) }
    }

    /**
     * Creates the empty [file] already owner-only, so no byte is ever written to a more open file; replaces an existing
     * one. Without POSIX permissions it is created plainly.
     */
    fun createEmpty(file: File) {
        file.delete()
        try {
            Files.createFile(file.toPath(), PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString(OWNER_ONLY)))
        } catch (_: UnsupportedOperationException) {
            file.createNewFile()
        } catch (_: FileAlreadyExistsException) {
            restrict(file)
        }
    }
}
