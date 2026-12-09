package org.example.project.testutils.seed.zbon

import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.enums.kassenbuch.KassenbuchEntryType
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.closing.fiscalRows
import org.example.project.utils.formatter.currentTimeStamp
import java.math.BigDecimal
import java.util.UUID

// The hand-built closing days of the Z-Bon `createReport` tests on TestDb (step 5 S4m): the rows their H2 versions
// wrote with `Terminal.new`, `ZBon.new` and `KassenbuchHeader.new`, through S4b's `FiscalRows`.

/**
 * The terminal the H2 tests registered for a token logged in without `X-Device-ID` (device `unknown`, client
 * `TERM-TEST`), every other column at its default (`Terminal.new` with those four values); its id.
 */
fun TestDbScope.unknownDeviceTerminal(): Long {
    val now = currentTimeStamp()
    return fiscalRows.terminal(clientId = "TERM-TEST", deviceId = "unknown", registeredAt = now, lastSeenAt = now)
}

/** One Kassenbuch header as the H2 tests' `KassenbuchHeader.new { … }` wrote it, waehrung EUR; the fields they set. */
data class HeaderSpec(
    val belegNr: String,
    val belegDatum: String,
    val belegtext: String,
    val totalAmount: BigDecimal,
    val currentBalance: BigDecimal,
    val createdAt: LocalDateTime = currentTimeStamp(),
    val entryType: KassenbuchEntryType = KassenbuchEntryType.CASH_DEPOSIT,
    val isLocked: Boolean? = null,
    val isZbonAggregate: Boolean? = null,
    val zBonId: Long? = null,
    val linkedDocumentId: Long? = null,
    val counterpartyBookId: Long? = null,
)

/**
 * Header [spec] of shop [shopId] in book [cashBookId], booked by [employeeId]; its id. A counterparty book (which
 * S4b's row builder does not take) is set on the written row.
 */
fun TestDbScope.headerRow(
    shopId: Long,
    cashBookId: Long,
    employeeId: UUID,
    spec: HeaderSpec,
): Long {
    val id =
        fiscalRows.kassenbuchHeader(
            shopId = shopId,
            cashBookId = cashBookId,
            employeeId = employeeId,
            entryType = spec.entryType,
            belegNr = spec.belegNr,
            belegDatum = spec.belegDatum,
            belegtext = spec.belegtext,
            waehrung = "EUR",
            totalAmount = spec.totalAmount,
            currentBalance = spec.currentBalance,
            createdAt = spec.createdAt,
            isLocked = spec.isLocked,
            isZbonAggregate = spec.isZbonAggregate,
            zBonId = spec.zBonId,
            linkedDocumentId = spec.linkedDocumentId,
        )
    spec.counterpartyBookId?.let { seed.rows.update("kassenbuch_header", mapOf("counterparty_book_id" to it), mapOf("id" to id)) }
    return id
}

/**
 * A prior closing as the H2 tests' `ZBon.new { … }` wrote it: number [nummer] over [start]..[end], created at [end],
 * cash revenue and closing balance [balance], every other total 0; its id.
 */
fun TestDbScope.priorClosing(
    shopId: Long,
    employeeId: UUID,
    window: Pair<LocalDateTime, LocalDateTime>,
    nummer: Long,
    balance: BigDecimal,
): Long =
    fiscalRows.zBon(
        shopId = shopId,
        employeeId = employeeId,
        startTime = window.first,
        endTime = window.second,
        createdAt = window.second,
        zbonNummer = nummer,
        totalDiscounts = BigDecimal.ZERO,
        adminTip = BigDecimal.ZERO,
        cashRevenue = balance,
        closingBalance = balance,
        trainingRevenue = BigDecimal.ZERO,
        trainingBillCount = 0,
        refundAmount = BigDecimal.ZERO,
        stornoBillCount = 0,
    )
