package org.example.project.core.domain.dto.salesinvoice

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class SalesInvoiceBuyerLengthTest {
    private fun long(max: Int) = "x".repeat(max + 1)

    private val limits = SalesInvoiceDto.BuyerLimits

    @Test
    fun overLongBuyerFieldsAreRefusedOnEveryRequest() {
        val fromBill =
            SalesInvoiceDto.CreateFromBillRequestDto(
                billId = 1,
                buyerName = long(limits.NAME),
                buyerVatId = long(limits.VAT_ID),
                buyerStreet = long(limits.STREET),
                buyerZip = long(limits.ZIP),
                buyerCity = long(limits.CITY),
                buyerCountry = long(limits.COUNTRY),
                buyerEmail = long(limits.EMAIL),
            )
        val line = SalesInvoiceDto.StandaloneLineInputDto(itemName = "a", quantity = "1", grossUnitPrice = "1", vatRate = "19")
        val create =
            SalesInvoiceDto.CreateStandaloneRequestDto(
                buyerName = "a",
                buyerZip = long(limits.ZIP),
                serviceDate = "2026-01-01T00:00:00",
                lines = listOf(line),
            )
        val update =
            SalesInvoiceDto.UpdateStandaloneRequestDto(
                buyerName = "a",
                buyerZip = long(limits.ZIP),
                serviceDate = "2026-01-01T00:00:00",
                lines = listOf(line),
            )

        assertEquals(7, fromBill.validate().size)
        assertEquals(1, create.validate().size)
        assertEquals(1, update.validate().size)
    }

    @Test
    fun fieldsAtTheLimitPass() {
        val request =
            SalesInvoiceDto.CreateFromBillRequestDto(
                billId = 1,
                buyerName = "x".repeat(limits.NAME),
                buyerZip = "1".repeat(limits.ZIP),
            )

        assertTrue(request.validate().isEmpty())
    }
}
