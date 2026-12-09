/**
 * Voucher record to DTO mapping functions.
 *
 * Provides conversion methods for voucher records to their corresponding DTOs
 * for API responses and data transfer operations. Handles voucher data transformation
 * including value calculations and redemption status.
 *
 * @since 1.0.0
 * @author Generated with Claude Code
 */
package org.example.project.features.voucher.mapper

import org.example.project.core.domain.dto.voucher.VoucherDto
import org.example.project.features.voucher.domain.models.VoucherRecord
import org.example.project.utils.formatter.formatDecimal
import org.example.project.utils.toBigDecimal

/**
 * Converts a [VoucherRecord] to its response. [employeeNumber] is the issuing employee's number (resolved
 * from [VoucherRecord.employeeId] by the caller); a voucher whose line reaches no employee cannot be listed.
 */
fun VoucherRecord.toResponse(
    employeeNumber: String?,
    tableSessionId: Long? = null,
    currency: String,
): VoucherDto.VoucherResponseDto {
    requireNotNull(employeeNumber) { "Cannot determine employee: order, bill, and duplicatedFromBill are all null" }
    return VoucherDto.VoucherResponseDto(
        id = this.id,
        sessionId = tableSessionId,
        voucherNumber = this.voucherNumber,
        orderItemId = this.orderItemId,
        employeeNumber = employeeNumber,
        originalValue = formatDecimal(this.originalValue.toBigDecimal()),
        remainingValue = formatDecimal(this.remainingValue.toBigDecimal()),
        totalRedeemed = formatDecimal(this.totalRedeemed.toBigDecimal()),
        isFullyRedeemed = this.isFullyRedeemed,
        createdAt = this.createdAt.toString(),
        fullyRedeemedAt = this.fullyRedeemedAt?.toString(),
        status = this.status.name,
        invalidationReason = this.invalidationReason,
        invalidatedAt = this.invalidatedAt?.toString(),
        invalidationSource = this.invalidationSource?.name,
        currency = currency,
    )
}

/**
 * Converts VoucherStatistics to VoucherStatisticsDto.
 */
fun VoucherDto.VoucherStatistics.toDto(currency: String = "EUR"): VoucherDto.VoucherStatisticsDto =
    VoucherDto.VoucherStatisticsDto(
        totalVouchers = this.totalVouchers,
        activeVouchers = this.activeVouchers,
        fullyRedeemedVouchers = this.fullyRedeemedVouchers,
        totalValueIssued = this.totalValueIssued,
        totalValueRedeemed = this.totalValueRedeemed,
        totalValueRemaining = this.totalValueRemaining,
        invalidatedVouchers = this.invalidatedVouchers,
        totalValueInvalidated = this.totalValueInvalidated,
        currency = currency,
    )
