package org.example.project.features.contract.domain.repository

import kotlinx.datetime.LocalDateTime
import org.example.project.features.contract.domain.models.ContractInstalmentRecord
import org.example.project.features.contract.domain.models.ContractRecord
import java.math.BigDecimal

/**
 * Plain data access over `contract` and `contract_instalment`, returning records.
 *
 * The repository **never opens a transaction**; the caller (the service, the instalment generator) is
 * where the transaction starts.
 */
interface ContractRepository {
    /** Only contracts an operator has left switched on, by id; an expired one is filtered by its schedule. */
    fun activeContracts(): List<ContractRecord>

    /** Stamps `created_at` and returns the stored row. */
    fun create(
        shopId: Long,
        values: ContractValues,
    ): ContractRecord

    /**
     * A full replace of the editable fields, [ContractValues.isActive] included, and stamps `updated_at` —
     * deactivation is an edit, not a delete, because an instalment already allocated against is history
     * and the `ON DELETE CASCADE` would take it with the contract.
     */
    fun update(
        id: Long,
        values: ContractValues,
    )

    fun findById(id: Long): ContractRecord?

    /** The existing contracts among [ids], by id, chunked at 500. */
    fun findByIds(ids: Collection<Long>): Map<Long, ContractRecord>

    /**
     * Name-ordered, ties by id. [includeInactive] adds the ones an operator has switched off; [search]
     * matches name or description case-insensitively and is **ignored when blank**.
     *
     * The description is searchable because a contract is often remembered by what it is for rather
     * than by the name it was filed under.
     */
    fun list(
        includeInactive: Boolean = false,
        search: String? = null,
    ): List<ContractRecord>

    /** One instalment by id; null when it does not exist. */
    fun findInstalment(id: Long): ContractInstalmentRecord?

    /** The existing instalments among [ids], by id, chunked at 500. */
    fun instalmentsByIds(ids: Collection<Long>): Map<Long, ContractInstalmentRecord>

    /**
     * Writes the instalment's allocation residual `open_amount` = [openAmount] (null: nothing is expected, so
     * nothing can be owed), nothing else; only `AllocationWriter` calls it.
     */
    fun setInstalmentOpenAmount(
        id: Long,
        openAmount: BigDecimal?,
    )

    /** Ordered `due_date ASC, id ASC` — an unstable order makes a contract's strip jump between loads. */
    fun instalmentsFor(contractId: Long): List<ContractInstalmentRecord>

    /**
     * The same rows as [instalmentsFor], for many contracts at once and grouped by contract id.
     *
     * The list endpoint derives every contract's next due date and last payment from its
     * instalments; asking per contract would be an N+1 growing with the contract count.
     */
    fun instalmentsForContracts(contractIds: List<Long>): Map<Long, List<ContractInstalmentRecord>>

    /**
     * Each instalment's linked invoice total — `amount_due ?: tax_inclusive_total` — keyed by
     * instalment id, in one join.
     *
     * An absent key means no invoice is linked, or the linked one states neither total, which is what
     * the alert derivation reads as a missing document.
     */
    fun invoiceTotalsForInstalments(instalmentIds: List<Long>): Map<Long, BigDecimal>

    /** Invoice number by invoice id; an absent key means the invoice carries no number (or does not exist). */
    fun invoiceNumbersFor(invoiceIds: Collection<Long>): Map<Long, String>

    /**
     * Every amount allocated against each instalment, exactly as stored, keyed by instalment id; an absent
     * key means nothing was allocated. The caller sums them: money is never summed in SQL.
     */
    fun allocatedAmountsForInstalments(instalmentIds: List<Long>): Map<Long, List<BigDecimal>>

    /** The party name of each supplier; an absent key means no such supplier. */
    fun supplierNamesFor(supplierIds: Collection<Long>): Map<Long, String>

    fun documentExists(id: Long): Boolean

    /** Returns null when `(contractId, dueDate)` already exists — the idempotency the generator relies on. */
    fun createInstalmentIfAbsent(
        contractId: Long,
        dueDate: LocalDateTime,
        expectedAmount: BigDecimal?,
    ): ContractInstalmentRecord?
}
