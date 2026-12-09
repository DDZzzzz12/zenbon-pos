package org.example.project.features.table.data.repository

import kotlinx.datetime.LocalDateTime
import org.example.project.db.DatabaseEngine
import org.example.project.ecr.db.EcrDatabases
import org.example.project.features.table.domain.models.TableSessionFilter
import org.example.project.features.table.domain.models.TableSessionRecord
import org.example.project.features.table.domain.repository.TableSessionRepository
import org.example.project.utils.formatter.currentTimeStamp
import org.example.project.utils.readInChunks
import org.example.project.utils.writeInChunks
import java.util.UUID
import kotlin.uuid.Uuid
import kotlin.uuid.toJavaUuid
import kotlin.uuid.toKotlinUuid

/**
 * [TableSessionRepository] on any [DatabaseEngine] (SQLite or PostgreSQL): one
 * set of shared queries (`TableSession.sq`). Never opens a transaction; the calling service owns it.
 *
 * [now] supplies the start and end times the lifecycle writes set.
 */
class TableSessionRepositoryImpl(
    private val engine: DatabaseEngine,
    private val now: () -> LocalDateTime = ::currentTimeStamp,
) : TableSessionRepository {
    private val queries = EcrDatabases.create(engine.driver).tableSessionQueries

    override fun list(
        filter: TableSessionFilter,
        limit: Int,
        offset: Int,
    ): List<TableSessionRecord> =
        queries
            .selectList(
                tableId = filter.tableId,
                anyEmployee = filter.employeeId == null,
                // Ignored while anyEmployee is true; the nil UUID only fills the non-null parameter.
                employeeId = (filter.employeeId ?: NO_EMPLOYEE).toKotlinUuid(),
                anyCompletion = filter.completed == null,
                completed = filter.completed ?: false,
                startDate = filter.startDate,
                // The end of the window applies only together with its start, as the former Exposed read did.
                endDate = filter.endDate.takeIf { filter.startDate != null },
                limit = limit.toLong(),
                offset = offset.toLong(),
                mapper = ::record,
            ).executeAsList()

    override fun findById(id: Long): TableSessionRecord? = queries.selectById(id, ::record).executeAsOneOrNull()

    override fun byIds(ids: Collection<Long>): List<TableSessionRecord> =
        ids.readInChunks { chunk -> queries.selectByIds(chunk, ::record).executeAsList() }.sortedBy {
            it.id
        }

    override fun openItemIds(sessionId: Long): List<Long> = queries.selectOpenItemIds(sessionId).executeAsList()

    override fun assignCustomer(
        id: Long,
        customerId: UUID,
        delivery: Boolean,
        deliveryPhoneNumber: String?,
    ): Boolean =
        queries
            .assignCustomer(
                customerId = customerId.toKotlinUuid(),
                delivery = delivery,
                deliveryPhoneNumber = deliveryPhoneNumber,
                id = id,
            ).value == 1L

    override fun setDeliveryAddress(
        id: Long,
        addressId: UUID,
    ): Boolean = queries.setDeliveryAddress(addressId = addressId.toKotlinUuid(), id = id).value == 1L

    override fun clearCustomer(id: Long): Boolean = queries.clearCustomer(id).value == 1L

    override fun lockRow(id: Long): Boolean = queries.lockRow(id).value == 1L

    override fun activeByTable(tableId: Long): TableSessionRecord? = queries.selectActiveByTable(tableId, ::record).executeAsOneOrNull()

    override fun open(
        tableId: Long,
        employeeId: UUID,
        isTraining: Boolean,
    ): Long {
        queries.insert(tableId = tableId, employeeId = employeeId.toKotlinUuid(), startTime = now(), isTraining = isTraining)
        return engine.sql.lastInsertId()
    }

    override fun complete(
        id: Long,
        note: String?,
    ): Boolean = queries.complete(endTime = now(), note = note, id = id).value == 1L

    override fun reopen(id: Long): Boolean = queries.reopen(id = id).value == 1L

    override fun setNote(
        id: Long,
        note: String,
    ): Boolean = queries.setNote(note = note, id = id).value == 1L

    override fun setSessionType(
        id: Long,
        type: String,
    ): Boolean = queries.setSessionType(sessionType = type, id = id).value == 1L

    override fun moveToTable(
        id: Long,
        tableId: Long,
        employeeId: UUID,
    ): Boolean = queries.moveToTable(tableId = tableId, employeeId = employeeId.toKotlinUuid(), id = id).value == 1L

    @Suppress("LongParameterList") // the column list of a table_session row
    private fun record(
        id: Long,
        tableId: Long,
        tableNumber: String,
        employeeId: Uuid,
        startTime: LocalDateTime,
        endTime: LocalDateTime?,
        completed: Boolean,
        zBonId: Long?,
        note: String?,
        sessionType: String,
        isTraining: Boolean,
        delivery: Boolean,
        customerId: Uuid?,
        deliveryAddressId: Uuid?,
        deliveryPhoneNumber: String?,
    ) = TableSessionRecord(
        id = id,
        tableId = tableId,
        tableNumber = tableNumber,
        employeeId = employeeId.toJavaUuid(),
        startTime = startTime,
        endTime = endTime,
        completed = completed,
        zBonId = zBonId,
        note = note,
        sessionType = sessionType,
        isTraining = isTraining,
        delivery = delivery,
        customerId = customerId?.toJavaUuid(),
        deliveryAddressId = deliveryAddressId?.toJavaUuid(),
        deliveryPhoneNumber = deliveryPhoneNumber,
    )

    override fun openNonTraining(): List<TableSessionRecord> = queries.selectOpenNonTraining(::record).executeAsList()

    override fun completedUnclosedIds(): List<Long> = queries.selectCompletedUnclosedIds().executeAsList()

    override fun stampZBon(
        ids: Collection<Long>,
        zBonId: Long,
    ): Int = ids.writeInChunks { chunk -> queries.stampZBon(zBonId = zBonId, ids = chunk).value }

    override fun first(): TableSessionRecord? = queries.selectFirst(::record).executeAsOneOrNull()

    override fun countOpen(): Long = queries.countOpen().executeAsOne()

    private companion object {
        val NO_EMPLOYEE: UUID = UUID(0L, 0L)
    }
}
