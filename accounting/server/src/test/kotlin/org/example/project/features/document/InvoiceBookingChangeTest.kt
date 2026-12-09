package org.example.project.features.document

import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.enums.document.ClearableBookingField
import org.example.project.features.document.domain.models.InvoiceBookingChange
import org.example.project.features.document.domain.models.InvoiceBookingRecord
import org.example.project.features.document.domain.models.InvoiceBookingValues
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import kotlin.test.assertEquals

/**
 * The booking merge rule, [InvoiceBookingChange.applyTo], on its own: a non-null value replaces, a null
 * leaves the stored value (or the column default on create: null, `payment_dunning_block = false`), and the
 * named [ClearableBookingField]s are nulled **after** the values, so clearing wins.
 */
class InvoiceBookingChangeTest {
    private val paidAt = LocalDateTime.parse("2026-02-01T09:15:30")

    private val stored =
        InvoiceBookingRecord(
            id = 7,
            invoiceId = 3,
            accountNo = "3400",
            bpAccountNo = "70001",
            buCode = "9",
            bookingText = "Wareneinkauf",
            costCategoryId = "K1",
            costCategoryId2 = "K2",
            costAmount = BigDecimal("10.5000"),
            typeOfReceivable = "R",
            paymentDunningBlock = true,
            paidAt = paidAt,
        )

    private val storedValues =
        InvoiceBookingValues(
            accountNo = "3400",
            bpAccountNo = "70001",
            buCode = "9",
            bookingText = "Wareneinkauf",
            costCategoryId = "K1",
            costCategoryId2 = "K2",
            costAmount = BigDecimal("10.5000"),
            typeOfReceivable = "R",
            paymentDunningBlock = true,
            paidAt = paidAt,
        )

    private val defaults =
        InvoiceBookingValues(
            accountNo = null,
            bpAccountNo = null,
            buCode = null,
            bookingText = null,
            costCategoryId = null,
            costCategoryId2 = null,
            costAmount = null,
            typeOfReceivable = null,
            paymentDunningBlock = false,
            paidAt = null,
        )

    private val everyValue =
        InvoiceBookingChange(
            accountNo = "4400",
            bpAccountNo = "70002",
            buCode = "8",
            bookingText = "Neu",
            costCategoryId = "N1",
            costCategoryId2 = "N2",
            costAmount = BigDecimal("1.25"),
            typeOfReceivable = "S",
            paymentDunningBlock = false,
            paidAt = LocalDateTime.parse("2026-03-01T00:00:00"),
        )

    private val everyValueApplied =
        InvoiceBookingValues(
            accountNo = "4400",
            bpAccountNo = "70002",
            buCode = "8",
            bookingText = "Neu",
            costCategoryId = "N1",
            costCategoryId2 = "N2",
            costAmount = BigDecimal("1.25"),
            typeOfReceivable = "S",
            paymentDunningBlock = false,
            paidAt = LocalDateTime.parse("2026-03-01T00:00:00"),
        )

    @Test
    fun `an empty change on no row is the column defaults, dunning block false`() {
        assertEquals(defaults, InvoiceBookingChange().applyTo(null))
    }

    @Test
    fun `an empty change on a stored row leaves every value`() {
        assertEquals(storedValues, InvoiceBookingChange().applyTo(stored))
        assertEquals(storedValues, InvoiceBookingChange(clearFields = emptySet()).applyTo(stored))
    }

    @Test
    fun `every value replaces the stored one and fills a new row`() {
        assertEquals(everyValueApplied, everyValue.applyTo(stored))
        assertEquals(everyValueApplied, everyValue.applyTo(null))
    }

    @Test
    fun `a single value replaces only its own column`() {
        assertEquals(storedValues.copy(bpAccountNo = "70009"), InvoiceBookingChange(bpAccountNo = "70009").applyTo(stored))
        assertEquals(defaults.copy(bookingText = "Storno"), InvoiceBookingChange(bookingText = "Storno").applyTo(null))
        assertEquals(defaults.copy(paymentDunningBlock = true), InvoiceBookingChange(paymentDunningBlock = true).applyTo(null))
        assertEquals(storedValues.copy(paymentDunningBlock = false), InvoiceBookingChange(paymentDunningBlock = false).applyTo(stored))
    }

    @Test
    fun `each clearable field nulls its own column and nothing else`() {
        val expected =
            mapOf(
                ClearableBookingField.ACCOUNT_NO to storedValues.copy(accountNo = null),
                ClearableBookingField.BP_ACCOUNT_NO to storedValues.copy(bpAccountNo = null),
                ClearableBookingField.BU_CODE to storedValues.copy(buCode = null),
                ClearableBookingField.BOOKING_TEXT to storedValues.copy(bookingText = null),
                ClearableBookingField.COST_CATEGORY_ID to storedValues.copy(costCategoryId = null),
                ClearableBookingField.COST_CATEGORY_ID_2 to storedValues.copy(costCategoryId2 = null),
                ClearableBookingField.COST_AMOUNT to storedValues.copy(costAmount = null),
                ClearableBookingField.TYPE_OF_RECEIVABLE to storedValues.copy(typeOfReceivable = null),
                ClearableBookingField.PAID_AT to storedValues.copy(paidAt = null),
            )
        assertEquals(ClearableBookingField.entries.toSet(), expected.keys, "every constant is covered")
        expected.forEach { (field, values) ->
            assertEquals(values, InvoiceBookingChange(clearFields = setOf(field)).applyTo(stored), "clearing $field")
        }
    }

    @Test
    fun `clearing every field keeps only the dunning block`() {
        val cleared = InvoiceBookingChange(clearFields = ClearableBookingField.entries.toSet())
        assertEquals(defaults.copy(paymentDunningBlock = true), cleared.applyTo(stored))
        assertEquals(defaults, cleared.applyTo(null))
    }

    @Test
    fun `clearing wins over a value given for the same field`() {
        val contradictory =
            everyValue.copy(clearFields = setOf(ClearableBookingField.ACCOUNT_NO, ClearableBookingField.PAID_AT))
        assertEquals(everyValueApplied.copy(accountNo = null, paidAt = null), contradictory.applyTo(stored))
        assertEquals(everyValueApplied.copy(accountNo = null, paidAt = null), contradictory.applyTo(null))
    }

    @Test
    fun `values and clears combine on a stored row`() {
        val change = InvoiceBookingChange(bpAccountNo = "70003", clearFields = setOf(ClearableBookingField.COST_AMOUNT))
        assertEquals(storedValues.copy(bpAccountNo = "70003", costAmount = null), change.applyTo(stored))
    }
}
