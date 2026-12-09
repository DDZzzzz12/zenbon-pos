package org.example.project.features.bill.domain.models

import org.example.project.core.domain.dto.payment.PaymentDto
import org.example.project.core.domain.dto.promotion.PromotionDto
import org.example.project.core.domain.dto.voucher.VoucherDto
import org.example.project.features.employee.domain.models.EmployeeRecord
import org.example.project.features.table.domain.models.TableSessionRecord
import org.example.project.features.terminal.domain.models.TerminalRecord
import java.math.BigDecimal

/**
 * One sale to write on the caller's transaction: [employee] bills lines [orderItemIds] of [session] for [billAmount]
 * plus [tips], paid by [payments] (the voucher legs redeemed by [voucherRedeems], in order), with [promotionRequests]
 * applied, signed later under [terminal]. [skipSessionCompletion] leaves the session as it is (a Zahlartwechsel's
 * Neubuchung); [rebookBasis] carries what such a Neubuchung takes from its original.
 */
data class SaleWrite(
    val employee: EmployeeRecord,
    val session: TableSessionRecord,
    val orderItemIds: List<Long>,
    val billAmount: BigDecimal,
    val tips: BigDecimal,
    val payments: List<PaymentDto.PaymentRequest>,
    val voucherRedeems: List<VoucherDto.RedeemVoucherRequestDto>,
    val promotionRequests: List<PromotionDto.PromotionApplyRequestDto>,
    val terminal: TerminalRecord,
    val skipSessionCompletion: Boolean = false,
    val rebookBasis: RebookBasis? = null,
)
