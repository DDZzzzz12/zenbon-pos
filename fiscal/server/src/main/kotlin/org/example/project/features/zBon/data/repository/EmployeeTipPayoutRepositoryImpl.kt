package org.example.project.features.zBon.data.repository

import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.enums.zBon.TipPayoutMethod
import org.example.project.db.DatabaseEngine
import org.example.project.features.zBon.domain.models.EmployeeTipPayoutRecord
import org.example.project.features.zBon.domain.models.NewEmployeeTipPayout
import org.example.project.features.zBon.domain.repository.EmployeeTipPayoutRepository
import org.example.project.fiscal.db.FiscalDatabases
import org.example.project.money.Decimal
import org.example.project.utils.toBigDecimal
import org.example.project.utils.toDecimal
import java.util.UUID

/**
 * [EmployeeTipPayoutRepository] on any [DatabaseEngine] (SQLite or PostgreSQL). Never opens a
 * transaction: every call runs in the caller's. The amount is written and comes back at the column scale (4); the
 * method is always written explicitly; a new row's id is read back with `EngineSql.lastInsertId()` right after its
 * insert.
 */
class EmployeeTipPayoutRepositoryImpl(
    private val engine: DatabaseEngine,
) : EmployeeTipPayoutRepository {
    private val queries = FiscalDatabases.create(engine.driver).employeeTipPayoutQueries

    override fun insert(payout: NewEmployeeTipPayout): Long {
        queries.insert(
            zBonId = payout.zBonId,
            employeeId = payout.employeeId.toString(),
            kassenbuchHeaderId = payout.kassenbuchHeaderId,
            method = payout.method.name,
            amount = payout.amount.toDecimal(),
            createdBy = payout.createdBy.toString(),
            createdAt = payout.createdAt,
            reversesPayoutId = payout.reversesPayoutId,
        )
        return engine.sql.lastInsertId()
    }

    override fun ofClosing(zBonId: Long): List<EmployeeTipPayoutRecord> = queries.selectOfClosing(zBonId, ::record).executeAsList()

    override fun idOfHeader(headerId: Long): Long? = queries.selectIdOfHeader(headerId).executeAsOneOrNull()

    override fun openCashPayout(
        zBonId: Long,
        headerId: Long,
    ): EmployeeTipPayoutRecord? = queries.selectOpenCashPayout(zBonId, headerId, ::record).executeAsOneOrNull()

    override fun openSettlement(
        zBonId: Long,
        payoutId: Long,
    ): EmployeeTipPayoutRecord? = queries.selectOpenSettlement(payoutId, zBonId, ::record).executeAsOneOrNull()

    override fun reversalOf(payoutId: Long): EmployeeTipPayoutRecord? = queries.selectReversalOf(payoutId, ::record).executeAsOneOrNull()

    /** One row of the explicit column list every select in `EmployeeTipPayout.sq` shares, in the record's order. */
    @Suppress("LongParameterList")
    private fun record(
        id: Long,
        zBonId: Long,
        employeeId: String,
        kassenbuchHeaderId: Long?,
        method: String,
        amount: Decimal,
        createdByEmployeeId: String,
        createdAt: LocalDateTime,
        reversesPayoutId: Long?,
    ) = EmployeeTipPayoutRecord(
        id = id,
        zBonId = zBonId,
        employeeId = UUID.fromString(employeeId),
        kassenbuchHeaderId = kassenbuchHeaderId,
        method = TipPayoutMethod.valueOf(method),
        amount = amount.toBigDecimal(),
        createdByEmployeeId = UUID.fromString(createdByEmployeeId),
        createdAt = createdAt,
        reversesPayoutId = reversesPayoutId,
    )
}
