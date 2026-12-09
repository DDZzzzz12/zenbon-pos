package org.example.project.features.bill.domain.repository

import org.example.project.features.bill.domain.models.BillVatDetailRecord
import org.example.project.features.bill.domain.models.NewBillVatDetail

/**
 * The VAT breakdown of bills (`bill_vat_detail`) over a [org.example.project.db.DatabaseEngine], each row with its
 * rate. Rows come by id. Never opens a transaction (the calling service owns it).
 */
interface BillVatDetailRepository {
    /** Bill [billId]'s VAT rows, by id. */
    fun byBill(billId: Long): List<BillVatDetailRecord>

    /** The VAT rows of every bill in [ids], by id; every requested id is a key, a bill without rows maps to an empty list. */
    fun byBills(ids: Collection<Long>): Map<Long, List<BillVatDetailRecord>>

    /** Inserts [rows] in their order on the caller's write transaction. */
    fun insertAll(rows: List<NewBillVatDetail>)
}
