package org.example.project.features.zBon.mapper

import org.example.project.core.domain.dto.kassenbuch.KassenbuchDto
import org.example.project.core.domain.dto.report.ZBonDto
import org.example.project.core.domain.dto.voucher.VoucherDto

/**
 * The already-mapped parts of a Z-Bon response that the entity and the record form of `toResponseDto` each build their
 * own way, handed to the one body that assembles the response. [kassenbuch] is null when the caller did not ask for
 * the Kassenbuch summaries.
 */
internal data class ZBonResponseParts(
    val identity: ZBonShopIdentity,
    val employeeNumber: String,
    val vatGroups: List<ZBonDto.VatGroupResponseDto>,
    val paymentSummary: List<ZBonDto.PaymentsSummaryResponseDto>,
    val promotionBreakdown: List<ZBonDto.PromotionBreakdownDto>,
    val employeeSummaries: List<ZBonDto.EmployeeZBonSummaryResponseDto>,
    val vouchers: List<VoucherDto.VoucherSummeryDto>,
    val voucherRedeems: List<VoucherDto.RedeemVoucherResponse>,
    val kassenbuch: List<KassenbuchDto.KassenbuchGroupedSummaryDto>?,
    val tipPayouts: List<ZBonDto.EmployeeTipPayoutStatusDto>,
)
