package org.example.project.features.voucher.mapper

import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.dto.voucher.VoucherDto
import org.example.project.core.domain.models.setup.VoucherSourceType
import org.example.project.features.voucher.domain.models.VoucherRecord
import org.example.project.features.voucher.domain.models.VoucherRedeemRecord
import org.example.project.money.Decimal
import org.example.project.utils.formatter.formatDecimal
import org.example.project.utils.formatter.toDecimalString
import org.example.project.utils.toBigDecimal
import java.math.BigDecimal

// The voucher DTO mappers the Z-Bon response needs. They live in the ecr data tier (not beside VoucherMapper in
// :ecr-voucher) because the fiscal server tier may not depend on another area's server tier.

/**
 * The voucher's summary in the Z-Bon response. [employeeNumber] is the number of [VoucherRecord.employeeId], the
 * employee reached through the voucher's order line (its order, else its bill, else the bill it was duplicated from),
 * resolved by the caller.
 */
fun VoucherRecord.toSummeryResponse(employeeNumber: String) =
    summeryResponse(
        id = this.id,
        voucherNumber = this.voucherNumber,
        originalValue = this.originalValue.toBigDecimal(),
        employeeNumber = employeeNumber,
    )

private fun summeryResponse(
    id: Long,
    voucherNumber: String,
    originalValue: BigDecimal,
    employeeNumber: String,
) = VoucherDto.VoucherSummeryDto(
    id = id,
    voucherNumber = voucherNumber,
    originalValue = originalValue.toDecimalString(),
    employeeNumber = employeeNumber,
)

/**
 * The redemption as its RedeemVoucherResponse DTO. [billId] is the bill of the redemption's payment and
 * [voucherRemainingValue] the voucher's remaining value (null for a redemption without a voucher row), both resolved
 * by the caller.
 */
fun VoucherRedeemRecord.toResponse(
    billId: Long,
    voucherRemainingValue: Decimal?,
): VoucherDto.RedeemVoucherResponse =
    redeemResponse(
        id = this.id,
        voucherNumber = this.voucherNumber,
        voucherSource = this.voucherType,
        redeemAmount = this.redeemAmount.toBigDecimal(),
        voucherRemainingValue = voucherRemainingValue?.toBigDecimal(),
        redeemedAt = this.redeemedAt,
        billId = billId,
        paymentId = this.paymentId,
    )

/** The redemption response body. */
@Suppress("LongParameterList") // the response's fields
private fun redeemResponse(
    id: Long,
    voucherNumber: String,
    voucherSource: VoucherSourceType,
    redeemAmount: BigDecimal,
    voucherRemainingValue: BigDecimal?,
    redeemedAt: LocalDateTime,
    billId: Long,
    paymentId: Long,
): VoucherDto.RedeemVoucherResponse =
    VoucherDto.RedeemVoucherResponse(
        id = id,
        voucherNumber = voucherNumber,
        voucherSource = voucherSource,
        redeemedAmount = formatDecimal(redeemAmount),
        remainingValue = voucherRemainingValue?.toDecimalString(),
        redeemedAt = redeemedAt.toString(),
        billId = billId,
        paymentId = paymentId,
    )
