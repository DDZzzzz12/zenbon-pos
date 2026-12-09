package org.example.project.features.bill.mapper

import org.example.project.core.domain.enums.tse.BonType
import org.example.project.features.bill.domain.models.BillRecord
import org.example.project.features.bill.domain.models.BillVatDetailRecord
import org.example.project.features.payment.domain.models.PaymentRecord
import org.example.project.utils.NonTaxableTipCarrier
import org.example.project.utils.builder.KassenbelegInput
import org.example.project.utils.builder.KassenbelegPayment
import org.example.project.utils.builder.KassenbelegVatRow
import org.example.project.utils.toBigDecimal
import java.math.BigDecimal

/**
 * The Kassenbeleg of a forward sale from its stored rows: the training flag picks the Bon type, the VAT rows and
 * payments go in as stored, and an EMPLOYEE tip outside the VAT rows goes to the 5th slot ([NonTaxableTipCarrier]).
 * Its Kassenbeleg is `ProcessDataBuilder.buildKassenbeleg`; the fiscal sweeper replays it.
 */
fun KassenbelegInput.Companion.forSale(
    bill: BillRecord,
    vat: List<BillVatDetailRecord>,
    payments: List<PaymentRecord>,
): KassenbelegInput =
    KassenbelegInput(
        bonType = bonTypeOf(bill),
        vatRows = vat.map(::vatRowOf),
        payments = payments.map(::paymentOf),
        nonTaxableExtra =
            NonTaxableTipCarrier.outsideVatDetails(
                tipRecipient = bill.tipRecipient,
                tips = bill.tips.toBigDecimal(),
                paidAmount = bill.paidAmount.toBigDecimal(),
                vatTotals = vat.map { it.totalAmount.toBigDecimal() },
            ),
    )

/**
 * The Kassenbeleg of the Storno of [original]: the Bon type follows the original's training flag, the rows are the
 * reverse bill's ([reverseVat]) and the payments the ones it refunded ([refunded], signed negative), and the 5th slot
 * carries the original's non-taxable tip, negated — the same formula the DSFinV-K export uses for the Storno's key-5
 * row. [originalVatTotals] are the gross totals of the original's VAT rows.
 */
fun KassenbelegInput.Companion.forStorno(
    original: BillRecord,
    originalVatTotals: List<BigDecimal>,
    reverseVat: List<BillVatDetailRecord>,
    refunded: List<PaymentRecord>,
): KassenbelegInput =
    KassenbelegInput(
        bonType = bonTypeOf(original),
        vatRows = reverseVat.map(::vatRowOf),
        payments = refunded.map(::paymentOf),
        nonTaxableExtra =
            NonTaxableTipCarrier
                .outsideVatDetails(
                    tipRecipient = original.tipRecipient,
                    tips = original.tips.toBigDecimal(),
                    paidAmount = original.paidAmount.toBigDecimal(),
                    vatTotals = originalVatTotals,
                ).negate(),
    )

private fun bonTypeOf(bill: BillRecord): BonType = if (bill.isTraining) BonType.AV_TRAINING else BonType.BELEG

private fun vatRowOf(row: BillVatDetailRecord): KassenbelegVatRow = KassenbelegVatRow(rate = row.vatRate.toBigDecimal(), total = row.totalAmount.toBigDecimal())

private fun paymentOf(payment: PaymentRecord): KassenbelegPayment =
    KassenbelegPayment(
        amount = payment.amount.toBigDecimal(),
        refunded = payment.refundedBillId != null,
        isVoucher = payment.isVoucher,
        isCash = payment.isCash,
        currency = payment.currency,
    )
