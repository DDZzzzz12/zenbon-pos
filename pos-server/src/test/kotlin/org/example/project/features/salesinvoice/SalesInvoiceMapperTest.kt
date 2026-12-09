package org.example.project.features.salesinvoice

import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.enums.salesinvoice.RevenueOrigin
import org.example.project.core.domain.enums.salesinvoice.SalesInvoiceStatus
import org.example.project.features.salesinvoice.domain.models.SalesInvoiceAggregate
import org.example.project.features.salesinvoice.domain.models.SalesInvoiceLineRecord
import org.example.project.features.salesinvoice.domain.models.SalesInvoiceParty
import org.example.project.features.salesinvoice.domain.models.SalesInvoiceRecord
import org.example.project.features.salesinvoice.domain.models.SalesInvoiceSellerSnapshot
import org.example.project.features.salesinvoice.domain.models.SalesInvoiceTotals
import org.example.project.features.salesinvoice.domain.models.SalesInvoiceTseSnapshot
import org.example.project.features.salesinvoice.mapper.toDto
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import kotlin.test.assertEquals
import kotlin.test.assertNull

class SalesInvoiceMapperTest {
    @Test
    fun `money crosses the wire as a string with its scale intact`() {
        val now = LocalDateTime.parse("2026-07-01T08:00:00")
        val invoice =
            SalesInvoiceRecord(
                id = 1L,
                shopId = 1L,
                invoiceNumber = null,
                status = SalesInvoiceStatus.DRAFT,
                revenueOrigin = RevenueOrigin.POS_SETTLED,
                invoiceTypeCode = "380",
                precedingSalesInvoiceId = null,
                billId = null,
                debtorId = null,
                buyer = SalesInvoiceParty(name = "Musterfirma GmbH"),
                seller = SalesInvoiceSellerSnapshot(),
                issueDate = now,
                serviceDate = now,
                dueDate = null,
                currency = "EUR",
                totals = SalesInvoiceTotals(taxInclusiveTotal = BigDecimal("28.3000"), taxTotal = BigDecimal("4.5185")),
                paymentTermsText = null,
                paymentReference = null,
                notes = null,
                tse = SalesInvoiceTseSnapshot(),
                issuedAt = null,
                issuedBy = null,
                cancelledAt = null,
                cancelledBy = null,
                cancellationReason = null,
                documentId = null,
                createdAt = now,
                updatedAt = null,
            )
        val line =
            SalesInvoiceLineRecord(
                id = 1L,
                salesInvoiceId = 1L,
                lineNo = 1,
                itemName = "Wiener Schnitzel",
                itemDescription = null,
                quantity = BigDecimal("1.0000"),
                unitCode = "C62",
                netUnitPrice = BigDecimal("20.0000"),
                lineNetAmount = BigDecimal("20.0000"),
                vatRate = BigDecimal("19.00"),
                vatCategoryCode = "S",
                vatAmount = BigDecimal("3.8000"),
                lineGrossAmount = BigDecimal("23.8000"),
                grossUnitPrice = BigDecimal("0.0000"),
                sourceOrderItemId = null,
            )

        val dto = SalesInvoiceAggregate(invoice, listOf(line), emptyList(), emptyList(), null, null, null).toDto()

        assertEquals("28.3000", dto.taxInclusiveTotal, "money is a string, at the DB's scale")
        assertEquals(
            "4.5185",
            dto.taxTotal,
            "sub-cent precision survives: a scale-2 wire would round this to 4.52",
        )
        assertEquals("DRAFT", dto.status)
        assertEquals("POS_SETTLED", dto.revenueOrigin)
        assertEquals(1, dto.lines.size)
        assertEquals("19.00", dto.lines.single().vatRate, "percent units survive the wire")
        assertNull(dto.invoiceNumber, "a draft has no number")
    }
}
