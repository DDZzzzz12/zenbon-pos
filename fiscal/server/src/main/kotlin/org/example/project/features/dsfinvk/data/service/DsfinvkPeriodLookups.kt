package org.example.project.features.dsfinvk.data.service

import kotlinx.datetime.LocalDateTime
import org.example.project.features.bill.domain.models.BillRecord
import org.example.project.features.bill.domain.models.BillVatDetailRecord
import org.example.project.features.employee.domain.models.EmployeeRecord
import org.example.project.features.kassenbuch.domain.models.KassenbuchHeaderRecord
import org.example.project.features.order.domain.models.CancellationRecord
import org.example.project.features.order.domain.models.OrderItemRecord
import org.example.project.features.order.domain.models.OrderRecord
import org.example.project.features.product.domain.models.ProductRecord
import org.example.project.features.table.domain.models.TableSessionRecord
import org.example.project.features.terminal.domain.TerminalEmployee
import org.example.project.features.tse.domain.models.TseTransactionRecord
import org.example.project.features.zBon.domain.models.ZBonRecord
import java.util.UUID

/**
 * The closing and record lookups every DSFinV-K producer resolves a Vorgang through.
 *
 * Split out of [DsfinvkExportServiceImpl]; the members are moved verbatim.
 */
internal object DsfinvkPeriodLookups {
    /**
     * The closing a cancellation belongs to: its own exported closing, else (not linked to one of [zBons]) the closing
     * covering its time; null when neither (the row is skipped, never given a fabricated Z_NR).
     */
    internal fun cancellationClosingFor(
        cancellation: CancellationRecord,
        zBons: List<ZBonRecord>,
    ): ZBonRecord? = zBons.firstOrNull { it.id == cancellation.zBonId } ?: closingFor(zBons, cancellation.createdAt)

    /**
     * The TSE transaction [ownerId] (a [kind] row) links by [tseTransactionId], from [period], or null when it links
     * none. The period holds every transaction a Vorgang it loaded links, so a miss means the Vorgang was signed
     * after the period was read: refused, never exported as unsigned.
     */
    internal fun tseOf(
        period: DsfinvkPeriod,
        kind: String,
        ownerId: Long,
        tseTransactionId: Long?,
    ): TseTransactionRecord? =
        tseTransactionId?.let { id ->
            period.tseTransactions[id]
                ?: error("DSFinV-K export: TSE transaction $id of $kind $ownerId not loaded with the period")
        }

    internal fun cancellationTseOf(
        period: DsfinvkPeriod,
        cancellation: CancellationRecord,
    ): TseTransactionRecord? = tseOf(period, "cancellation", cancellation.id, cancellation.tseTransactionId)

    /** The employee [ownerId] (a [kind] row) names by [employeeId], from [period]; every Vorgang names one. */
    internal fun employeeOf(
        period: DsfinvkPeriod,
        kind: String,
        ownerId: Long,
        employeeId: UUID,
    ): EmployeeRecord =
        period.employees[employeeId]
            ?: error("DSFinV-K export: employee $employeeId of $kind $ownerId not loaded with the period")

    /** The table session [ownerId] (a [kind] row) belongs to, from [period], which loads every such session. */
    internal fun sessionOf(
        period: DsfinvkPeriod,
        kind: String,
        ownerId: Long,
        sessionId: Long,
    ): TableSessionRecord =
        period.sessions[sessionId]
            ?: error("DSFinV-K export: table session $sessionId of $kind $ownerId not loaded with the period")

    /** The product of order line [item], from [period], which loads the product of every line it holds. */
    internal fun productOf(
        period: DsfinvkPeriod,
        item: OrderItemRecord,
    ): ProductRecord =
        period.products[item.productId]
            ?: error("DSFinV-K export: product ${item.productId} of order line ${item.id} not loaded with the period")

    /** The bill [bill] reverses (a Storno's `deleted_bill_id`), from [period], which loads every such original. */
    internal fun originalOf(
        period: DsfinvkPeriod,
        bill: BillRecord,
    ): BillRecord {
        val originalId = checkNotNull(bill.deletedBillId) { "bill ${bill.id} is no Storno" }
        return billOf(period, "Storno original", bill.id, originalId)
    }

    /** The bill [ownerId] (a [kind] link) names by [billId], from [period], which follows every such link. */
    internal fun billOf(
        period: DsfinvkPeriod,
        kind: String,
        ownerId: Long,
        billId: Long,
    ): BillRecord =
        period.billsById[billId]
            ?: error("DSFinV-K export: bill $billId ($kind of bill $ownerId) not loaded with the period")

