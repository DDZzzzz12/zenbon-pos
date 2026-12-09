package org.example.project.testutils.seed.platform

import org.example.project.testutils.seed.TestSeed

// Sales-ledger fixtures on [TestSeed] (step 5 S4g) for the statistics tests, which built bills, payments, order lines,
// extras, VAT rows, promotions and cancellations with chosen totals, times and states through the Exposed entities and
// table objects. The bill path computes those rows itself, so they are fixtures for the row builder (decision D4):
// each helper writes exactly the columns the old fixture set and leaves every other column to its database default,
// which is what the entity insert did.

/** `TestData.createTableWithSession` as row handles: the cashier `tbl_<number>`, the table, its open session. */
fun TestSeed.tableWithSessionRef(tableNumber: String): TableWithSessionRef {
    val seeded = tableWithSession(tableNumber)
    val owner = employeeByUsername("tbl_$tableNumber").id
    return TableWithSessionRef(TableRef(this, seeded.tableId), SessionRef(this, seeded.sessionId, owner))
}

/** One `bill` row with [values] (column to value); its handle. */
fun TestSeed.billRow(vararg values: Pair<String, Any?>): BillRef = BillRef(this, rows.insert("bill", *values))

/** One row of [table] with [values] (column to value); its id. */
fun TestSeed.row(
    table: String,
    vararg values: Pair<String, Any?>,
): RowRef = RowRef(rows.insert(table, *values))
