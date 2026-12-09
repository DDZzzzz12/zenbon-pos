package org.example.project.features.document

import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.dto.document.DocumentDto
import org.example.project.features.document.domain.repository.AllowanceChargeRow
import org.example.project.features.document.domain.repository.InvoiceLineRow
import org.example.project.features.document.domain.repository.VatBreakdownRow
import org.example.project.features.document.domain.service.InvoiceCancellationService
import org.example.project.features.setup.domain.repository.ShopInfoRepository
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.TestSeed
import org.example.project.testutils.seed.documents.createDocument
import org.example.project.testutils.seed.documents.creditorRow
import org.example.project.testutils.seed.documents.invoice
import org.example.project.testutils.seed.documents.replaceAllowancesCharges
import org.example.project.testutils.seed.documents.replaceInvoiceLines
import org.example.project.testutils.seed.documents.replaceVatBreakdown
import org.example.project.testutils.seed.documents.upsertInvoiceBooking
import org.example.project.testutils.seed.testDbApp
import org.example.project.utils.formatter.currentTimeStamp
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.koin.core.context.GlobalContext
import java.math.BigDecimal
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

/**
 * Characterisation of the exact rows an incoming-invoice Storno writes, taken before the cancellation
 * moves onto `:platform-db`.
 *
 * `InvoiceCancellationTest` pins the pair's behaviour (open lists, refusals, audit); this pins the
 * stored rows column by column, by full-row snapshots:
 * - **the original** — its `invoice` row differs afterwards in `open_amount`, `reviewed_at` and
 *   `updated_at` only, and its VAT, line, allowance and booking rows are untouched;
 * - **the correction** — every `invoice` column against an expected map (the clock-stamped
 *   `issue_date`, `created_at`, `updated_at`, `reviewed_at` only as "is set"), so a column the
 *   correction starts or stops writing fails the test; `contract_id` is not copied;
 * - **the correction's children** — VAT rows negated in the original's id order without their DATEV
 *   description, no lines, no allowances, and one booking row carrying only the trimmed reason.
 */
@Tag("testdb")
@DisplayName("Incoming invoice Storno — the stored correction row (characterisation)")
class InvoiceCorrectionRowCharacterisationTest {
    private lateinit var repo: TestSeed
    private lateinit var db: TestDbScope

    private data class Seeded(
        val documentId: Long,
        val invoiceId: Long,
        val supplierId: Long,
        val contractId: Long,
    )

    /** The four `invoice` columns stamped from a clock; asserted as "is set" only. */
    private val clockColumns = setOf("issue_date", "created_at", "updated_at", "reviewed_at")

    /** The three original columns the cancellation writes. */
    private val settledColumns = setOf("open_amount", "reviewed_at", "updated_at")

    /** One stored row, column name to its JDBC value (ids as `Long`, decimals as `BigDecimal`). */
    private fun header(id: Long): Map<String, Any?> = db.sql.rows("SELECT * FROM invoice WHERE id = ?", id).single()

    private fun children(
        table: String,
        id: Long,
    ): List<Map<String, Any?>> = db.sql.rows("SELECT * FROM $table WHERE invoice_id = ? ORDER BY id", id)

    private data class Aggregate(
        val header: Map<String, Any?>,
        val vat: List<Map<String, Any?>>,
        val lines: List<Map<String, Any?>>,
        val allowances: List<Map<String, Any?>>,
        val bookings: List<Map<String, Any?>>,
    )

    private fun aggregate(id: Long): Aggregate =
        Aggregate(
            header = header(id),
            vat = children("invoice_vat_breakdown", id),
            lines = children("invoice_line", id),
            allowances = children("invoice_allowance_charge", id),
            bookings = children("invoice_booking", id),
        )

    private fun seedOriginal(): Seeded = settle(seedRows())

    /**
     * Raw column writes the cancellation must overwrite or keep: a supplier and a contract link, an
     * unsettled residual, no review and no update stamp, so "set on both" is a real change. A row update after
     * every seeding write.
     */
    private fun settle(seeded: Seeded): Seeded =
        seeded.also {
            repo.rows.update(
                "invoice",
                mapOf(
                    "supplier_id" to seeded.supplierId,
                    "contract_id" to seeded.contractId,
                    "open_amount" to BigDecimal("123.4567"),
                    "reviewed_at" to null,
                    "updated_at" to null,
                ),
                mapOf("id" to seeded.invoiceId),
            )
        }

