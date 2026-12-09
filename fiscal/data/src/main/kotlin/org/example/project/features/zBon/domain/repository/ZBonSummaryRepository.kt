package org.example.project.features.zBon.domain.repository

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

/**
 * The five summary tables a closing writes once and never changes: `tax_group`, `zbon_payment_summary`,
 * `zbon_promotion_summary`, `employee_zbon_summary` and `employee_zbon_payment_breakdown`. Returns records, never
 * entities. Never opens a transaction: every call runs in the caller's.
 *
 * Inserts write the rows in list order, so the ids follow the caller's order. Every read is in id order: the entity
 * collections it replaces had no order (PostgreSQL returns heap order).
 */
interface ZBonSummaryRepository {
    fun insertTaxGroups(rows: List<NewTaxGroup>)

    /** Closing [zBonId]'s VAT totals, in id order. */
    fun taxGroupsOf(zBonId: Long): List<TaxGroupRecord>

    fun insertPaymentSummaries(rows: List<NewZBonPaymentSummary>)

    /** Closing [zBonId]'s payment totals, in id order. */
    fun paymentSummariesOf(zBonId: Long): List<ZBonPaymentSummaryRecord>

    fun insertPromotionSummaries(rows: List<NewZBonPromotionSummary>)

    /** Closing [zBonId]'s promotion totals, in id order. */
    fun promotionSummariesOf(zBonId: Long): List<ZBonPromotionSummaryRecord>

    /** @return the new summary's id, which its breakdown rows reference. */
    fun insertEmployeeSummary(row: NewEmployeeZBonSummary): Long

    fun insertBreakdowns(rows: List<NewEmployeeZBonPaymentBreakdown>)

    /** Closing [zBonId]'s employee summaries, in id order. */
    fun employeeSummariesOf(zBonId: Long): List<EmployeeZBonSummaryRecord>

    /**
     * The breakdown rows of the summaries [summaryIds], grouped by summary: each list in id order, the keys ascending.
     * A summary with no breakdown row has no key. Any number of ids; the reads are chunked.
     */
    fun breakdownsOf(summaryIds: Collection<Long>): Map<Long, List<EmployeeZBonPaymentBreakdownRecord>>
}
