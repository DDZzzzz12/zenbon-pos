/**
 * Payment to DTO mapping functions.
 *
 * Converts a bill's payment rows ([BillPaymentView], read from a `Payment` entity or a `PaymentRecord`) to their
 * DTOs for API responses: amount, type and transaction details.
 *
 * @since 1.0.0
 * @author Generated with Claude Code
 */
package org.example.project.features.payment.mapper

import org.example.project.core.domain.dto.payment.PaymentDto
import org.example.project.features.bill.mapper.BillPaymentView
import org.example.project.utils.formatter.formatDecimal

/** A bill's payment row as its PaymentResponse DTO. */
fun BillPaymentView.toResponse(): PaymentDto.PaymentResponse =
    PaymentDto.PaymentResponse(
        id = this.id,
        amount = formatDecimal(this.amount),
        paymentTypeId = this.paymentTypeId,
        paymentTypeName = this.paymentTypeName,
        paymentTypeEN = this.paymentTypeEn,
        paymentTypeCH = this.paymentTypeCh,
        billId = this.billId,
        createdAt = this.paymentTime.toString(),
        paymentStatus = this.paymentStatus,
        createsReceivable = this.createsReceivable,
    )

/** A bill's payment row as the list row's PaymentSummary. */
fun BillPaymentView.toSummeryDto(): PaymentDto.PaymentSummary =
    PaymentDto.PaymentSummary(
        amount = formatDecimal(this.amount),
        paymentTypeDE = this.paymentTypeName,
        paymentTypeCH = this.paymentTypeCh,
        paymentTypeEN = this.paymentTypeEn,
    )
