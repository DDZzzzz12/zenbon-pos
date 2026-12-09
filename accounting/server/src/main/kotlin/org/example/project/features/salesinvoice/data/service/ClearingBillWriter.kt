package org.example.project.features.salesinvoice.data.service

import io.ktor.http.HttpStatusCode
import org.example.project.core.domain.enums.bill.PaymentStatus
import org.example.project.core.domain.enums.bill.TipRecipient
import org.example.project.core.error.PosErrorCode
import org.example.project.features.bill.data.service.BillNumberTracker
import org.example.project.features.bill.data.service.BillSigner
import org.example.project.features.bill.data.service.BillWriteConflict
import org.example.project.features.bill.domain.models.BillSigning
import org.example.project.features.bill.domain.models.NewBill
import org.example.project.features.bill.domain.models.NewPayment
import org.example.project.features.bill.domain.repository.BillRepository
import org.example.project.features.bill.domain.repository.BillVatDetailRepository
import org.example.project.features.bill.mapper.forSale
import org.example.project.features.payment.domain.repository.PaymentRepository
import org.example.project.features.payment.domain.repository.PaymentTypeRepository
import org.example.project.features.payment.domain.requireActivePaymentType
import org.example.project.infrastructure.errors.PosException
import org.example.project.money.Decimal
import org.example.project.utils.builder.KassenbelegInput
import org.example.project.utils.builder.ProcessDataBuilder
import java.math.BigDecimal

/**
 * The till clearing bill's side of ecr: the only accounting class holding ecr bill-write symbols. Every method but
 * [sign] runs on the caller's write transaction and opens none.
 *
 * The bill and its payment go through ecr's record ports ([BillRepository.insert] with `clearsSalesInvoiceId`,
 * [PaymentRepository.insert]); the number through [BillRepository.generatedBillNumber] (the month row's increment,
 * with ecr's inline seed under `EcrLocks.BILL_NUMBER_SEED` on a missing month), claimed in [BillNumberTracker]. The
 * payload is [ProcessDataBuilder.buildKassenbeleg] of `KassenbelegInput.forSale` over the bill, VAT and payment
 * records re-read after the insert, the function `TsePendingSweeper` replays, so the live and the swept payload are
 * one function of the stored rows. The signing is
 * ecr's [BillSigner], the one bill signing path: the outcome is recorded in its own transaction under `NonCancellable`.
 */
class ClearingBillWriter(
    private val bills: BillRepository,
    private val payments: PaymentRepository,
    private val paymentTypes: PaymentTypeRepository,
    private val signer: BillSigner,
    private val vatDetails: BillVatDetailRepository,
) {
    /** The bill [billId] the receivable was opened on, or null when the invoice names none or it is gone. */
    fun originalOf(billId: Long?): ClearingOriginal? =
        billId?.let(bills::findRecord)?.let { ClearingOriginal(tableSessionId = it.tableSessionId, isTraining = it.isTraining) }

    /** Refuses a missing or deactivated tender, and one that opens a receivable rather than settling one. */
    fun requireSettlingTender(paymentTypeId: Long) {
        val paymentType = requireActivePaymentType(paymentTypes, paymentTypeId)
        if (paymentType.createsReceivable) {
            throw PosException(
                PosErrorCode.SALES_INVOICE_TENDER_NOT_SETTLING,
                HttpStatusCode.Conflict,
                "Tender '${paymentType.name}' opens a receivable rather than settling one",
            )
        }
    }

    /**
     * Draws the clearing bill's number and claims it in the shared tracker, as the bill create does: drawn once,
     * because each draw advances the month's counter row, and a refused claim aborts (and so rolls back) instead of
     * drawing again. The caller releases the claim with [release] once its transaction has ended.
     */
    fun reserveNumber(): String {
        val billNumber = bills.generatedBillNumber()
        if (BillNumberTracker.reserve(billNumber)) return billNumber
        throw PosException(
            PosErrorCode.BILL_NUMBER_COLLISION,
            HttpStatusCode.Conflict,
            "Clearing bill number $billNumber is already claimed by a pending transaction; retry the request",
        )
    }

    /** Writes [clearing]'s bill (unsigned, `PENDING`) and its one completed payment; returns the bill id. */
    fun write(clearing: ClearingBill): Long {
        val amount = clearing.amount.toMoney()
        val zero = Decimal.parse("0")
        val billId =
            bills.insert(
                NewBill(
                    billNumber = clearing.billNumber,
                    employeeId = clearing.employeeId,
                    // The column default the entity write relied on.
                    tipRecipient = TipRecipient.EMPLOYEE,
                    tableSessionId = clearing.original.tableSessionId,
                    billAmount = amount,
                    discountAmount = zero,
                    promotionAmount = zero,
                    paidAmount = amount,
                    tips = zero,
                    startTime = clearing.at,
                    endTime = clearing.at,
                    isTraining = clearing.original.isTraining,
                    terminalId = clearing.terminalId,
                    clearsSalesInvoiceId = clearing.invoiceId,
                ),
            )
        payments.insert(
            NewPayment(
                billId = billId,
                paymentTypeId = clearing.paymentTypeId,
                amount = amount,
                status = PaymentStatus.COMPLETED,
                paymentTime = clearing.at,
                currency = clearing.currency,
                // A clearing tender never opens a receivable: that is exactly requireSettlingTender's refusal.
                createsReceivable = false,
            ),
        )
        return billId
    }

    /** The Kassenbeleg payload of the written bill [billId], from its stored rows. */
    fun processDataOf(billId: Long): String =
        ProcessDataBuilder.buildKassenbeleg(
            KassenbelegInput.forSale(
                checkNotNull(bills.findRecord(billId)) { "Clearing bill $billId vanished" },
                vatDetails.byBill(billId),
                payments.byBill(billId),
            ),
        )

    /** A numbering conflict of the clearing bill's transaction as 409 `BILL_NUMBER_COLLISION`, else null. */
    fun conflictOrNull(e: Throwable): PosException? = BillWriteConflict.toConflictOrNull(e)

    /** Releases the claim on [billNumber]; called after the clearing bill's transaction ended, either way. */
    fun release(billNumber: String) = BillNumberTracker.release(billNumber)

    /**
     * Signs the committed clearing bill through ecr's [BillSigner] and records the outcome on it. Under the FAIL policy
     * throws 503 `TSE_SIGNING_FAILED` ("TSE signing failed for bill <n>") after the outcome was recorded.
     */
    suspend fun sign(signing: ClearingBillSigning) {
        signer.signOrQueue(
            BillSigning(
                billId = signing.billId,
                billNumber = signing.billNumber,
                processData = signing.processData,
                clientId = signing.clientId,
                logTag = "SalesInvoiceServiceImpl.settleAtTill",
            ),
        )
    }

    private fun BigDecimal.toMoney(): Decimal = Decimal.parse(toPlainString())
}
