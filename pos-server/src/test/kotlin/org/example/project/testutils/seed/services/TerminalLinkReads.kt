package org.example.project.testutils.seed.services

import org.example.project.testutils.seed.TestDbScope

// The terminal a bill or order carries, read for assertions on a TestDbScope (step 5 S4l): what the H2 tests read as
// `Bill.terminal?.clientId` / `Orders.terminal?.clientId`, as plain SQL.

/** The TSE client id (`terminals.terminal_id`) of the terminal bill [billId] is linked to, or null. */
fun TestDbScope.billTerminalClientId(billId: Long): String? =
    sql.strings("SELECT t.terminal_id FROM bill b LEFT JOIN terminals t ON t.id = b.terminal_id WHERE b.id = ?", billId).single()

/** The TSE client id of the terminal order [orderId] is linked to, or null. */
fun TestDbScope.orderTerminalClientId(orderId: Long): String? =
    sql.strings("SELECT t.terminal_id FROM t_order o LEFT JOIN terminals t ON t.id = o.terminal_id WHERE o.id = ?", orderId).single()

/** The id of the Storno bill that reverses bill [billId] (`bill.deleted_bill_id`); fails unless exactly one exists. */
fun TestDbScope.stornoBillId(billId: Long): Long = sql.long("SELECT id FROM bill WHERE deleted_bill_id = ?", billId)
