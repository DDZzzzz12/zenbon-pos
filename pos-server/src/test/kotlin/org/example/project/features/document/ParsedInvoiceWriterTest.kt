package org.example.project.features.document

import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import org.example.project.einvoice.model.EInvoice
import org.example.project.einvoice.model.EInvoiceAllowanceCharge
import org.example.project.einvoice.model.EInvoiceFormat
import org.example.project.einvoice.model.EInvoiceLine
import org.example.project.einvoice.model.EInvoiceParty
import org.example.project.einvoice.model.EInvoiceVatBreakdown
import org.example.project.features.document.data.service.ParsedInvoiceWriter
import org.example.project.features.document.domain.repository.InvoiceRecordRepository
import org.example.project.features.partner.domain.repository.BusinessPartnerRepository
import org.example.project.features.supplier.data.service.InvoiceSupplierAssignment
import org.example.project.features.supplier.data.service.SupplierResolver
import org.example.project.features.supplier.domain.repository.SupplierRepository
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.TestSeed
import org.example.project.testutils.seed.documents.createDocument
import org.example.project.testutils.seed.documents.loadInvoice
import org.example.project.testutils.seed.documents.loadInvoiceBySourceDocument
import org.example.project.testutils.seed.documents.upsertInvoiceBooking
import org.example.project.utils.formatter.currentTimeStamp
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

/**
 * Pins the bridge between the `:accounting-einvoice` parser and the normalized invoice model.
 *
 * Writes and reads are deliberately separate transactions, so a read sees what the columns actually stored.
 */
@Tag("testdb")
class ParsedInvoiceWriterTest {
    private lateinit var repo: TestSeed
    private lateinit var writer: ParsedInvoiceWriter

    /** Seeds through [db] and builds the writer on its repositories, wired as `ServicesModule` wires it. */
    private fun open(db: TestDbScope) {
        repo = db.seed
        val invoices = db.seed.repository<InvoiceRecordRepository>()
        writer =
            ParsedInvoiceWriter(
                invoices,
                InvoiceSupplierAssignment(
                    SupplierResolver(db.seed.repository<SupplierRepository>(), db.seed.repository<BusinessPartnerRepository>()),
                    invoices,
                ),
            )
    }

    private fun seller() =
        EInvoiceParty(
            name = "Kaffeerösterei Nord GmbH",
            vatId = "DE123456789",
            taxNumber = "12/345/67890",
            street = "Hafenstraße 12",
            zip = "20457",
            city = "Hamburg",
            country = "DE",
            phone = "+49 40 123456",
            email = "rechnung@roesterei-nord.de",
        )

    /** A fully-populated parse result — every optional term filled so nothing can be silently dropped. */
    private fun parsedInvoice(
        invoiceNumber: String = "RE-2024-0815",
        lines: List<EInvoiceLine> = listOf(coffeeLine("1"), coffeeLine("2")),
        allowancesCharges: List<EInvoiceAllowanceCharge> = emptyList(),
    ) = EInvoice(
        format = EInvoiceFormat.FACTUR_X,
        invoiceNumber = invoiceNumber,
        issueDate = LocalDate(2024, 3, 4),
        currency = "EUR",
        seller = seller(),
        vatBreakdown =
            listOf(
                EInvoiceVatBreakdown(
                    categoryCode = "S",
                    rate = BigDecimal("19.00"),
                    taxableAmount = BigDecimal("100.0000"),
                    vatAmount = BigDecimal("19.0000"),
                ),
                EInvoiceVatBreakdown(
                    categoryCode = "E",
                    rate = BigDecimal("0.00"),
                    taxableAmount = BigDecimal("50.0000"),
                    vatAmount = BigDecimal("0.0000"),
                    exemptionReasonCode = "VATEX-EU-O",
                    exemptionReasonText = "Nicht steuerbarer Umsatz",
                ),
            ),
        lines = lines,
        allowancesCharges = allowancesCharges,
        dueDate = LocalDate(2024, 4, 3),
        deliveryDate = LocalDate(2024, 3, 1),
        buyerReference = "04011000-12345-67",
        paymentIban = "DE02120300000000202051",
        paymentReference = "RF18539007547034",
        paymentTermsText = "Zahlbar innerhalb 30 Tagen ohne Abzug",
        lineNetTotal = BigDecimal("150.0000"),
        taxExclusiveTotal = BigDecimal("150.0000"),
        taxTotal = BigDecimal("19.0000"),
        taxInclusiveTotal = BigDecimal("169.0000"),
        amountDue = BigDecimal("169.0000"),
    )

