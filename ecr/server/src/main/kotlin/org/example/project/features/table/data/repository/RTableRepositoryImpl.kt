package org.example.project.features.table.data.repository

import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.enums.rTable.TableStatus
import org.example.project.db.DatabaseEngine
import org.example.project.ecr.db.EcrDatabases
import org.example.project.features.table.domain.models.RTableFilter
import org.example.project.features.table.domain.models.RTableRecord
import org.example.project.features.table.domain.models.RTableSessionRef
import org.example.project.features.table.domain.models.RTableValues
import org.example.project.features.table.domain.models.ReservableTableRecord
import org.example.project.features.table.domain.models.TablePositionChange
import org.example.project.features.table.domain.repository.RTableRepository
import org.example.project.money.Decimal
import org.example.project.utils.formatter.currentTimeStamp
import org.example.project.utils.readInChunks
import org.slf4j.LoggerFactory
import kotlin.uuid.Uuid
import kotlin.uuid.toJavaUuid

/**
 * [RTableRepository] on any [DatabaseEngine], one set of shared queries (`RTable.sq`). Never opens a
 * transaction; the calling service owns it.
 *
 * [now] supplies the sync stamp (`created_at`) the writes set.
 */
class RTableRepositoryImpl(
    private val engine: DatabaseEngine,
    private val now: () -> LocalDateTime = ::currentTimeStamp,
) : RTableRepository {
    private val logger = LoggerFactory.getLogger(RTableRepositoryImpl::class.java)
    private val queries = EcrDatabases.create(engine.driver).rTableQueries

    override fun list(
        filter: RTableFilter,
        limit: Int?,
        offset: Int?,
    ): List<RTableRecord> {
        val page = ListPage.of(limit, offset)
        return queries
            .selectList(
                status = filter.status?.name,
                locationTypeId = filter.locationTypeId,
                activeStates = activeStates(filter.includeInactive),
                limit = page.limit,
                offset = page.offset,
                mapper = ::record,
            ).executeAsList()
    }

    override fun findById(id: Long): RTableRecord? = queries.selectById(id, ::record).executeAsOneOrNull()

    override fun byIds(ids: Collection<Long>): List<RTableRecord> =
        ids.readInChunks { chunk -> queries.selectByIds(chunk, ::record).executeAsList() }.sortedBy {
            it.id
        }

    override fun findByNumber(tableNumber: String): RTableRecord? = queries.selectByNumber(tableNumber, ::record).executeAsOneOrNull()

    override fun updatedAfter(since: LocalDateTime): List<RTableRecord> = queries.selectUpdatedAfter(since, ::record).executeAsList()

    override fun search(
        query: String,
        limit: Int,
        includeInactive: Boolean,
    ): List<RTableRecord> =
        queries
            .selectSearchCandidates(activeStates(includeInactive), ::record)
            .executeAsList()
            .filter { it.tableNumber.contains(query) }
            .sortedBy { searchRank(it.tableNumber, query) }
            .take(limit)

    override fun openAmounts(sessionIds: Collection<Long>): Map<Long, Decimal> {
        if (sessionIds.isEmpty()) return emptyMap()
        val sums = linkedMapOf<Long, Decimal>()
        queries
            .selectOpenLinePrices(sessionIds.distinct()) { sessionId, price ->
                sessionId to price
            }.executeAsList()
            .forEach { (sessionId, price) ->
                sums[sessionId] = sums[sessionId]?.plus(price) ?: price
            }
        return sums
    }

    override fun lockRow(id: Long): Boolean = queries.lockRow(id).value == 1L

    override fun create(
        values: RTableValues,
        isSystem: Boolean,
    ): RTableRecord {
        queries.insert(
            tableNumber = values.tableNumber,
            seats = values.seats?.toLong(),
            locationTypeId = values.locationTypeId,
            tableStatus = values.tableStatus.name,
            createdAt = now(),
            positionX = values.positionX?.toDouble(),
            positionY = values.positionY?.toDouble(),
            rotation = values.rotation?.toDouble(),
            width = values.width?.toDouble(),
            height = values.height?.toDouble(),
            assignmentPriority = values.assignmentPriority.toLong(),
            isSystem = isSystem,
        )
        val table = reread(engine.sql.lastInsertId())
        logger.info("Created new table: {} with {} seats", table.tableNumber, table.seats)
        return table
    }

    override fun update(
        id: Long,
        values: RTableValues,
    ): RTableRecord? {
        val changed =
            queries
                .update(
                    tableNumber = values.tableNumber,
                    seats = values.seats?.toLong(),
                    locationTypeId = values.locationTypeId,
                    tableStatus = values.tableStatus.name,
                    positionX = values.positionX?.toDouble(),
                    positionY = values.positionY?.toDouble(),
                    rotation = values.rotation?.toDouble(),
                    width = values.width?.toDouble(),
                    height = values.height?.toDouble(),
                    assignmentPriority = values.assignmentPriority.toLong(),
                    createdAt = now(),
                    id = id,
                ).value
        if (changed == 0L) {
            logger.warn("Table not found for update with id: {}", id)
            return null
        }
        logger.info("Updated table: {}", values.tableNumber)
        return reread(id)
    }

    override fun updatePositions(changes: List<TablePositionChange>): Int {
        val stamp = now()
        val updatedCount =
            changes.count { change ->
                val changed =
                    queries
                        .updatePosition(
                            positionX = change.positionX?.toDouble(),
                            positionY = change.positionY?.toDouble(),
                            rotation = change.rotation?.toDouble(),
                            width = change.width?.toDouble(),
                            height = change.height?.toDouble(),
                            createdAt = stamp,
                            id = change.tableId,
                        ).value == 1L
                if (!changed) logger.warn("Table not found for batch position update: {}", change.tableId)
                changed
            }
        logger.info("Batch updated positions for {} out of {} tables", updatedCount, changes.size)
        return updatedCount
    }

    override fun deactivate(id: Long): Boolean = queries.deactivate(createdAt = now(), id = id).value == 1L

    override fun markSystem(id: Long): Boolean = queries.markSystem(id).value == 1L

    override fun occupy(
        id: Long,
        sessionId: Long,
    ): Boolean = queries.occupy(sessionId = sessionId, id = id).value == 1L

    override fun reset(id: Long): Boolean = queries.reset(id).value == 1L

    override fun touch(id: Long): Boolean = queries.touch(createdAt = now(), id = id).value == 1L

    override fun count(): Long = queries.countAll().executeAsOne()

    override fun deleteAll() {
        queries.deleteAll()
    }

    override fun firstByLocationType(locationTypeId: Long): RTableRecord? = queries.selectFirstByLocationType(locationTypeId, ::record).executeAsOneOrNull()

    override fun reservableTables(): List<ReservableTableRecord> = queries.selectReservable(::reservable).executeAsList()

    override fun tableIdsWithCurrentSession(): Set<Long> = queries.selectIdsWithCurrentSession().executeAsList().toSet()

    override fun reservableTablesByIds(ids: Collection<Long>): Map<Long, ReservableTableRecord> {
        if (ids.isEmpty()) return emptyMap()
        return queries.selectReservableByIds(ids.distinct(), ::reservable).executeAsList().associateBy { it.id }
    }

    private fun reread(id: Long): RTableRecord = checkNotNull(findById(id)) { "Table $id vanished after its write" }

    /** `(TRUE)`, or `(TRUE, FALSE)` with [includeInactive]: the `r_table.is_active` values a read keeps. */
    private fun activeStates(includeInactive: Boolean): List<Boolean> = if (includeInactive) listOf(true, false) else listOf(true)

    /** Exact match first, then prefix, then the rest, each compared ignoring case; `sortedBy` keeps the id order within a rank. */
    private fun searchRank(
        tableNumber: String,
        query: String,
    ): Int =
        when {
            tableNumber.equals(query, ignoreCase = true) -> 0
            tableNumber.startsWith(query, ignoreCase = true) -> 1
            else -> 2
        }

    @Suppress("LongParameterList")
    private fun record(
        tableId: Long,
        tableNumber: String,
        seats: Long?,
        locationTypeId: Long,
        locationTypeName: String,
        englishName: String,
        chineseName: String,
        isVirtual: Boolean,
        isTakeaway: Boolean,
        tableStatus: String,
        createdAt: LocalDateTime,
        currentSessionId: Long?,
        sessionEmployeeId: Uuid?,
        sessionCompleted: Boolean?,
        sessionIsTraining: Boolean?,
        positionX: Double?,
        positionY: Double?,
        rotation: Double?,
        width: Double?,
        height: Double?,
        isActive: Boolean,
        assignmentPriority: Long,
        isSystem: Boolean,
    ) = RTableRecord(
        id = tableId,
        tableNumber = tableNumber,
        seats = seats?.toInt(),
        locationTypeId = locationTypeId,
        locationTypeName = locationTypeName,
        locationTypeEnglishName = englishName,
        locationTypeChineseName = chineseName,
        isVirtual = isVirtual,
        isTakeaway = isTakeaway,
        tableStatus = TableStatus.valueOf(tableStatus),
        updatedAt = createdAt,
        currentSession =
            currentSessionId?.let { id ->
                RTableSessionRef(
                    id = id,
                    employeeId = requireNotNull(sessionEmployeeId) { "table $tableId points at missing session $id" }.toJavaUuid(),
                    completed = sessionCompleted == true,
                    isTraining = sessionIsTraining == true,
                )
            },
        positionX = positionX?.toFloat(),
        positionY = positionY?.toFloat(),
        rotation = rotation?.toFloat(),
        width = width?.toFloat(),
        height = height?.toFloat(),
        isActive = isActive,
        assignmentPriority = assignmentPriority.toInt(),
        isSystem = isSystem,
    )

    @Suppress("LongParameterList")
    private fun reservable(
        tableId: Long,
        tableNumber: String,
        seats: Long?,
        isActive: Boolean,
        locationTypeId: Long,
        locationTypeName: String,
        isVirtual: Boolean,
        isTakeaway: Boolean,
        assignmentPriority: Long,
    ) = ReservableTableRecord(
        id = tableId,
        tableNumber = tableNumber,
        seats = seats?.toInt(),
        isActive = isActive,
        locationTypeId = locationTypeId,
        locationTypeName = locationTypeName,
        virtualOrTakeaway = isVirtual || isTakeaway,
        assignmentPriority = assignmentPriority.toInt(),
    )

    /** The occupied tables and the existing ones among [openSessionTableIds] (chunked), merged: ascending, each once. */
    override fun closingCandidateIds(openSessionTableIds: Collection<Long>): List<Long> {
        val occupied = queries.selectOccupiedIds().executeAsList()
        val ofOpenSessions = openSessionTableIds.readInChunks { chunk -> queries.selectExistingIds(chunk).executeAsList() }
        return (occupied + ofOpenSessions).distinct().sorted()
    }
}
