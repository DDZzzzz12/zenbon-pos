package org.example.project.features.zBon.mapper

import org.example.project.core.domain.dto.report.ZBonDto
import org.example.project.core.domain.enums.employee.EmployeeRole
import org.example.project.features.employee.domain.models.EmployeeRecord
import org.example.project.features.kassenbuch.mapper.toGroupedSummaryDto
import org.example.project.features.payment.domain.models.VatRecord
import org.example.project.features.terminal.domain.TerminalEmployee
import org.example.project.features.voucher.domain.models.VoucherRecord
import org.example.project.features.voucher.mapper.toResponse
import org.example.project.features.voucher.mapper.toSummeryResponse
import org.example.project.features.zBon.data.service.ZBonView
import org.example.project.features.zBon.data.service.ZBonViews
import org.example.project.features.zBon.domain.EmployeeTipPayoutLedger
import org.example.project.features.zBon.domain.ZBonOwnerTipRule
import org.example.project.features.zBon.domain.models.EmployeeZBonSummaryRecord
import org.example.project.features.zBon.domain.models.TaxGroupRecord
import org.example.project.features.zBon.domain.models.ZBonPromotionSummaryRecord
import org.example.project.features.zBon.domain.models.ZBonRecord
import org.example.project.utils.formatter.formatDecimal
import org.example.project.utils.formatter.toDecimalString
import org.example.project.utils.toBigDecimal
import java.math.BigDecimal
import java.util.UUID

/**
 * The Z-Bon response of a stored closing, from its [ZBonView]. Reads only the view, so it needs no transaction. The
 * view's Kassenbuch entries and tip positions are mapped when [ZBonViews.load] read them; otherwise the response
 * carries none.
 *
 * [currency] is the shop's configured ISO 4217 code, resolved once per request by the calling service. It is only
 * consumed by the nested Kassenbuch summaries, which carry it as a response field; it is required rather than
 * defaulted so no caller can silently fall back to "EUR".
 */
fun ZBonView.toResponseDto(currency: String): ZBonDto.ZBonResponseDto {
    val legacyClosing = ZBonOwnerTipRule.isLegacyClosing(zBon, employeeSummaries) { staff.getValue(it).role }
    return responseDto(
        z = zBon,
        parts =
            ZBonResponseParts(
                identity = shopIdentity(),
                employeeNumber = employee.employeeNumber,
                vatGroups = taxGroups.map { it.toResponseDto(vats.getValue(it.vatId)) },
                paymentSummary = paymentSummaries.map { paymentSummaryDto(paymentTypeNames.getValue(it.paymentTypeId), it.currency, it.amount) },
                promotionBreakdown = promotionSummaries.map { it.toPromotionBreakdownDto() },
                employeeSummaries = employeeSummaries.map { it.toResponseDto(this, legacyClosing) },
                vouchers = vouchers.map { it.toSummeryResponse(employeeNumbers.getValue(issuerOf(it))) },
                voucherRedeems =
                    redeems.map { redeem ->
                        redeem.toResponse(
                            billId = paymentBills.getValue(redeem.paymentId),
                            voucherRemainingValue = redeem.voucherId?.let { voucherRemainingValues[it] },
                        )
                    },
                kassenbuch = kassenbuch?.map { it.toGroupedSummaryDto(currency) },
                tipPayouts = tipPositions.map { it.toStatusDto() },
            ),
    )
}

/** The response's body: the field order, the formatting and the employee-tip total. */
private fun responseDto(
    z: ZBonRecord,
    parts: ZBonResponseParts,
): ZBonDto.ZBonResponseDto {
    // Employee tips only: an owner tip is revenue and is reported as `adminTip`, so the tip block's
    // total must equal the sum of exactly the summaries it lists (those not marked ownerTip).
    val employeeTipSummaries = parts.employeeSummaries.filterNot { it.ownerTip }
    val totalTips =
        if (employeeTipSummaries.isNotEmpty()) {
            employeeTipSummaries.sumOf { it.amount.toBigDecimalOrNull() ?: BigDecimal.ZERO }
        } else {
            null
        }
    val identity = parts.identity

    return ZBonDto.ZBonResponseDto(
        id = z.id,
        zbonNummer = z.zbonNummer,
        shopInfoId = z.shopInfoId,
        shopName = identity.name,
        shopAddress = identity.address,
        shopCity = identity.city,
        shopZipCode = identity.zipCode,
        shopCountry = identity.country,
        shopTaxNumber = identity.taxNumber,
        employeeNumber = parts.employeeNumber,
        startTime = z.startTime.toString(),
        endTime = z.endTime.toString(),
        cancelledAmount = formatDecimal(z.cancelledAmount),
        refundAmount = formatDecimal(z.refundAmount),
        stornoBillCount = z.stornoBillCount,
        rebookStornoCount = z.rebookStornoCount,
        rebookStornoAmount = formatDecimal(z.rebookStornoAmount),
        totalDiscounts = formatDecimal(z.totalDiscounts),
        totalPromotions = formatDecimal(z.totalPromotions),
        promotionBreakdown = parts.promotionBreakdown,
        adminTip = formatDecimal(z.adminTipRevenue),
        totalRevenue = formatDecimal(z.totalPosRevenue),
        totalReceivableCleared = formatDecimal(z.totalReceivableCleared),
        openingBalance = formatDecimal(z.openingBalance),
        expenses = formatDecimal(z.expenses),
        closingBalance = formatDecimal(z.closingBalance),
        createdAt = z.createdAt.toString(),
        vatGroups = parts.vatGroups,
        paymentSummary = parts.paymentSummary,
        employeeSummaries = parts.employeeSummaries,
        vouchers = parts.vouchers,
        voucherRedeems = parts.voucherRedeems,
        totalEmployeeTips = totalTips?.let { formatDecimal(it) },
        trainingRevenue = formatDecimal(z.trainingRevenue),
        trainingBillCount = z.trainingBillCount,
        kassenbuchSummaryDto = parts.kassenbuch,
        tipPayouts = parts.tipPayouts,
    )
}