    /** Supplier free text has no length limit in EN 16931; the columns have one. The original XML stays archived. */
    @Test
    fun `over-long supplier text is cut to the column instead of failing the extraction`() {
        TestDbScope.open().use { db ->
            open(db)
            val long = "x".repeat(600)
            val parsed =
                parsedInvoice(
                    lines = listOf(coffeeLine("1").copy(itemName = long)),
                    allowancesCharges =
                        listOf(
                            EInvoiceAllowanceCharge(
                                isCharge = false,
                                amount = BigDecimal("1.0000"),
                                vatCategoryCode = "S",
                                vatRate = BigDecimal("19.00"),
                                reasonText = long,
                            ),
                        ),
                ).let {
                    it.copy(
                        seller = seller().copy(name = long, street = long, city = long, phone = long),
                        paymentTermsText = long,
                        vatBreakdown = listOf(it.vatBreakdown.last().copy(exemptionReasonText = long)),
                    )
                }

            val id = repo.write { writer.write(parsed, null) }

            val stored = repo.loadInvoice(id)!!
            assertEquals(
                255,
                stored.record.header.sellerName!!
                    .length,
            )
            assertEquals(
                255,
                stored.record.header.paymentTermsText!!
                    .length,
            )
        }
    }

    private fun coffeeLine(lineId: String) =
        EInvoiceLine(
            lineId = lineId,
            itemName = "Espresso-Bohnen",
            quantity = BigDecimal("2.0000"),
            unitCode = "KGM",
            netUnitPrice = BigDecimal("50.0000"),
            lineNetAmount = BigDecimal("100.0000"),
            vatCategoryCode = "S",
            vatRate = BigDecimal("19.00"),
            itemDescription = "100 % Arabica, ganze Bohne",
            sellerItemId = "ART-4711",
            buyerItemId = "EK-99",
            itemStandardId = "4012345678901",
        )

    /** Creates a source document through the repository. Paths and hashes must be unique. */
    private fun sourceDocument(uploadedBy: UUID): Long {
        val document =
            repo.createDocument(
                filename = "ZUGFeRD_Rechnung.pdf",
                fileType = "INVOICE",
                filePath = "/tmp/parsed-${System.nanoTime()}.pdf",
                fileSize = 2048L,
                uploadedAt = currentTimeStamp(),
                uploadedBy = uploadedBy,
                contentHash = "hash-${System.nanoTime()}",
            )
        return document.id
    }

