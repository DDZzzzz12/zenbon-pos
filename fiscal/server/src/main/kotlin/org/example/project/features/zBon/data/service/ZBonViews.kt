package org.example.project.features.zBon.data.service

import org.example.project.features.employee.domain.models.EmployeeRecord
import org.example.project.features.employee.domain.repository.EmployeeRepository
import org.example.project.features.kassenbuch.domain.models.KassenbuchEntryView
import org.example.project.features.kassenbuch.domain.models.KassenbuchHeaderRecord
import org.example.project.features.kassenbuch.domain.repository.KassenbuchRecordRepository
import org.example.project.features.kassenbuch.domain.service.KassenbuchEntryViewLoader
import org.example.project.features.payment.domain.repository.PaymentRepository
import org.example.project.features.payment.domain.repository.PaymentTypeRepository
import org.example.project.features.setup.domain.repository.ShopInfoRepository
import org.example.project.features.setup.domain.repository.VatRepository
import org.example.project.features.voucher.domain.repository.VoucherRedeemRepository
import org.example.project.features.voucher.domain.repository.VoucherRepository
import org.example.project.features.zBon.domain.EmployeeTipPayoutLedger
import org.example.project.features.zBon.domain.models.ZBonRecord
import org.example.project.features.zBon.domain.repository.ZBonRecordRepository
import org.example.project.features.zBon.domain.repository.ZBonSummaryRepository
import java.util.UUID

/**
 * Reads the [ZBonView] of a stored closing as records. Non-suspend and never opens a transaction: call it inside the
 * caller's (`Transactor.run`) and map the view after.
 *
 * The foreign keys make every looked-up row exist (the shop, the closer, each summary's employee, each `vat` and
 * `payment_type`, each redemption's payment); a miss is a 500, as a missing entity was.
 */
class ZBonViews(
    private val zBons: ZBonRecordRepository,
    private val summaries: ZBonSummaryRepository,
    private val shops: ShopInfoRepository,
    private val employees: EmployeeRepository,
    private val vats: VatRepository,
    private val paymentTypes: PaymentTypeRepository,
    private val payments: PaymentRepository,
    private val vouchers: VoucherRepository,
    private val redeems: VoucherRedeemRepository,
    private val kassenbuch: KassenbuchRecordRepository,
    private val kassenbuchViews: KassenbuchEntryViewLoader,
    private val ledger: EmployeeTipPayoutLedger,
) {
    /** The view of the closing with [id], or null when there is none. */
    fun load(
        id: Long,
        withKassenbuch: Boolean,
        withTipPayouts: Boolean,
    ): ZBonView? = zBons.findById(id)?.let { load(it, withKassenbuch, withTipPayouts) }

    /**
     * The view of [z]. [withKassenbuch] reads the entries the closing swept or booked, [withTipPayouts] its tip-payout
     * positions; without them the view carries null and an empty list.
     */
    fun load(
        z: ZBonRecord,
        withKassenbuch: Boolean,
        withTipPayouts: Boolean,
    ): ZBonView = build(z, withKassenbuch, withTipPayouts, SharedReads())

    /**
     * The list reads' views of [zs]: no Kassenbuch entries, no tip positions. The VAT classes, the payment-type names
     * and the closing and summary employees are read once for the whole list instead of once per closing.
     */
    fun loadList(zs: List<ZBonRecord>): List<ZBonView> {
        val shared = SharedReads()
        return zs.map { build(it, withKassenbuch = false, withTipPayouts = false, shared = shared) }
    }

    /** The entries with `zbon_id` = [zBonId], in id order: what [load] maps with Kassenbuch, read as records. */
    fun headersOf(zBonId: Long): List<KassenbuchHeaderRecord> {
        val ids = kassenbuch.idsOfZBon(zBonId)
        val headers = kassenbuch.findHeaders(ids)
        return ids.map { headers.getValue(it) }
    }

    private fun build(
        z: ZBonRecord,
        withKassenbuch: Boolean,
        withTipPayouts: Boolean,
        shared: SharedReads,
    ): ZBonView {
        val employeeSummaries = summaries.employeeSummariesOf(z.id)
        val taxGroups = summaries.taxGroupsOf(z.id)
        val paymentSummaries = summaries.paymentSummariesOf(z.id)
        val breakdowns = summaries.breakdownsOf(employeeSummaries.map { it.id })
        val closingVouchers = vouchers.byZBon(z.id)
        val closingRedeems = redeems.byZBon(z.id)
        val paymentTypeIds = paymentSummaries.map { it.paymentTypeId } + breakdowns.values.flatten().map { it.paymentTypeId }
        return ZBonView(
            zBon = z,
            shop = shops.findById(z.shopInfoId) ?: error("Shop ${z.shopInfoId} of Z-Bon ${z.id} not found"),
            employee = shared.employee(z.employeeId),
            taxGroups = taxGroups,
            vats = if (taxGroups.isEmpty()) emptyMap() else shared.vats,
            paymentSummaries = paymentSummaries,
            paymentTypeNames = if (paymentTypeIds.isEmpty()) emptyMap() else shared.paymentTypeNames,
            promotionSummaries = summaries.promotionSummariesOf(z.id),
            employeeSummaries = employeeSummaries,
            breakdowns = breakdowns,
            staff = employeeSummaries.map { it.employeeId }.distinct().associateWith(shared::employee),
            vouchers = closingVouchers,
            employeeNumbers = employees.employeeNumbersByIds(closingVouchers.mapNotNull { it.employeeId }.distinct()),
            redeems = closingRedeems,
            paymentBills = payments.billIdsOf(closingRedeems.map { it.paymentId }),
            voucherRemainingValues = vouchers.remainingValuesOf(closingRedeems.mapNotNull { it.voucherId }.distinct()),
            kassenbuch = if (withKassenbuch) kassenbuchOf(z.id) else null,
            tipPositions = if (withTipPayouts) ledger.positions(z, employeeSummaries) else emptyList(),
        )
    }

    /** The entries with `zbon_id` = [zBonId], in id order. */
    private fun kassenbuchOf(zBonId: Long): List<KassenbuchEntryView> = kassenbuchViews.load(headersOf(zBonId))

    /**
     * The reference reads one [load] or [loadList] shares: each is read at most once, and only when a view needs it.
     * They all run in the caller's one transaction, so a closing in a list sees what it would see loaded alone.
     */
    private inner class SharedReads {
        val vats by lazy { this@ZBonViews.vats.findAll().associateBy { it.id } }

        /** Name by id of every payment type. */
        val paymentTypeNames by lazy { paymentTypes.getAllPaymentTypes(includeInactive = true).associate { it.id to it.name } }

        private val employeesById = HashMap<UUID, EmployeeRecord>()

        fun employee(id: UUID): EmployeeRecord = employeesById.getOrPut(id) { employees.getEmployeeById(id) ?: error("Employee $id of a Z-Bon not found") }
    }
}
