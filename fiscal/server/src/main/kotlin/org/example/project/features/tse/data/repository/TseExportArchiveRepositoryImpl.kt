package org.example.project.features.tse.data.repository

import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.enums.tse.TseExportArchiveOrigin
import org.example.project.db.DatabaseEngine
import org.example.project.features.tse.domain.models.TseExportArchiveRecord
import org.example.project.features.tse.domain.repository.TseExportArchiveRepository
import org.example.project.fiscal.db.FiscalDatabases

/**
 * [TseExportArchiveRepository] on any [DatabaseEngine] (SQLite or PostgreSQL). Never
 * opens a transaction. The serial is stored and looked up upper-case, the SHA-256 lower-case; [insert]
 * reads the stored row back, so the returned record carries the precision the database kept.
 */
class TseExportArchiveRepositoryImpl(
    engine: DatabaseEngine,
) : TseExportArchiveRepository {
    private val sql = engine.sql
    private val queries = FiscalDatabases.create(engine.driver).tseExportArchiveQueries

    override fun findBySha256(sha256: String): TseExportArchiveRecord? = queries.selectBySha256(sha256.lowercase(), ::toRecord).executeAsOneOrNull()

    override fun findBySerial(serialHex: String): List<TseExportArchiveRecord> = queries.selectBySerial(serialHex.uppercase(), ::toRecord).executeAsList()

    override fun insert(record: TseExportArchiveRecord): TseExportArchiveRecord {
        queries.insert(
            fileName = record.fileName,
            filePath = record.filePath,
            tseSerialHex = record.tseSerialHex.uppercase(),
            tanrFrom = record.tanrFrom,
            tanrTo = record.tanrTo,
            signatureCounterFrom = record.signatureCounterFrom,
            signatureCounterTo = record.signatureCounterTo,
            logTimeFrom = record.logTimeFrom,
            logTimeTo = record.logTimeTo,
            sizeBytes = record.sizeBytes,
            sha256 = record.sha256.lowercase(),
            origin = record.origin.name,
            createdAt = record.createdAt,
            createdByEmployeeId = record.createdByEmployeeId,
        )
        val id = sql.lastInsertId()
        return checkNotNull(queries.selectById(id, ::toRecord).executeAsOneOrNull()) { "Inserted TSE archive $id not found" }
    }

    @Suppress("LongParameterList")
    private fun toRecord(
        id: Long,
        fileName: String,
        filePath: String,
        tseSerialHex: String,
        tanrFrom: Long?,
        tanrTo: Long?,
        signatureCounterFrom: Long?,
        signatureCounterTo: Long?,
        logTimeFrom: Long?,
        logTimeTo: Long?,
        sizeBytes: Long,
        sha256: String,
        origin: String,
        createdAt: LocalDateTime,
        createdByEmployeeId: String?,
    ) = TseExportArchiveRecord(
        id = id,
        fileName = fileName,
        filePath = filePath,
        tseSerialHex = tseSerialHex,
        tanrFrom = tanrFrom,
        tanrTo = tanrTo,
        signatureCounterFrom = signatureCounterFrom,
        signatureCounterTo = signatureCounterTo,
        logTimeFrom = logTimeFrom,
        logTimeTo = logTimeTo,
        sizeBytes = sizeBytes,
        sha256 = sha256,
        origin = TseExportArchiveOrigin.valueOf(origin),
        createdAt = createdAt,
        createdByEmployeeId = createdByEmployeeId,
    )
}
