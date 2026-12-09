package org.example.project.features.audit.data.repository

import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.dto.setup.EntryLogDto
import org.example.project.core.domain.enums.setup.LogOperation
import org.example.project.core.domain.enums.websocket.ChangeEntityType
import org.example.project.db.DatabaseEngine
import org.example.project.features.audit.domain.models.EntryLogRecord
import org.example.project.features.audit.domain.repository.EntryLogRepository
import org.example.project.platform.db.PlatformDatabases
import java.util.UUID
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid
import kotlin.uuid.toJavaUuid
import kotlin.uuid.toKotlinUuid

/**
 * [EntryLogRepository] on any [DatabaseEngine] (SQLite or PostgreSQL). Plain data
 * access: never opens a transaction (services run it inside `Transactor.run`).
 *
 * The total of [findPaginated] is counted with the same WHERE as the page and without the keyset predicate,
 * so it stays stable across cursor pages. Stored `type`/`operation` values read through
 * [ChangeEntityType.fromStored] / [LogOperation.fromStored].
 */
@OptIn(ExperimentalUuidApi::class)
class EntryLogRepositoryImpl(
    engine: DatabaseEngine,
) : EntryLogRepository {
    private val queries = PlatformDatabases.create(engine.driver).entryLogQueries

    override fun getLogsByEntityId(entityId: String): List<EntryLogRecord> = queries.byEntityId(entityId, ::toRecord).executeAsList()

    override fun findPaginated(
        query: EntryLogDto.EntryLogQueryDto,
        cursorCreatedAt: LocalDateTime?,
        cursorId: Long?,
    ): Pair<Long, List<EntryLogRecord>> {
        val filter = Filter.of(query)
        val total = countFiltered(filter)
        val limit = (query.pageSize + 1).toLong()
        val rows =
            if (cursorCreatedAt != null && cursorId != null) {
                with(filter) {
                    queries
                        .pageFilteredBefore(
                            type,
                            operation,
                            entityNamePattern,
                            entityId,
                            employeeNumber,
                            fromDate,
                            toDate,
                            searchPattern,
                            cursorCreatedAt,
                            cursorId,
                            limit,
                            ::toRecord,
                        ).executeAsList()
                }
            } else {
                with(filter) {
                    queries
                        .pageFiltered(
                            type,
                            operation,
                            entityNamePattern,
                            entityId,
                            employeeNumber,
                            fromDate,
                            toDate,
                            searchPattern,
                            limit,
                            (query.page * query.pageSize).toLong(),
                            ::toRecord,
                        ).executeAsList()
                }
            }
        return total to rows
    }

    private fun countFiltered(filter: Filter): Long =
        with(filter) {
            queries
                .countFiltered(type, operation, entityNamePattern, entityId, employeeNumber, fromDate, toDate, searchPattern)
                .executeAsOne()
        }

    override fun getChangesSince(
        sinceSeq: Long,
        limit: Int,
    ): List<EntryLogRecord> = queries.changesSince(sinceSeq, syncedTypes, limit.coerceAtLeast(0).toLong(), ::toRecord).executeAsList()

    override fun minSeq(): Long? = queries.minId().executeAsOne().MIN

    override fun maxSeq(): Long? = queries.maxId().executeAsOne().MAX

    override fun maxClientSyncedSeq(): Long? = queries.maxIdForTypes(syncedTypes).executeAsOne().MAX

    override fun employeeNumbers(ids: Collection<UUID>): Map<UUID, String> {
        if (ids.isEmpty()) return emptyMap()
        return queries
            .employeeNumbers(ids.map { it.toKotlinUuid() }) { id, number -> id.toJavaUuid() to number }
            .executeAsList()
            .toMap()
    }

    override fun deleteOlderThan(cutoff: LocalDateTime): Int = queries.deleteOlderThan(cutoff).value.toInt()

    private val syncedTypes: List<String> = ChangeEntityType.entries.filter { it.clientSynced }.map { it.name }

    private fun toRecord(
        id: Long,
        type: String,
        operation: String,
        entityId: String,
        entityName: String,
        message: String?,
        employeeId: Uuid?,
        createdAt: LocalDateTime,
    ) = EntryLogRecord(
        id = id,
        type = ChangeEntityType.fromStored(type),
        operation = LogOperation.fromStored(operation),
        entityId = entityId,
        entityName = entityName,
        message = message,
        employeeId = employeeId?.toJavaUuid(),
        createdAt = createdAt,
    )

    /** The query DTO as bound parameters: null means "no filter". */
    private class Filter(
        val type: String?,
        val operation: String?,
        val entityNamePattern: String?,
        val entityId: String?,
        val employeeNumber: String?,
        val fromDate: LocalDateTime?,
        val toDate: LocalDateTime?,
        val searchPattern: String?,
    ) {
        companion object {
            fun of(query: EntryLogDto.EntryLogQueryDto) =
                Filter(
                    type = query.type?.let { ChangeEntityType.valueOf(it).name },
                    operation = query.operation?.let { LogOperation.valueOf(it).name },
                    entityNamePattern = query.entityName?.let { "%$it%" },
                    entityId = query.entityId,
                    employeeNumber = query.employeeNumber,
                    fromDate = query.fromDate?.let(LocalDateTime::parse),
                    toDate = query.toDate?.let(LocalDateTime::parse),
                    searchPattern = query.search?.takeIf { it.isNotBlank() }?.let { "%${it.lowercase()}%" },
                )
        }
    }
}