    @Test
    fun `a parsed invoice is written with its lines, VAT breakdown and EINVOICE_XML provenance`() {
        TestDbScope.open().use { db ->
            open(db)
            db.seed.shop()
            db.seed.admin()
            val invoiceId = repo.write { writer.write(parsedInvoice(), sourceDocumentId = null) }

            run {
                val invoice = assertNotNull(repo.loadInvoice(invoiceId))

                assertEquals("EINVOICE_XML", invoice.record.header.extractionSource)
                assertEquals("factur-x", invoice.record.header.eInvoiceFormat)
                assertEquals("RE-2024-0815", invoice.record.header.invoiceNumber)
                assertEquals(LocalDateTime(2024, 3, 4, 0, 0), invoice.record.header.issueDate)
                assertEquals(LocalDateTime(2024, 4, 3, 0, 0), invoice.record.header.dueDate)
                assertEquals(LocalDateTime(2024, 3, 1, 0, 0), invoice.record.header.deliveryDate)
                assertEquals("EUR", invoice.record.header.currency)
                assertEquals("04011000-12345-67", invoice.record.header.buyerReference)

                assertEquals("Kaffeerösterei Nord GmbH", invoice.record.header.sellerName)
                assertEquals("DE123456789", invoice.record.header.sellerVatId)
                assertEquals("12/345/67890", invoice.record.header.sellerTaxNumber)
                assertEquals("Hafenstraße 12", invoice.record.header.sellerStreet)
                assertEquals("20457", invoice.record.header.sellerZip)
                assertEquals("Hamburg", invoice.record.header.sellerCity)
                assertEquals("DE", invoice.record.header.sellerCountry)
                assertEquals("+49 40 123456", invoice.record.header.sellerPhone)
                assertEquals("rechnung@roesterei-nord.de", invoice.record.header.sellerEmail)

                assertEquals("DE02120300000000202051", invoice.record.header.paymentIban)
                assertEquals("RF18539007547034", invoice.record.header.paymentReference)
                assertEquals("Zahlbar innerhalb 30 Tagen ohne Abzug", invoice.record.header.paymentTermsText)

                assertEquals(BigDecimal("150.0000"), invoice.record.header.lineNetTotal)
                assertEquals(BigDecimal("150.0000"), invoice.record.header.taxExclusiveTotal)
                assertEquals(BigDecimal("19.0000"), invoice.record.header.taxTotal)
                assertEquals(BigDecimal("169.0000"), invoice.record.header.taxInclusiveTotal)
                assertEquals(BigDecimal("169.0000"), invoice.record.header.amountDue)

                assertEquals(2, invoice.lines.size)
                val line = invoice.lines.first { it.lineId == "1" }
                assertEquals("Espresso-Bohnen", line.itemName)
                assertEquals(BigDecimal("2.0000"), line.quantity)
                assertEquals("KGM", line.unitCode)
                // Four decimals survive — a scale-2 column or a rounding step would break this.
                assertEquals(BigDecimal("50.0000"), line.netUnitPrice)
                assertEquals(BigDecimal("100.0000"), line.lineNetAmount)
                assertEquals("S", line.vatCategoryCode)
                assertEquals(BigDecimal("19.00"), line.vatRate)
                assertEquals("100 % Arabica, ganze Bohne", line.itemDescription)
                assertEquals("ART-4711", line.sellerItemId)
                assertEquals("EK-99", line.buyerItemId)
                assertEquals("4012345678901", line.itemStandardId)

                assertEquals(2, invoice.vatBreakdown.size)
                val standard = invoice.vatBreakdown.first { it.vatCategoryCode == "S" }
                assertEquals(BigDecimal("19.00"), standard.vatRate)
                assertEquals(BigDecimal("100.0000"), standard.taxableAmount)
                assertEquals(BigDecimal("19.0000"), standard.vatAmount)

                val exempt = invoice.vatBreakdown.first { it.vatCategoryCode == "E" }
                assertEquals("VATEX-EU-O", exempt.exemptionReasonCode)
                assertEquals("Nicht steuerbarer Umsatz", exempt.exemptionReasonText)
            }
        }
    }

    @Test
    fun `re-parsing the same source document replaces the invoice instead of duplicating it`() {
        var admin: UUID? = null
        TestDbScope.open().use { db ->
            open(db)
            db.seed.shop()
            admin = db.seed.admin().id
            val documentId =
                sourceDocument(admin!!).also { docId ->
                    repo.write { writer.write(parsedInvoice(invoiceNumber = "RE-FIRST"), sourceDocumentId = docId) }
                }

            repo.write {
                writer.write(
                    parsedInvoice(
                        invoiceNumber = "RE-SECOND",
                        lines = listOf(coffeeLine("1")),
                    ),
                    sourceDocumentId = documentId,
                )
            }

            run {
                assertEquals(
                    1L,
                    db.sql.long("SELECT count(*) FROM invoice WHERE source_document_id = ?", documentId),
                )
                val invoice = assertNotNull(repo.loadInvoiceBySourceDocument(documentId))
                assertEquals("RE-SECOND", invoice.record.header.invoiceNumber)
                assertEquals(1, invoice.lines.size)
                assertEquals(2, invoice.vatBreakdown.size)
                assertEquals("EINVOICE_XML", invoice.record.header.extractionSource)
            }
        }
    }

    @Test
    fun `a re-parse replaces the supplier content and keeps the operator's booking`() {
        var admin: UUID? = null
        TestDbScope.open().use { db ->
            open(db)
            db.seed.shop()
            admin = db.seed.admin().id
            val (documentId, invoiceId) =
                sourceDocument(admin!!).let { docId ->
                    docId to repo.write { writer.write(parsedInvoice(invoiceNumber = "RE-FIRST"), sourceDocumentId = docId) }
                }

            // The operator's bookkeeping decision, made between the two parses.
            run {
                repo.upsertInvoiceBooking(
                    invoiceId = invoiceId,
                    accountNo = "3400",
                    bookingText = "Kaffee Maerz",
                    costAmount = BigDecimal("12.5000"),
                    paymentDunningBlock = true,
                )
            }

            val reparsedId =
                repo.write {
                    writer.write(
                        parsedInvoice(invoiceNumber = "RE-SECOND", lines = listOf(coffeeLine("1"))),
                        sourceDocumentId = documentId,
                    )
                }

            run {
                assertEquals(invoiceId, reparsedId, "the re-parse replaces the invoice in place")
                val invoice = assertNotNull(repo.loadInvoice(invoiceId))
                assertEquals("RE-SECOND", invoice.record.header.invoiceNumber)
                assertEquals(1, invoice.lines.size)

                val booking = assertNotNull(invoice.booking, "a re-parse must not delete the booking")
                assertEquals("3400", booking.accountNo)
                assertEquals("Kaffee Maerz", booking.bookingText)
                assertEquals(BigDecimal("12.5000"), booking.costAmount)
                assertEquals(true, booking.paymentDunningBlock)
            }
        }
    }

