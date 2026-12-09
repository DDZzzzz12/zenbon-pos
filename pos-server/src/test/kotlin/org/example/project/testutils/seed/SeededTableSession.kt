package org.example.project.testutils.seed

import java.util.UUID

/**
 * `TestData.TableWithSession` as ids: table [tableId], its open session [sessionId], and [employeeId], the cashier
 * `tbl_<number>` who owns it (the old fixture's `session.employeeId`). From [tableSession].
 */
data class SeededTableSession(
    val tableId: Long,
    val sessionId: Long,
    val employeeId: UUID,
)