    /** The VAT rows of [bill], in id order, from [period]; a bill without any (a clearing) has none. */
    internal fun vatDetailsOf(
        period: DsfinvkPeriod,
        bill: BillRecord,
    ): List<BillVatDetailRecord> = period.vatDetailsByBill[bill.id].orEmpty()

    // ============================================
    // Utility formatting methods
    // ============================================

    /**
     * Formats a LocalDateTime for DSFinV-K date-only output.
     */
    /**
     * Resolves the order items for a bill.
     * For storno bills, returns the ORIGINAL bill's items (since items stay linked to original).
     * For normal bills, returns items linked directly to this bill.
     */

    /**
     * BEDIENER_NAME per Anhang E p. 87: the person's unternehmensinterner NAME — distinct
     * from BEDIENER_ID; the employee number was exported in both fields (audit BKOPF-9).
     *
     * The shared login-less device account has no `employee_info` by design, so this fallback used
     * to emit its raw username — `terminal-device`, lowercase developer text — as the operator name
     * of every order a station booked. [TerminalEmployee.displayName] substitutes that account's own
     * internal label and leaves every person's username fallback alone. BEDIENER_ID stays the
     * unchanged employee number, so the two Bonkopf fields remain distinct (BKOPF-9). The name is the personnel
     * record's over `info_id`.
     */
    internal fun employeeDisplayName(employee: EmployeeRecord): String = employeeDisplayName(employee.infoFirstName, employee.infoLastName, employee.username)

    internal fun employeeDisplayName(
        firstName: String?,
        lastName: String?,
        username: String,
    ): String {
        val name = listOfNotNull(firstName, lastName).joinToString(" ").trim()
        return name.ifBlank { TerminalEmployee.displayName(username) }
    }

    /**
     * The exported closing covering [at], or null when none does. Rows for uncovered
     * Vorgänge must be SKIPPED — a fabricated Z_NR=0 references a Kassenabschluss that
     * exists in no closing file and breaks the Anhang-E key-field joins (audit H3).
     */
    internal fun closingFor(
        zBons: List<ZBonRecord>,
        at: LocalDateTime,
    ): ZBonRecord? =
        // Inclusive window; `find` returns the FIRST covering closing, so a Vorgang stamped
        // exactly on a boundary shared by two consecutive closings resolves to a single closing
        // rather than matching both (round-3 INV-F8). A half-open bound was rejected because it
        // drops a Vorgang from a zero-width single-instant closing.
        //
        // "FIRST" is only well-defined because [zBons] arrives sorted by zbonNummer ASC — the
        // determinism lives in generateExport's ORDER BY, NOT in `find`. Drop that ORDER BY and a
        // boundary Vorgang's Z_NR becomes a function of the query plan. Any future caller that
        // builds its own closing list must sort it the same way.
        // Guard: DsfinvkClosingBoundaryOrderingTest. The rule itself is the period reader's, so the
        // selection and every producer read one definition.
        DsfinvkPeriodReader.closingFor(zBons, at)

    /**
     * The single closing an Order belongs to — its recorded closing if present, else the covering
     * window for rows written before `t_order.zbon_id` existed.
     *
     * The same rule as [kassenbuchClosingFor], [DsfinvkPeriodReader.linkedClosingFor], including the
     * round-5 rule: a LINKED order whose closing is absent from [zBons] resolves to null rather than
     * falling through to the window, so a day-by-day export set cannot emit the same Vorgang twice
     * under two different Z_NR.
     */
    internal fun orderClosingFor(
        order: OrderRecord,
        zBons: List<ZBonRecord>,
    ): ZBonRecord? = DsfinvkPeriodReader.linkedClosingFor(zBons, order.zBonId, order.orderTime)

    /**
     * Round-3 INV-F8: the single closing a Kassenbuch entry belongs to — its own exported
     * closing if present, else the covering window. Used by EVERY Kassenbuch producer so an entry
     * can never land in one file's closing but a different file's — and never in two at once (the
     * old inline `createdAt <= endTime` predicate in the aggregate double-counted boundary
     * entries because it did not defer to a single covering-closing resolution).
     *
     * Round-4 KABS-1: this was previously copy-pasted inline at five further call sites, the exact
     * "fixed N−1 of N producers" shape that caused BPOS-1/INV-1/INV-2. All producers now call here.
     * Keep it that way — do not re-inline the expression. The rule itself, the round-5 one for a
     * linked entry included, is the period reader's ([DsfinvkPeriodReader.linkedClosingFor]), so the
     * selection, the orders and every Kassenbuch producer read one definition.
     */
    internal fun kassenbuchClosingFor(
        entry: KassenbuchHeaderRecord,
        zBons: List<ZBonRecord>,
    ): ZBonRecord? = DsfinvkPeriodReader.linkedClosingFor(zBons, entry.zBonId, entry.createdAt)
}
