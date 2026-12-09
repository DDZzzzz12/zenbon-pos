package org.example.project.testutils.seed.platform

import org.example.project.core.domain.enums.bill.StornoReason
import org.example.project.testutils.seed.TestSeed

/**
 * A `bill` row a fixture wrote (step 5 S4g), with the columns the old tests changed on the entity after creating it:
 * each assignment is one row-builder update of that column, committed at once (the entity flushed at its commit; the
 * row ends up the same). Reading a property answers the last value assigned through this handle.
 */
class BillRef(
    private val seed: TestSeed,
    val id: Long,
) {
    var deletingReason: String? = null
        set(value) {
            field = value
            set("deleting_reason", value)
        }

    var deletedBill: BillRef? = null
        set(value) {
            field = value
            set("deleted_bill_id", value?.id)
        }

    var stornoReason: StornoReason? = null
        set(value) {
            field = value
            set("storno_reason", value)
        }

    var rebooksBill: BillRef? = null
        set(value) {
            field = value
            set("rebooks_bill_id", value?.id)
        }

    var zBon: RowRef? = null
        set(value) {
            field = value
            set("zbon_id", value?.id)
        }

    private fun set(
        column: String,
        value: Any?,
    ) {
        check(seed.rows.update("bill", mapOf(column to value), mapOf("id" to id)) == 1L) { "bill $id vanished" }
    }
}
