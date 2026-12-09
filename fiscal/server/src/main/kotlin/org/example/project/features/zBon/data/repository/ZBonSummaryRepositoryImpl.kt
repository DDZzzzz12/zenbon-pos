package org.example.project.features.zBon.data.repository

import kotlinx.datetime.LocalDateTime
import org.example.project.db.DatabaseEngine
import org.example.project.features.zBon.domain.models.EmployeeZBonPaymentBreakdownRecord
import org.example.project.features.zBon.domain.models.EmployeeZBonSummaryRecord
import org.example.project.features.zBon.domain.models.NewEmployeeZBonPaymentBreakdown
import org.example.project.features.zBon.domain.models.NewEmployeeZBonSummary
import org.example.project.features.zBon.domain.models.NewTaxGroup
import org.example.project.features.zBon.domain.models.NewZBonPaymentSummary
import org.example.project.features.zBon.domain.models.NewZBonPromotionSummary
import org.example.project.features.zBon.domain.models.TaxGroupRecord
import org.example.project.features.zBon.domain.models.ZBonPaymentSummaryRecord
import org.example.project.features.zBon.domain.models.ZBonPromotionSummaryRecord
import org.example.project.features.zBon.domain.repository.ZBonSummaryRepository
import org.example.project.fiscal.db.FiscalDatabases
import org.example.project.money.Decimal
import org.example.project.utils.toBigDecimal
import org.example.project.utils.toDecimal
import java.util.UUID

/**
 * [ZBonSummaryRepository] on any [DatabaseEngine] (SQLite or PostgreSQL). Never opens a
 * transaction: every call runs in the caller's. Amounts are written and come back at the column scale (4); the
 * employee id is the lower-case canonical uuid text (UUID on PostgreSQL); a new summary's id is read back with
 * `EngineSql.lastInsertId()` right after its insert. Id lists are read in chunks of [IN_LIST_CHUNK].
 */
class ZBonSummaryRepositoryImpl(
    private val engine: DatabaseEngine,
) : ZBonSummaryRepository {
    private val queries = FiscalDatabases.create(engine.driver).zBonSummaryQueries

    override fun insertTaxGroups(rows: List<NewTaxGroup>) =
        rows.forEach { row ->
            queries.insertTaxGroup(
                vatId = row.vatId,
                netAmount = row.netAmount.toDecimal(),
                vatAmount = row.vatAmount.toDecimal(),
                grossAmount = row.grossAmount.toDecimal(),
                zBonId = row.zBonId,
            )
        }

    override fun taxGroupsOf(zBonId: Long): List<TaxGroupRecord> = queries.selectTaxGroupsOfClosing(zBonId, ::taxGroup).executeAsList()

    override fun insertPaymentSummaries(rows: List<NewZBonPaymentSummary>) =
        rows.forEach { row ->
            queries.insertPaymentSummary(
                zBonId = row.zBonId,
                paymentTypeId = row.paymentTypeId,
                currency = row.currency,
                amount = row.amount.toDecimal(),
            )
        }

    override fun paymentSummariesOf(zBonId: Long): List<ZBonPaymentSummaryRecord> =
        queries.selectPaymentSummariesOfClosing(zBonId, ::paymentSummary).executeAsList()

    override fun insertPromotionSummaries(rows: List<NewZBonPromotionSummary>) =
        rows.forEach { row ->
            queries.insertPromotionSummary(
                zBonId = row.zBonId,
                promotionId = row.promotionId,
                promotionName = row.promotionName,
                discountType = row.discountType,
                timesApplied = row.timesApplied.toLong(),
                totalDeducted = row.totalDeducted.toDecimal(),
                createdAt = row.createdAt,
            )
        }

    override fun promotionSummariesOf(zBonId: Long): List<ZBonPromotionSummaryRecord> =
        queries.selectPromotionSummariesOfClosing(zBonId, ::promotionSummary).executeAsList()

    override fun insertEmployeeSummary(row: NewEmployeeZBonSummary): Long {
        queries.insertEmployeeSummary(
            zBonId = row.zBonId,
            employeeId = row.employeeId.toString(),
            tips = row.tips.toDecimal(),
            totalRevenue = row.totalRevenue.toDecimal(),
            createdAt = row.createdAt,
        )
        return engine.sql.lastInsertId()
    }

    override fun insertBreakdowns(rows: List<NewEmployeeZBonPaymentBreakdown>) =
        rows.forEach { row ->
            queries.insertBreakdown(
                summaryId = row.summaryId,
                paymentTypeId = row.paymentTypeId,
                currency = row.currency,
                amount = row.amount.toDecimal(),
            )
        }

    override fun employeeSummariesOf(zBonId: Long): List<EmployeeZBonSummaryRecord> =
        queries.selectEmployeeSummariesOfClosing(zBonId, ::employeeSummary).executeAsList()

    override fun breakdownsOf(summaryIds: Collection<Long>): Map<Long, List<EmployeeZBonPaymentBreakdownRecord>> =
        summaryIds
            .distinct()
            .chunked(IN_LIST_CHUNK)
            .flatMap { chunk -> queries.selectBreakdownsOfSummaries(chunk, ::breakdown).executeAsList() }
            .sortedBy { it.id }
            .groupBy { it.summaryId }
            .toSortedMap()

    private fun taxGroup(
        id: Long,
        zBonId: Long,
        vatId: String,
        netAmount: Decimal,
        vatAmount: Decimal,
        grossAmount: Decimal,
    ) = TaxGroupRecord(id, zBonId, vatId, netAmount.toBigDecimal(), vatAmount.toBigDecimal(), grossAmount.toBigDecimal())

    private fun paymentSummary(
        id: Long,
        zBonId: Long,
        paymentTypeId: Long,
        currency: String,
        amount: Decimal,
    ) = ZBonPaymentSummaryRecord(id, zBonId, paymentTypeId, currency, amount.toBigDecimal())

    @Suppress("LongParameterList")
    private fun promotionSummary(
        id: Long,
        zBonId: Long,
        promotionId: Long,
        promotionName: String,
        discountType: String,
        timesApplied: Long,
        totalDeducted: Decimal,
        createdAt: LocalDateTime,
    ) = ZBonPromotionSummaryRecord(
        id = id,
        zBonId = zBonId,
        promotionId = promotionId,
        promotionName = promotionName,
        discountType = discountType,
        timesApplied = timesApplied.toInt(),
        totalDeducted = totalDeducted.toBigDecimal(),
        createdAt = createdAt,
    )

    private fun employeeSummary(
        id: Long,
        zBonId: Long,
        employeeId: String,
        tips: Decimal,
        totalRevenue: Decimal,
        createdAt: LocalDateTime,
    ) = EmployeeZBonSummaryRecord(id, zBonId, UUID.fromString(employeeId), tips.toBigDecimal(), totalRevenue.toBigDecimal(), createdAt)

    private fun breakdown(
        id: Long,
        summaryId: Long,
        paymentTypeId: Long,
        currency: String,
        amount: Decimal,
    ) = EmployeeZBonPaymentBreakdownRecord(id, summaryId, paymentTypeId, currency, amount.toBigDecimal())

    private companion object {
        /** Ids per `IN` list, below every engine's bind-parameter limit. */
        const val IN_LIST_CHUNK = 500
    }
}