    @Test
    fun `BT-3 and BT-25 from a parsed credit note reach the invoice row`() {
        var admin: UUID? = null
        TestDbScope.open().use { db ->
            open(db)
            db.seed.shop()
            admin = db.seed.admin().id
            val creditNote =
                parsedInvoice().copy(
                    invoiceTypeCode = "381",
                    precedingInvoiceReference = "RE-2024-0815",
                )

            // Both legs of writeHeader: the create leg first, then the re-parse update leg on the
            // same source document. A term added to only one of the two would pass one and fail
            // the other, which is exactly what ParsedInvoiceWriter's KDoc asks this to catch.
            val documentId =
                sourceDocument(admin!!).also { docId ->
                    repo.write { writer.write(creditNote, sourceDocumentId = docId) }
                }

            run {
                val invoice = assertNotNull(repo.loadInvoiceBySourceDocument(documentId))
                assertEquals("381", invoice.record.header.invoiceTypeCode, "a Gutschrift must be marked as one")
                assertEquals("RE-2024-0815", invoice.record.header.precedingInvoiceReference)
            }

            repo.write { writer.write(creditNote, sourceDocumentId = documentId) }

            run {
                val invoice = assertNotNull(repo.loadInvoiceBySourceDocument(documentId))
                assertEquals("381", invoice.record.header.invoiceTypeCode, "the update leg must carry BT-3 too")
                assertEquals("RE-2024-0815", invoice.record.header.precedingInvoiceReference)
            }
        }
    }

    @Test
    fun `document-level allowances and charges are written too`() {
        TestDbScope.open().use { db ->
            open(db)
            db.seed.shop()
            db.seed.admin()
            val invoiceId =
                repo.write {
                    writer.write(
                        parsedInvoice(
                            allowancesCharges =
                                listOf(
                                    EInvoiceAllowanceCharge(
                                        isCharge = false,
                                        amount = BigDecimal("12.3456"),
                                        vatCategoryCode = "S",
                                        vatRate = BigDecimal("19.00"),
                                        baseAmount = BigDecimal("250.7500"),
                                        percentage = BigDecimal("4.50"),
                                        reasonCode = "95",
                                        reasonText = "Skonto-Abzug",
                                    ),
                                    EInvoiceAllowanceCharge(
                                        isCharge = true,
                                        amount = BigDecimal("7.8900"),
                                        vatCategoryCode = "Z",
                                        vatRate = BigDecimal("0.00"),
                                        baseAmount = BigDecimal("300.1200"),
                                        percentage = BigDecimal("2.63"),
                                        reasonCode = "FC",
                                        reasonText = "Frachtkosten",
                                    ),
                                ),
                        ),
                        sourceDocumentId = null,
                    )
                }

            run {
                val invoice = assertNotNull(repo.loadInvoice(invoiceId))
                assertEquals(2, invoice.allowancesCharges.size)

                val allowance = invoice.allowancesCharges.first { !it.isCharge }
                assertEquals(BigDecimal("12.3456"), allowance.amount)
                assertEquals("S", allowance.vatCategoryCode)
                assertEquals(BigDecimal("19.00"), allowance.vatRate)
                assertEquals(BigDecimal("250.7500"), allowance.baseAmount)
                assertEquals(BigDecimal("4.50"), allowance.percentage)
                assertEquals("95", allowance.reasonCode)
                assertEquals("Skonto-Abzug", allowance.reasonText)

                val charge = invoice.allowancesCharges.first { it.isCharge }
                assertEquals(BigDecimal("7.8900"), charge.amount)
                assertEquals("Z", charge.vatCategoryCode)
                assertEquals(BigDecimal("0.00"), charge.vatRate)
                assertEquals(BigDecimal("300.1200"), charge.baseAmount)
                assertEquals(BigDecimal("2.63"), charge.percentage)
                assertEquals("FC", charge.reasonCode)
                assertEquals("Frachtkosten", charge.reasonText)
            }
        }
    }
}
