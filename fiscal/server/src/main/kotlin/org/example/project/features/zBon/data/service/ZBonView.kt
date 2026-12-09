package org.example.project.features.zBon.data.service

import org.example.project.features.employee.domain.models.EmployeeRecord
import org.example.project.features.kassenbuch.domain.models.KassenbuchEntryView
import org.example.project.features.payment.domain.models.VatRecord
import org.example.project.features.setup.domain.models.ShopInfoRecord
import org.example.project.features.voucher.domain.models.VoucherRecord
import org.example.project.features.voucher.domain.models.VoucherRedeemRecord
import org.example.project.features.zBon.domain.EmployeeTipPayoutLedger
import org.example.project.features.zBon.domain.models.EmployeeZBonPaymentBreakdownRecord
import org.example.project.features.zBon.domain.models.EmployeeZBonSummaryRecord
import org.example.project.features.zBon.domain.models.TaxGroupRecord
import org.example.project.features.zBon.domain.models.ZBonPaymentSummaryRecord
import org.example.project.features.zBon.domain.models.ZBonPromotionSummaryRecord
import org.example.project.features.zBon.domain.models.ZBonRecord
import org.example.project.money.Decimal
import java.util.UUID

/**
 * Everything a stored closing's report shows, read as records by [ZBonViews] in one transaction, so the response is
 * mapped with no transaction open. Every list is in id order.
 *
 * The lookup maps resolve what the entity graph used to reach lazily: [vats] by `vat` id for [taxGroups],
 * [paymentTypeNames] by `payment_type` id for [paymentSummaries] and [breakdowns], [staff] for [employeeSummaries],
 * [employeeNumbers] for [vouchers] (their issuing employee), [paymentBills] (payment id → bill id) and
 * [voucherRemainingValues] (voucher id → remaining value) for [redeems].
 *
 * [kassenbuch] holds the entries with `kassenbuch_header.zbon_id` = this closing, null when not asked for; and
 * [tipPositions] its tip-payout positions, empty when not asked for.
 */
data class ZBonView(
    val zBon: ZBonRecord,
    val shop: ShopInfoRecord,
    val employee: EmployeeRecord,
    val taxGroups: List<TaxGroupRecord>,
    val vats: Map<String, VatRecord>,
    val paymentSummaries: List<ZBonPaymentSummaryRecord>,
    val paymentTypeNames: Map<Long, String>,
    val promotionSummaries: List<ZBonPromotionSummaryRecord>,
    val employeeSummaries: List<EmployeeZBonSummaryRecord>,
    val breakdowns: Map<Long, List<EmployeeZBonPaymentBreakdownRecord>>,
    val staff: Map<UUID, EmployeeRecord>,
    val vouchers: List<VoucherRecord>,
    val employeeNumbers: Map<UUID, String>,
    val redeems: List<VoucherRedeemRecord>,
    val paymentBills: Map<Long, Long>,
    val voucherRemainingValues: Map<Long, Decimal>,
    val kassenbuch: List<KassenbuchEntryView>?,
    val tipPositions: List<EmployeeTipPayoutLedger.Position>,
)
