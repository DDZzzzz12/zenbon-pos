package org.example.project.features.bill.mapper

import org.example.project.core.domain.dto.bill.BillDto
import org.example.project.core.domain.dto.tse.TseSigningNoteDto
import org.example.project.core.domain.dto.voucher.VoucherDto
import org.example.project.features.bill.domain.RebookEligibility
import org.example.project.features.bill.domain.RebookFacts
import org.example.project.features.bill.domain.service.BillInvoiceLink
import org.example.project.features.bill.domain.service.LiveBillInvoice
import org.example.project.features.order.mapper.toGroupedOrderItemResponseDto
import org.example.project.features.payment.mapper.toResponse
import org.example.project.features.payment.mapper.toSummeryDto
import org.example.project.features.promotion.mapper.toResponseDto
import org.example.project.utils.formatter.formatDecimal

/**
 * The response body for one bill, whichever source [this] view was read from. [liveInvoice] is the bill's
 * non-cancelled invoice, [tse] its TSE parts and [note] its Nachsignierung note (single-bill reads only).
 */
fun BillView.toResponseDto(
    relations: BillDto.BillRelationsDto,
    liveInvoice: LiveBillInvoice?,
    tse: TseQrParts?,
    note: TseSigningNoteDto?,
): BillDto.BillResponseDto =
    BillDto.BillResponseDto(
        billId = this.id,
        employeeId = this.employeeId.toString(),
        employeeNumber = this.employeeNumber,
        tipRecipient = this.tipRecipient.name,
        tableSessionId = this.tableSessionId,
        tableNumber = this.tableNumber,
        billNumber = this.billNumber,
        billAmount = formatDecimal(this.billAmount),
        discountAmount = formatDecimal(this.discountAmount),
        promotionAmount = formatDecimal(this.promotionAmount),
        promotions = this.promotions.map { it.toResponseDto() },
        paidAmount = formatDecimal(this.paidAmount),
        tips = formatDecimal(this.tips),
        startTime = this.startTime.toString(),
        endTime = this.endTime.toString(),
        deletedBillId = this.deletedBillNumber,
        deletingReason = this.deletingReason,
        voucherRedeem = this.redeems.map { it.toRedeemResponse() },
        tseTransactionId = this.tseTransactionId,
        // B2: in SIMULATION mode the driver returns a fabricated signature ("SIM-<millis>-…") and
        // the literal public key "SIMULATED_PUBLIC_KEY". Anhang I p. 122 makes the QR a SUBSTITUTE
        tseQrCodeContent = tse?.qrContent,
        // What the printed Beleg shows instead of the QR (AEAO Nr. 2.4.4), under the same guard.
        tseReceiptData = tse?.receiptData,
        tseSigningNote = note,
        vatDetails = this.vatRows.map { it.toResponse() },
        orderItems = this.lines.toGroupedOrderItemResponseDto(),
        // A Storno shows what it refunded, every other bill its own payment rows.
        payments = if (this.deletedBillId != null) this.refunds.map { it.toResponse() } else this.payments.map { it.toResponse() },
        // Mirrors rebookBill's guards: a closed day and an ISSUED invoice refuse it as well as the
        // eligibility rule — a draft does not, the rebook deletes it with the Storno.
        isRebookable =
            this.zbonId == null &&
                liveInvoice?.issued != true &&
                RebookEligibility.refusal(this.rebookFacts()) == null,
        stornoReason = this.stornoReason,
        // Mirrors BillServiceImpl.deleteBill's guards: it refuses a closed day, an already-storno'd bill
        // and a bill with an ISSUED invoice (a draft is deleted with the Storno).
        isDeletable =
            this.zbonId == null &&
                this.deletingReason == null &&
                this.deletedBillId == null &&
                liveInvoice?.issued != true,
        firstOrderTseStartTime = tse?.firstOrderTseStart,
        salesInvoiceId = liveInvoice?.id,
        salesInvoiceNumber = liveInvoice?.invoiceNumber,
        salesInvoiceOpenAmount = liveInvoice?.openAmount?.let { formatDecimal(it) },
        relations = relations,
        isTraining = this.isTraining,
    )

/** The [RebookFacts] of a [BillView], the rule the Zahlartwechsel and Storno checks apply. */
fun BillView.rebookFacts(): RebookFacts =
    RebookFacts(
        isStandingSale = this.deletingReason == null && this.deletedBillId == null,
        isVirtualTable = !this.isTakeawayTable && this.isVirtualTable,
        hasVoucherItem = this.hasVoucherItem,
        clearsInvoice = this.clearsSalesInvoiceId != null,
    )

fun BillVatRowView.toResponse(): BillDto.BillVatDetailDto =
    BillDto.BillVatDetailDto(
        id = this.id,
        vatId = this.vatId,
        vatRate = this.vatRate.toDouble(),
        vatAmount = formatDecimal(this.vatAmount),
        netAmount = formatDecimal(this.netAmount),
        totalAmount = formatDecimal(this.totalAmount),
    )

/**
 * The list rows of the bills [ids], in that order, from [views] and [relations], each batch-loaded once for the whole
 * list: a fixed number of queries, never one per row.
 */
fun summaryDtosOf(
    ids: List<Long>,
    invoices: BillInvoiceLink,
    relations: BillRelationLoader,
    views: BillViews,
): List<BillDto.BillSummaryDto> {
    val links = relations.load(ids, invoices)
    val loaded = views.load(ids)
    return ids.map { id -> loaded.getValue(id).toSummaryDto(links.getValue(id)) }
}

/**
 * The list row for one bill. A Storno lists what it refunded, every other bill its own payment rows.
 */
fun BillView.toSummaryDto(relations: BillDto.BillRelationsDto): BillDto.BillSummaryDto {
    val rowPayments = this.refunds.ifEmpty { this.payments }
    return BillDto.BillSummaryDto(
        billId = this.id,
        billNumber = this.billNumber,
        billAmount = formatDecimal(this.billAmount),
        paidAmount = formatDecimal(this.paidAmount),
        paymentType = rowPayments.map { it.toSummeryDto() },
        tips = formatDecimal(this.tips),
        endTime = this.endTime.toString(),
        employeeNumber = this.employeeNumber,
        tableNumber = this.tableNumber,
        tableType = if (this.isVirtualTable) this.locationTypeName else null,
        tableTypeEN = if (this.isVirtualTable) this.locationTypeEnglishName else null,
        tableTypeCH = if (this.isVirtualTable) this.locationTypeChineseName else null,
        relations = relations,
        isTraining = this.isTraining,
    )
}

/** A voucher redemption on a bill as its RedeemVoucherResponse DTO. */
fun BillRedeemView.toRedeemResponse(): VoucherDto.RedeemVoucherResponse =
    VoucherDto.RedeemVoucherResponse(
        id = this.id,
        voucherNumber = this.voucherNumber,
        voucherSource = this.voucherSource,
        redeemedAmount = this.redeemAmount.toString(),
        // A redemption without a voucher row shows "null", as it always has.
        remainingValue = this.remainingValue.toString(),
        redeemedAt = this.redeemedAt.toString(),
        billId = this.billId,
        paymentId = this.paymentId,
    )
