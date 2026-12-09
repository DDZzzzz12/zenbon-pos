package org.example.project.features.cardTerminal.data.repository

import kotlinx.datetime.LocalDateTime
import org.example.project.db.DatabaseEngine
import org.example.project.ecr.db.EcrDatabases
import org.example.project.features.cardTerminal.domain.models.CardTerminalRecord
import org.example.project.features.cardTerminal.domain.repository.CardTerminalRepository
import org.example.project.utils.formatter.currentTimeStamp

/**
 * [CardTerminalRepository] on any [DatabaseEngine] (SQLite or PostgreSQL): one set of
 * queries (`CardTerminal.sq`). Never opens a transaction; the calling service owns it.
 *
 * [now] supplies `created_at`/`updated_at`; the column adapter truncates it to the microsecond the column keeps.
 */
class CardTerminalRepositoryImpl(
    private val engine: DatabaseEngine,
    private val now: () -> LocalDateTime = ::currentTimeStamp,
) : CardTerminalRepository {
    private val queries = EcrDatabases.create(engine.driver).cardTerminalQueries

    override fun getAll(): List<CardTerminalRecord> = queries.selectAll(::toRecord).executeAsList()

    override fun getById(id: Long): CardTerminalRecord? = queries.selectById(id, ::toRecord).executeAsOneOrNull()

    override fun getActiveTerminals(): List<CardTerminalRecord> = queries.selectActive(::toRecord).executeAsList()

    override fun create(
        name: String,
        host: String,
        port: Int,
        password: String,
        shopInfoId: Long,
    ): CardTerminalRecord {
        val timestamp = now()
        queries.insert(
            name = name,
            host = host,
            port = port.toLong(),
            password = password,
            shop_info_id = shopInfoId,
            created_at = timestamp,
            updated_at = timestamp,
        )
        val id = engine.sql.lastInsertId()
        return checkNotNull(getById(id)) { "Card terminal $id vanished after its insert" }
    }

    override fun update(
        id: Long,
        name: String?,
        host: String?,
        port: Int?,
        password: String?,
    ): CardTerminalRecord? {
        val updated =
            queries
                .update(
                    name = name,
                    host = host,
                    port = port?.toLong(),
                    password = password,
                    updatedAt = now(),
                    id = id,
                ).value
        if (updated == 0L) return null
        return getById(id)
    }

    override fun deactivate(id: Long): Boolean = queries.deactivate(updatedAt = now(), id = id).value > 0

    override fun updateConnectionState(
        id: Long,
        isConnected: Boolean,
    ): Boolean = queries.updateConnectionState(isConnected = isConnected, updatedAt = now(), id = id).value > 0

    override fun claimBusy(id: Long): Boolean = queries.claimBusy(updatedAt = now(), id = id).value > 0

    override fun releaseBusy(id: Long): Boolean = queries.releaseBusy(updatedAt = now(), id = id).value > 0

    override fun updateTerminalInfo(
        id: Long,
        terminalId: String?,
        softwareVersion: String?,
    ): Boolean =
        queries
            .updateTerminalInfo(
                terminalId = terminalId,
                softwareVersion = softwareVersion,
                updatedAt = now(),
                id = id,
            ).value > 0

    override fun resetRuntimeState(): Int = queries.resetRuntimeState().value.toInt()

    @Suppress("LongParameterList") // the column list of a card_terminal row
    private fun toRecord(
        id: Long,
        name: String,
        host: String,
        port: Long,
        password: String,
        terminalId: String?,
        softwareVersion: String?,
        isActive: Boolean,
        isConnected: Boolean,
        isBusy: Boolean,
        shopInfoId: Long,
        createdAt: LocalDateTime,
        updatedAt: LocalDateTime,
    ) = CardTerminalRecord(
        id = id,
        name = name,
        host = host,
        port = port.toInt(),
        password = password,
        terminalId = terminalId,
        softwareVersion = softwareVersion,
        isActive = isActive,
        isConnected = isConnected,
        isBusy = isBusy,
        shopInfoId = shopInfoId,
        createdAt = createdAt,
        updatedAt = updatedAt,
    )
}