    private fun seedRows(): Seeded =
        run {
            val documentId =
                repo
                    .createDocument(
                        filename = "RE-STORNO-1.pdf",
                        fileType = "INVOICE",
                        filePath = "documents/RE-STORNO-1.pdf",
                        fileSize = 1_024L,
                        uploadedAt = currentTimeStamp(),
                        uploadedBy = repo.employeeByUsername("admin").id,
                        contentHash = "hash-storno-${System.nanoTime()}",
                        mediaType = "application/pdf",
                    ).id
            val shopId = repo.read { repo.repository<ShopInfoRepository>().first()!!.shopId }
            // Party, creditor role and contract as rows: the values (a normalized name, no creditor number) are the
            // historic fixture's, and no column of them is asserted beyond the ids the invoice carries.
            val partnerId =
                repo.rows.insert(
                    "business_partner",
                    "shop_id" to shopId,
                    "name" to "Metro AG",
                    "normalized_name" to "metro",
                    "vat_id" to "DE123456789",
                    "created_at" to currentTimeStamp(),
                )
            val supplierId = repo.creditorRow(partnerId, creditorNo = null)
            val contractId =
                repo.rows.insert(
                    "contract",
                    "shop_id" to shopId,
                    "supplier_id" to supplierId,
                    "name" to "Warenlieferung",
                    "interval" to "MONTHLY",
                    "due_day" to 1,
                    "start_date" to LocalDateTime(2026, 1, 1, 0, 0),
                    "created_at" to currentTimeStamp(),
                )
            val invoiceId =
                repo
                    .invoice(
                        sourceDocumentId = documentId,
                        eInvoiceFormat = "cii",
                        extractionSource = "MANUAL",
                        invoiceNumber = "RE-STORNO-1",
                        issueDate = LocalDateTime(2026, 3, 4, 0, 0),
                        dueDate = LocalDateTime(2026, 4, 3, 0, 0),
                        deliveryDate = LocalDateTime(2026, 3, 2, 0, 0),
                        currency = "EUR",
                        invoiceTypeCode = "380",
                        buyerReference = "LEITWEG-04011000-1234512345-06",
                        sellerName = "Metro AG",
                        sellerVatId = "DE123456789",
                        sellerTaxNumber = "21/815/08150",
                        sellerStreet = "Metro-Straße 1",
                        sellerZip = "40235",
                        sellerCity = "Düsseldorf",
                        sellerCountry = "DE",
                        sellerPhone = "+49 211 0000",
                        sellerEmail = "rechnung@metro.example",
                        paymentIban = "DE89370400440532013000",
                        paymentReference = "Kunde 4711",
                        paymentTermsText = "14 Tage netto",
                        lineNetTotal = BigDecimal("104.4567"),
                        taxExclusiveTotal = BigDecimal("103.7531"),
                        taxTotal = BigDecimal("19.7036"),
                        taxInclusiveTotal = BigDecimal("123.4567"),
                        amountDue = BigDecimal("120.1234"),
                    ).id
            // Rate order differs from insertion (id) order, so "id order" is distinguishable.
            repo.replaceVatBreakdown(
                invoiceId,
                listOf(
                    VatBreakdownRow(
                        vatCategoryCode = "S",
                        vatRate = BigDecimal("19.00"),
                        taxableAmount = BigDecimal("99.2964"),
                        vatAmount = BigDecimal("19.7036"),
                        description = "Wareneinkauf",
                    ),
                    VatBreakdownRow(
                        vatCategoryCode = "E",
                        vatRate = BigDecimal("0.00"),
                        taxableAmount = BigDecimal("4.4567"),
                        vatAmount = BigDecimal("0.0000"),
                        exemptionReasonCode = "VATEX-EU-79-C",
                        exemptionReasonText = "Durchlaufender Posten",
                        description = "Fracht",
                    ),
                ),
            )
            repo.replaceInvoiceLines(
                invoiceId,
                listOf(
                    InvoiceLineRow(
                        lineId = "1",
                        itemName = "Kaffee",
                        quantity = BigDecimal("2.0000"),
                        unitCode = "KGM",
                        netUnitPrice = BigDecimal("49.6482"),
                        lineNetAmount = BigDecimal("99.2964"),
                        vatCategoryCode = "S",
                        vatRate = BigDecimal("19.00"),
                        sellerItemId = "K-1",
                    ),
                    InvoiceLineRow(
                        lineId = "2",
                        itemName = "Fracht",
                        quantity = BigDecimal("1.0000"),
                        unitCode = "C62",
                        netUnitPrice = BigDecimal("5.1603"),
                        lineNetAmount = BigDecimal("5.1603"),
                        vatCategoryCode = "E",
                        vatRate = BigDecimal("0.00"),
                    ),
                ),
            )
            repo.replaceAllowancesCharges(
                invoiceId,
                listOf(
                    AllowanceChargeRow(
                        isCharge = false,
                        amount = BigDecimal("0.7036"),
                        vatCategoryCode = "E",
                        vatRate = BigDecimal("0.00"),
                        reasonText = "Skonto",
                    ),
                ),
            )
            repo.upsertInvoiceBooking(invoiceId, accountNo = "3400", bookingText = "Ware", costCategoryId = "KOST-1")
            Seeded(documentId, invoiceId, supplierId, contractId)
        }

    private fun BigDecimal?.negated4(): BigDecimal? = this?.negate()?.setScale(4)

