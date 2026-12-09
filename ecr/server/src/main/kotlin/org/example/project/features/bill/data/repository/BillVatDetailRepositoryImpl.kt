package org.example.project.features.bill.data.repository

import org.example.project.db.DatabaseEngine
import org.example.project.ecr.db.EcrDatabases
import org.example.project.features.bill.domain.models.BillVatDetailRecord
import org.example.project.features.bill.domain.models.NewBillVatDetail
import org.example.project.features.bill.domain.repository.BillVatDetailRepository
import org.example.project.money.Decimal
import org.example.project.utils.readInChunks

/**
 * [BillVatDetailRepository] on any [DatabaseEngine] through the shared queries (`BillVatDetail.sq`). Never opens a
 * transaction; the calling service owns it.
 */
class BillVatDetailRepositoryImpl(
    engine: DatabaseEngine,
) : BillVatDetailRepository {
    private val queries = EcrDatabases.create(engine.driver).billVatDetailQueries

    override fun byBill(billId: Long): List<BillVatDetailRecord> = queries.selectByBill(billId, ::record).executeAsList()

    override fun byBills(ids: Collection<Long>): Map<Long, List<BillVatDetailRecord>> {
        if (ids.isEmpty()) return emptyMap()
        val rows = ids.readInChunks { chunk -> queries.selectByBills(chunk, ::record).executeAsList() }.groupBy { it.billId }
        return ids.associateWith { rows[it].orEmpty() }
    }

    override fun insertAll(rows: List<NewBillVatDetail>) {
        rows.forEach { row ->
            queries.insert(
                billId = row.billId,
                vatId = row.vatId,
                vatAmount = row.vatAmount,
                netAmount = row.netAmount,
                totalAmount = row.totalAmount,
            )
        }
    }

    @Suppress("LongParameterList") // the column list of a bill_vat_detail row with its rate
    private fun record(
        id: Long,
        billId: Long,
        vatId: String,
        vatRate: Decimal,
        vatAmount: Decimal,
        netAmount: Decimal,
        totalAmount: Decimal,
    ) = BillVatDetailRecord(
        id = id,
        billId = billId,
        vatId = vatId,
        vatRate = vatRate,
        vatAmount = vatAmount,
        netAmount = netAmount,
        totalAmount = totalAmount,
    )
}