/** A voucher's issuing employee; a voucher with none is refused, as base's `getEmployee` refused it. */
private fun issuerOf(voucher: VoucherRecord): UUID =
    requireNotNull(voucher.employeeId) { "Cannot determine employee: order, bill, and duplicatedFromBill are all null" }

/**
 * The shop identity this closing was taken under.
 *
 * A closing snapshots the shop's Stammdaten when it is created (`ZBonOpening.open`, audit KABS-2), or when the shop is
 * edited before the snapshot existed (`freezeUnsnapshottedClosings`). `GET /api/z-bon/{id}` used to ignore that and
 * render the CURRENT `shop_info` row, so an old Z-Bon — and its PDF re-render and reprint, which are built from this
 * DTO — silently moved to the shop's new address after an edit while the DSFinV-K export of the same closing kept the
 * old one.
 *
 * `stammName` is the "snapshot present" discriminator, exactly as in the export. The record is taken **whole** from
 * one source, never coalesced per field: a snapshot whose optional street or tax number is empty was empty at closing
 * time, and filling it from today's row would mix two identities in one header. Only a closing with no snapshot at all
 * falls back to the live row, the view's shop row. Needs no transaction.
 */
fun ZBonView.shopIdentity(): ZBonShopIdentity =
    identityOf(zBon) {
        liveIdentity(
            name = shop.shopName,
            address = shop.shopAddress,
            city = shop.shopCity,
            zipCode = shop.zipCode,
            country = shop.shopCountry,
            taxNumber = shop.shopTaxNumber,
        )
    }

/** The snapshot whole when [z] has one, else [live] (read only then). */
private fun identityOf(
    z: ZBonRecord,
    live: () -> ZBonShopIdentity,
): ZBonShopIdentity {
    val snapshotName = z.stammName ?: return live()
    return ZBonShopIdentity(
        name = snapshotName,
        address = z.stammStrasse.orEmpty(),
        city = z.stammOrt.orEmpty(),
        zipCode = z.stammPlz.orEmpty(),
        country = z.stammLand.orEmpty(),
        taxNumber = z.stammStnr.orEmpty(),
    )
}

@Suppress("LongParameterList") // the six identity fields of the live shop row
private fun liveIdentity(
    name: String,
    address: String,
    city: String,
    zipCode: Int,
    country: String,
    taxNumber: String?,
) = ZBonShopIdentity(
    name = name,
    address = address,
    city = city,
    zipCode = zipCode.toString(),
    country = country,
    taxNumber = taxNumber ?: "",
)

/**
 * One employee summary over [view]'s staff and breakdowns. [legacyClosing]: whether the closing predates summaries
 * carrying employee tips only ([ZBonOwnerTipRule.isLegacyClosing]); only then can a summary's tip be the owner's.
 */
private fun EmployeeZBonSummaryRecord.toResponseDto(
    view: ZBonView,
    legacyClosing: Boolean,
): ZBonDto.EmployeeZBonSummaryResponseDto {
    val emp = view.staff.getValue(employeeId)
    return summaryDto(
        id = id,
        tips = tips,
        totalRevenue = totalRevenue,
        employeeNumber = emp.employeeNumber,
        employeeName = emp.zBonDisplayName(),
        role = emp.role,
        paymentBreakdown =
            view.breakdowns[id].orEmpty().map {
                breakdownDto(view.paymentTypeNames.getValue(it.paymentTypeId), it.currency, it.amount)
            },
        legacyClosing = legacyClosing,
    )
}

