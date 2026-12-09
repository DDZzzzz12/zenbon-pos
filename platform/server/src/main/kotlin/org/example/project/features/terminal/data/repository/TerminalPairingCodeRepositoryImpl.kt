package org.example.project.features.terminal.data.repository

import kotlinx.datetime.LocalDateTime
import org.example.project.db.DatabaseEngine
import org.example.project.features.terminal.domain.models.TerminalPairingCodeRecord
import org.example.project.features.terminal.domain.repository.TerminalPairingCodeRepository
import org.example.project.platform.db.PlatformDatabases
import org.example.project.utils.formatter.currentTimeStamp

/**
 * [TerminalPairingCodeRepository] on any [DatabaseEngine] (SQLite or PostgreSQL). Never opens a transaction.
 */
class TerminalPairingCodeRepositoryImpl(
    private val engine: DatabaseEngine,
) : TerminalPairingCodeRepository {
    private val queries = PlatformDatabases.create(engine.driver).terminalPairingCodeQueries

    override fun create(
        terminalId: Long,
        code: String,
        expiresAt: LocalDateTime,
        adminSessionEpoch: Long?,
        registerTseClient: Boolean,
    ): TerminalPairingCodeRecord {
        queries.insert(
            terminalId = terminalId,
            code = code,
            expiresAt = expiresAt,
            adminSessionEpoch = adminSessionEpoch,
            registerTseClient = registerTseClient,
            createdAt = currentTimeStamp(),
        )
        val id = engine.sql.lastInsertId()
        return checkNotNull(queries.selectById(id, ::toRecord).executeAsOneOrNull()) { "Created pairing code $id not found" }
    }

    override fun findUnconsumedByCode(code: String): TerminalPairingCodeRecord? = queries.findUnconsumedByCode(code, ::toRecord).executeAsOneOrNull()

    override fun findLiveExpiryByTerminal(
        terminalIds: List<Long>,
        now: LocalDateTime,
    ): Map<Long, LocalDateTime> {
        if (terminalIds.isEmpty()) return emptyMap()
        return queries
            .liveExpiryByTerminal(terminalIds, now) { terminalId, expiresAt -> terminalId to checkNotNull(expiresAt) }
            .executeAsList()
            .toMap()
    }

    override fun isCodeLive(
        code: String,
        now: LocalDateTime,
    ): Boolean {
        val newest = findUnconsumedByCode(code) ?: return false
        return newest.expiresAt >= now
    }

    override fun markConsumed(
        id: Long,
        consumedAt: LocalDateTime,
    ): Boolean = queries.markConsumed(consumedAt, id).value > 0

    override fun consumeAllForTerminal(
        terminalId: Long,
        consumedAt: LocalDateTime,
    ): Int = queries.consumeAllForTerminal(consumedAt, terminalId).value.toInt()

    @Suppress("LongParameterList")
    private fun toRecord(
        id: Long,
        terminalId: Long,
        code: String,
        expiresAt: LocalDateTime,
        consumedAt: LocalDateTime?,
        adminSessionEpoch: Long?,
        registerTseClient: Boolean,
        createdAt: LocalDateTime,
    ) = TerminalPairingCodeRecord(id, terminalId, code, expiresAt, consumedAt, adminSessionEpoch, registerTseClient, createdAt)
}
