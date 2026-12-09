package org.example.project.features.tse.data.repository

import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.dto.tse.TseSigningNoteDto
import org.example.project.core.domain.enums.tse.TseEntityType
import org.example.project.core.domain.enums.tse.TseLateSigningReason
import org.example.project.db.DatabaseEngine
import org.example.project.features.tse.domain.repository.TseLateSigningRepository
import org.example.project.fiscal.db.FiscalDatabases

/**
 * [TseLateSigningRepository] on any [DatabaseEngine] (SQLite or PostgreSQL). Never
 * opens a transaction: every call runs in the caller's.
 */
class TseLateSigningRepositoryImpl(
    engine: DatabaseEngine,
) : TseLateSigningRepository {
    private val queries = FiscalDatabases.create(engine.driver).tseLateSigningQueries

    override fun recordQueued(
        entityType: TseEntityType,
        referenceId: String,
        queuedAt: LocalDateTime,
        reason: TseLateSigningReason,
        reasonText: String,
    ) {
        // Select-then-insert rather than a dialect-specific upsert: the unique index
        // uq_tse_late_signing_ref still refuses a concurrent duplicate.
        if (noteFor(entityType, referenceId) != null) return
        queries.insert(
            entityType = entityType.name,
            referenceId = referenceId,
            queuedAt = queuedAt,
            reasonCode = reason.name,
            reasonText = reasonText.take(REASON_TEXT_MAX),
        )
    }

    override fun markSigned(
        entityType: TseEntityType,
        referenceId: String,
        signedAt: LocalDateTime,
        tseTransactionId: Long?,
    ) {
        if (tseTransactionId == null) {
            queries.markSigned(signedAt = signedAt, entityType = entityType.name, referenceId = referenceId)
        } else {
            queries.markSignedWithTransaction(
                signedAt = signedAt,
                tseTransactionId = tseTransactionId,
                entityType = entityType.name,
                referenceId = referenceId,
            )
        }
    }

    override fun markAbandoned(
        entityType: TseEntityType,
        referenceId: String,
        at: LocalDateTime,
    ) {
        queries.markAbandoned(abandonedAt = at, entityType = entityType.name, referenceId = referenceId)
    }

    override fun markFailed(
        entityType: TseEntityType,
        referenceId: String,
        at: LocalDateTime,
    ) {
        queries.markFailed(failedAt = at, entityType = entityType.name, referenceId = referenceId)
    }

    override fun clearFailed(
        entityType: TseEntityType,
        referenceId: String,
    ) {
        queries.clearFailed(entityType = entityType.name, referenceId = referenceId)
    }

    override fun notesFor(
        entityType: TseEntityType,
        referenceIds: Collection<String>,
    ): Map<String, TseSigningNoteDto> =
        referenceIds
            .distinct()
            // Bounded IN lists: a month's export can hold tens of thousands of Vorgänge.
            .chunked(IN_LIST_CHUNK)
            .flatMap { chunk ->
                queries
                    .selectByRefs(entityType.name, chunk) { referenceId, reasonCode, reasonText, queuedAt, signedAt, abandonedAt, failedAt ->
                        referenceId to toNote(reasonCode, reasonText, queuedAt, signedAt, abandonedAt, failedAt)
                    }.executeAsList()
            }.toMap()

    override fun noteFor(
        entityType: TseEntityType,
        referenceId: String,
    ): TseSigningNoteDto? = queries.selectByRef(entityType.name, referenceId, ::toNote).executeAsOneOrNull()

    private fun toNote(
        reasonCode: String,
        reasonText: String,
        queuedAt: LocalDateTime,
        signedAt: LocalDateTime?,
        abandonedAt: LocalDateTime?,
        failedAt: LocalDateTime?,
    ) = TseSigningNoteDto(
        pending = signedAt == null && abandonedAt == null && failedAt == null,
        reasonCode = reasonCode,
        reasonText = reasonText,
        queuedAt = queuedAt.toString(),
        signedAt = signedAt?.toString(),
        abandoned = abandonedAt != null,
        failed = failedAt != null,
    )

    private companion object {
        const val REASON_TEXT_MAX = 500
        const val IN_LIST_CHUNK = 500
    }
}