/** The summary's body. */
@Suppress("LongParameterList") // the summary's fields
private fun summaryDto(
    id: Long,
    tips: BigDecimal,
    totalRevenue: BigDecimal,
    employeeNumber: String,
    employeeName: String,
    role: EmployeeRole,
    paymentBreakdown: List<ZBonDto.EmployeeZBonPaymentBreakdownResponseDto>,
    legacyClosing: Boolean,
): ZBonDto.EmployeeZBonSummaryResponseDto =
    ZBonDto.EmployeeZBonSummaryResponseDto(
        id = id,
        employeeNumber = employeeNumber,
        employeeName = employeeName,
        role = role.name,
        amount = tips.toDecimalString(),
        totalRevenue = totalRevenue.toDecimalString(),
        paymentBreakdown = paymentBreakdown,
        ownerTip = ZBonOwnerTipRule.summaryCarriesOwnerTip(role, legacyClosing),
    )

/**
 * How a closing names an employee: the personnel record's "first last" when `employees.info_id` finds an
 * `employee_info` row, else the username; a name that reads "Unknown" by the employee number. The shared login-less
 * device account has no personnel record by design, so a station's revenue used to be headed `terminal-device` on the
 * Z-Bon; it gets the account's own internal label instead. Not [EmployeeRecord.fullName], which reads `info_id` alone
 * and so names an employee whose `info_id` points at no row "null null" where base fell back to the username.
 * (`first_name` is NOT NULL, so a null [EmployeeRecord.infoFirstName] means no row was joined.)
 */
fun EmployeeRecord.zBonDisplayName(): String =
    zBonDisplayName(
        username = username,
        fullName = infoFirstName?.let { "$it $infoLastName" } ?: username,
        employeeNumber = employeeNumber,
    )

private fun zBonDisplayName(
    username: String,
    fullName: String,
    employeeNumber: String,
): String =
    if (TerminalEmployee.isDeviceAccount(username)) {
        TerminalEmployee.DISPLAY_NAME
    } else {
        fullName.takeIf { it != "Unknown" } ?: employeeNumber
    }

/** One employee's tip-payout position as the Z-Bon detail and the payout answer carry it. */
fun EmployeeTipPayoutLedger.Position.toStatusDto(): ZBonDto.EmployeeTipPayoutStatusDto =
    ZBonDto.EmployeeTipPayoutStatusDto(
        employeeId = employee.id.toString(),
        employeeNumber = employee.employeeNumber,
        employeeName = employee.zBonDisplayName(),
        tipTotal = tipTotal.toDecimalString(),
        paidOut = paidOut.toDecimalString(),
        remaining = remaining.toDecimalString(),
        payouts =
            records.map {
                ZBonDto.TipPayoutRecordDto(
                    kassenbuchHeaderId = it.kassenbuchHeaderId,
                    belegNr = it.belegNr,
                    amount = it.amount.toDecimalString(),
                    createdAt = it.createdAt.toString(),
                    reversed = it.reversed,
                    payoutId = it.payoutId,
                    method = it.method,
                )
            },
    )

private fun breakdownDto(
    paymentName: String,
    currency: String,
    amount: BigDecimal,
): ZBonDto.EmployeeZBonPaymentBreakdownResponseDto =
    ZBonDto.EmployeeZBonPaymentBreakdownResponseDto(
        paymentName = paymentName,
        currency = currency,
        amount = formatDecimal(amount),
    )

/** A closing's VAT group; [vat] is the row's `vat` (its rate is a fraction, shown ×100). */
fun TaxGroupRecord.toResponseDto(vat: VatRecord): ZBonDto.VatGroupResponseDto =
    vatGroupDto(
        vatRate = vat.vatRate.toBigDecimal(),
        vatClass = vat.vatClass,
        netAmount = netAmount,
        vatAmount = vatAmount,
        grossAmount = grossAmount,
    )

private fun vatGroupDto(
    vatRate: BigDecimal,
    vatClass: String,
    netAmount: BigDecimal,
    vatAmount: BigDecimal,
    grossAmount: BigDecimal,
): ZBonDto.VatGroupResponseDto =
    ZBonDto.VatGroupResponseDto(
        vatRate = formatDecimal(vatRate.multiply(BigDecimal(100))),
        vatClass = vatClass,
        netAmount = formatDecimal(netAmount),
        vatAmount = formatDecimal(vatAmount),
        grossAmount = formatDecimal(grossAmount),
    )

private fun paymentSummaryDto(
    paymentName: String,
    currency: String,
    amount: BigDecimal,
): ZBonDto.PaymentsSummaryResponseDto =
    ZBonDto.PaymentsSummaryResponseDto(
        paymentName = paymentName,
        currency = currency,
        amount = formatDecimal(amount),
    )

fun ZBonPromotionSummaryRecord.toPromotionBreakdownDto(): ZBonDto.PromotionBreakdownDto =
    promotionBreakdownDto(promotionId, promotionName, discountType, timesApplied, totalDeducted)

private fun promotionBreakdownDto(
    promotionId: Long,
    promotionName: String,
    discountType: String,
    timesApplied: Int,
    totalDeducted: BigDecimal,
): ZBonDto.PromotionBreakdownDto =
    ZBonDto.PromotionBreakdownDto(
        promotionId = promotionId,
        promotionName = promotionName,
        discountType = discountType,
        timesApplied = timesApplied,
        totalDeducted = formatDecimal(totalDeducted),
    )
