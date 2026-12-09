package org.example.project.features.document.domain.models

import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.enums.document.ClearableBookingField
import java.math.BigDecimal

/**
 * A partial edit of an invoice's booking row.
 *
 * **Null means "leave unchanged"**: a null value is never written, so a partial edit cannot wipe a field the
 * caller did not mention, and on create the column keeps its default (null, or `false` for
 * [paymentDunningBlock]). Clearing has to be said: name the field in [clearFields]. The clears are applied
 * **after** the values, so a field both given a value and named for clearing ends up cleared (the service
 * rejects that combination first; the order only makes the outcome deterministic).
 *
 * [paymentDunningBlock] has no [ClearableBookingField]: its column is `NOT NULL DEFAULT FALSE`, so `false`
 * already clears it.
 */
data class InvoiceBookingChange(
    val accountNo: String? = null,
    val bpAccountNo: String? = null,
    val buCode: String? = null,
    val bookingText: String? = null,
    val costCategoryId: String? = null,
    val costCategoryId2: String? = null,
    val costAmount: BigDecimal? = null,
    val typeOfReceivable: String? = null,
    val paymentDunningBlock: Boolean? = null,
    val paidAt: LocalDateTime? = null,
    val clearFields: Set<ClearableBookingField> = emptySet(),
) {
    /** The values the row holds after this change, starting from [current] (or the column defaults when there is none). */
    fun applyTo(current: InvoiceBookingRecord?): InvoiceBookingValues {
        val merged =
            InvoiceBookingValues(
                accountNo = accountNo ?: current?.accountNo,
                bpAccountNo = bpAccountNo ?: current?.bpAccountNo,
                buCode = buCode ?: current?.buCode,
                bookingText = bookingText ?: current?.bookingText,
                costCategoryId = costCategoryId ?: current?.costCategoryId,
                costCategoryId2 = costCategoryId2 ?: current?.costCategoryId2,
                costAmount = costAmount ?: current?.costAmount,
                typeOfReceivable = typeOfReceivable ?: current?.typeOfReceivable,
                paymentDunningBlock = paymentDunningBlock ?: current?.paymentDunningBlock ?: false,
                paidAt = paidAt ?: current?.paidAt,
            )
        return clearFields.fold(merged) { values, field -> values.cleared(field) }
    }

    /** An exhaustive `when`: a new [ClearableBookingField] constant without a branch is a compile error. */
    private fun InvoiceBookingValues.cleared(field: ClearableBookingField): InvoiceBookingValues =
        when (field) {
            ClearableBookingField.ACCOUNT_NO -> copy(accountNo = null)
            ClearableBookingField.BP_ACCOUNT_NO -> copy(bpAccountNo = null)
            ClearableBookingField.BU_CODE -> copy(buCode = null)
            ClearableBookingField.BOOKING_TEXT -> copy(bookingText = null)
            ClearableBookingField.COST_CATEGORY_ID -> copy(costCategoryId = null)
            ClearableBookingField.COST_CATEGORY_ID_2 -> copy(costCategoryId2 = null)
            ClearableBookingField.COST_AMOUNT -> copy(costAmount = null)
            ClearableBookingField.TYPE_OF_RECEIVABLE -> copy(typeOfReceivable = null)
            ClearableBookingField.PAID_AT -> copy(paidAt = null)
        }
}