    @Test
    fun `the correction row carries exactly the copied fields, the negated totals and the reason`() {
        testDbApp(setupData = { scope ->
            db = scope
            repo = scope.seed
            scope.seed.shop()
            scope.seed.admin()
        }) { _, _ ->
            val seeded = seedOriginal()
            val before = aggregate(seeded.invoiceId)
            assertEquals(seeded.contractId, before.header["contract_id"], "premise: the original names a contract")
            assertEquals(2, before.lines.size, "premise: the original has lines")
            assertEquals(1, before.allowances.size, "premise: the original has an allowance")

            val response =
                runBlocking {
                    GlobalContext.get().get<InvoiceCancellationService>().cancel(
                        seeded.invoiceId,
                        DocumentDto.CancelInvoiceRequestDto("  Doppelt erfasst  "),
                        null,
                    )
                }
            val correctionId = response.id
            assertEquals(seeded.invoiceId, response.storno?.originalInvoiceId)
            assertEquals(correctionId, response.storno?.correctionInvoiceId)
            assertEquals("Doppelt erfasst", response.storno?.reason)

            // The original: only the three settled columns move; nothing below it changes.
            val after = aggregate(seeded.invoiceId)
            assertEquals(before.header - settledColumns, after.header - settledColumns, "the original's other columns")
            assertEquals(BigDecimal("0.0000"), after.header["open_amount"])
            assertNotNull(after.header["reviewed_at"], "the original is reviewed")
            assertNotNull(after.header["updated_at"], "the original is stamped updated")
            assertEquals(before.vat, after.vat, "the original's VAT rows")
            assertEquals(before.lines, after.lines, "the original's lines")
            assertEquals(before.allowances, after.allowances, "the original's allowances")
            assertEquals(before.bookings, after.bookings, "the original's booking")

            // The correction, every column.
            val correction = aggregate(correctionId)
            val original = before.header
            val expected: Map<String, Any?> =
                mapOf(
                    "id" to correctionId,
                    "source_document_id" to seeded.documentId,
                    "e_invoice_format" to null,
                    "extraction_source" to "STORNO",
                    "invoice_number" to null,
                    "due_date" to null,
                    "delivery_date" to null,
                    "currency" to "EUR",
                    "invoice_type_code" to "381",
                    "preceding_invoice_reference" to "RE-STORNO-1",
                    "buyer_reference" to null,
                    "seller_name" to original["seller_name"],
                    "seller_vat_id" to original["seller_vat_id"],
                    "seller_tax_number" to original["seller_tax_number"],
                    "seller_street" to original["seller_street"],
                    "seller_zip" to original["seller_zip"],
                    "seller_city" to original["seller_city"],
                    "seller_country" to original["seller_country"],
                    "seller_phone" to null,
                    "seller_email" to null,
                    "supplier_id" to seeded.supplierId,
                    "contract_id" to null,
                    "payment_iban" to null,
                    "payment_reference" to null,
                    "payment_terms_text" to null,
                    "line_net_total" to (original["line_net_total"] as BigDecimal?).negated4(),
                    "tax_exclusive_total" to (original["tax_exclusive_total"] as BigDecimal?).negated4(),
                    "tax_total" to (original["tax_total"] as BigDecimal?).negated4(),
                    "tax_inclusive_total" to (original["tax_inclusive_total"] as BigDecimal?).negated4(),
                    "amount_due" to (original["amount_due"] as BigDecimal?).negated4(),
                    "open_amount" to BigDecimal("0.0000"),
                )
            assertEquals(correction.header.keys, expected.keys + clockColumns, "every column is accounted for")
            assertEquals(expected, correction.header - clockColumns, "the correction's columns")
            for (column in clockColumns) assertNotNull(correction.header[column], "$column is stamped")

            // The correction's children.
            assertEquals(emptyList(), correction.lines, "lines are not copied")
            assertEquals(emptyList(), correction.allowances, "allowances are not copied")
            val expectedVat =
                before.vat.map { row ->
                    row - "id" +
                        mapOf(
                            "invoice_id" to correctionId,
                            "taxable_amount" to (row["taxable_amount"] as BigDecimal).negate().setScale(4),
                            "vat_amount" to (row["vat_amount"] as BigDecimal).negate().setScale(4),
                            "description" to null,
                        )
                }
            assertEquals(expectedVat, correction.vat.map { it - "id" }, "VAT rows negated in the original's id order, no description")
            assertEquals(listOf("S", "E"), correction.vat.map { it["vat_category_code"] }, "premise: id order is not rate order")

            val booking = correction.bookings.single()
            assertEquals(
                mapOf(
                    "invoice_id" to correctionId,
                    "account_no" to null,
                    "bp_account_no" to null,
                    "bu_code" to null,
                    "booking_text" to "Doppelt erfasst",
                    "cost_category_id" to null,
                    "cost_category_id2" to null,
                    "cost_amount" to null,
                    "type_of_receivable" to null,
                    "payment_dunning_block" to false,
                    "paid_at" to null,
                ),
                booking - "id",
                "the correction's booking carries the trimmed reason only",
            )
        }
    }
}
