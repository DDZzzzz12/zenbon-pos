package org.example.project.repository

import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.enums.document.ClearableBookingField
import org.example.project.features.document.data.repository.InvoiceRecordRepositoryImpl
import org.example.project.features.document.domain.models.InvoiceBookingChange
import org.example.project.features.document.domain.models.InvoiceHeader
import org.example.project.features.document.domain.repository.AllowanceChargeRow
import org.example.project.features.document.domain.repository.InvoiceLineRow
import org.example.project.features.document.domain.repository.InvoiceRecordRepository
import org.example.project.features.document.domain.repository.VatBreakdownRow
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.documents.createDocument
import org.example.project.testutils.seed.testDbApp
import org.example.project.utils.formatter.currentTimeStamp
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * Repository test for [InvoiceRecordRepositoryImpl], the normalized invoice aggregate on `:platform-db`, run on
 * TestDb inside the engine's write transactions (step 5 S4j; the H2 version ran over the Exposed bridge inside
 * `transaction {}`). Documents go through the production `DocumentRecordRepository`.
 *
 * The invoice aggregate deliberately splits supplier-asserted content (`invoice` and its
 * children) from our own bookkeeping decisions (`invoice_booking`). These tests pin that
 * split and the "replace, never merge" ownership of the child rows.
 */
@Tag("testdb")
class InvoiceRepositoryTest {
    private lateinit var db: TestDbScope
    private val repo: InvoiceRecordRepository get() = db.seed.repository()

    private fun scenario(block: () -> Unit) =
        testDbApp(setupData = {
            it.seed.shop()
            it.seed.admin()
        }) { _, scope ->
            db = scope
            block()
        }

    private fun <T> transaction(block: () -> T): T = db.seed.write(block)

    /** A header with only [invoiceNumber] and [sellerName] set ([InvoiceHeader] has no defaults). */
    private fun header(
        invoiceNumber: String?,
        sellerName: String? = null,
    ) = InvoiceHeader(
        eInvoiceFormat = null,
        extractionSource = "MANUAL",
        invoiceNumber = invoiceNumber,
        issueDate = null,
        dueDate = null,
        deliveryDate = null,
        currency = "EUR",
        invoiceTypeCode = "380",
        precedingInvoiceReference = null,
        buyerReference = null,
        sellerName = sellerName,
        sellerVatId = null,
        sellerTaxNumber = null,
        sellerStreet = null,
        sellerZip = null,
        sellerCity = null,
        sellerCountry = null,
        sellerPhone = null,
        sellerEmail = null,
        paymentIban = null,
        paymentReference = null,
        paymentTermsText = null,
        lineNetTotal = null,
        taxExclusiveTotal = null,
        taxTotal = null,
        taxInclusiveTotal = null,
        amountDue = null,
    )

    @Test
    fun `an invoice can exist with no source document`() {
        scenario {
            transaction {
                val invoice = repo.create(null, header("RE-1"))
                assertNull(invoice.sourceDocumentId)
                assertEquals("RE-1", invoice.header.invoiceNumber)
            }
        }
    }

    // The whole point of the booking split: writing booking fields must not be able to touch
    // supplier-asserted content.
    @Test
    fun `writing booking fields leaves supplier content untouched`() {
        scenario {
            transaction {
                val invoice = repo.create(null, header("RE-2", sellerName = "ACME"))
                repo.upsertBooking(invoice.id, InvoiceBookingChange(accountNo = "3400", bookingText = "Wareneinkauf"))
                assertEquals("ACME", repo.findById(invoice.id)?.header?.sellerName)
                assertEquals("RE-2", repo.findById(invoice.id)?.header?.invoiceNumber)
                assertEquals("3400", repo.bookingsFor(listOf(invoice.id))[invoice.id]?.accountNo)
            }
        }
    }

    /**
     * Null means "leave unchanged" on update: a partial booking edit must never wipe a field the
     * caller did not mention. On create a null argument simply leaves the column at its default.
     */
    @Test
    fun `a partial booking update leaves the unmentioned fields intact`() {
        scenario {
            transaction {
                val invoice = repo.create(null, header("RE-4"))
                repo.upsertBooking(
                    invoice.id,
                    InvoiceBookingChange(
                        accountNo = "3400",
                        bookingText = "Wareneinkauf",
                        paymentDunningBlock = true,
                    ),
                )
                repo.upsertBooking(invoice.id, InvoiceBookingChange(bpAccountNo = "70001"))

                val booking = repo.bookingsFor(listOf(invoice.id)).getValue(invoice.id)
                assertEquals("3400", booking.accountNo)
                assertEquals("Wareneinkauf", booking.bookingText)
                assertEquals("70001", booking.bpAccountNo)
                assertEquals(true, booking.paymentDunningBlock)
            }
        }
    }

    /**
     * The counterpart to null-means-unchanged: clearing has to be said out loud.
     *
     * `paidAt` is the sharp case the DTO KDoc names — a payment reversal cannot un-mark an invoice
     * as paid through a null, so without this mechanism it could not be un-marked at all.
     */
    @Test
    fun `a named field is cleared while the unnamed ones survive`() {
        scenario {
            val invoiceId =
                transaction {
                    val invoice = repo.create(null, header("RE-CLEAR-1"))
                    repo.upsertBooking(
                        invoice.id,
                        InvoiceBookingChange(
                            accountNo = "3400",
                            bpAccountNo = "70001",
                            bookingText = "Wareneinkauf",
                            costAmount = BigDecimal("10.50"),
                            paidAt = LocalDateTime(2026, 2, 1, 9, 15, 30),
                        ),
                    )
                    invoice.id
                }

            transaction {
                repo.upsertBooking(
                    invoiceId,
                    InvoiceBookingChange(
                        clearFields = setOf(ClearableBookingField.PAID_AT, ClearableBookingField.COST_AMOUNT),
                    ),
                )
            }

            transaction {
                val booking = assertNotNull(repo.bookingsFor(listOf(invoiceId))[invoiceId])
                assertNull(booking.paidAt, "PAID_AT was named for clearing")
                assertNull(booking.costAmount, "COST_AMOUNT was named for clearing")
                assertEquals("3400", booking.accountNo, "an unnamed field must survive")
                assertEquals("70001", booking.bpAccountNo, "an unnamed field must survive")
                assertEquals("Wareneinkauf", booking.bookingText, "an unnamed field must survive")
            }
        }
    }

    /**
     * The regression anchor for the contract this mechanism could most easily weaken: an empty
     * clear-set must behave exactly like the old two-argument call. If this ever goes red, clearing
     * has leaked into the default path.
     */
    @Test
    fun `an empty clear set still means leave everything unchanged`() {
        scenario {
            val invoiceId =
                transaction {
                    val invoice = repo.create(null, header("RE-CLEAR-2"))
                    repo.upsertBooking(
                        invoice.id,
                        InvoiceBookingChange(
                            accountNo = "3400",
                            bookingText = "Wareneinkauf",
                            paymentDunningBlock = true,
                        ),
                    )
                    invoice.id
                }

            transaction {
                repo.upsertBooking(invoiceId, InvoiceBookingChange(bpAccountNo = "70001", clearFields = emptySet()))
            }

            transaction {
                val booking = assertNotNull(repo.bookingsFor(listOf(invoiceId))[invoiceId])
                assertEquals("3400", booking.accountNo)
                assertEquals("Wareneinkauf", booking.bookingText)
                assertEquals("70001", booking.bpAccountNo)
                assertEquals(true, booking.paymentDunningBlock)
            }
        }
    }

    /**
     * A field both given a value and named for clearing is ambiguous. The repository resolves it
     * deterministically — clears are applied last, so clearing wins — and the service layer rejects
     * the request outright so an operator never relies on this. Pinned here because "deterministic"
     * is worth nothing if it is not asserted.
     */
    @Test
    fun `clearing wins when a field is both set and named for clearing`() {
        scenario {
            val invoiceId =
                transaction {
                    repo.create(null, header("RE-CLEAR-3")).id
                }

            transaction {
                repo.upsertBooking(
                    invoiceId,
                    InvoiceBookingChange(
                        accountNo = "3400",
                        clearFields = setOf(ClearableBookingField.ACCOUNT_NO),
                    ),
                )
            }

            transaction {
                assertNull(repo.bookingsFor(listOf(invoiceId))[invoiceId]?.accountNo)
            }
        }
    }

    @Test
    fun `an omitted dunning block defaults to false on create`() {
        scenario {
            transaction {
                val invoice = repo.create(null, header("RE-5"))
                val booking = repo.upsertBooking(invoice.id, InvoiceBookingChange(accountNo = "3400"))
                assertFalse(booking.paymentDunningBlock)
            }
        }
    }

    /**
     * Deliberately split across two transactions. within one transaction the former Exposed identity map could
     * serve the entity straight back from memory, which would assert the `BigDecimal` we just wrote
     * rather than what `DECIMAL(19,4)` actually stored. Reopening forces a real read.
     */
    @Test
    fun `vat breakdown rows survive a round trip with four-decimal amounts`() {
        scenario {
            val invoiceId =
                transaction {
                    val invoice = repo.create(null, header("RE-3"))
                    repo.replaceVatBreakdown(
                        invoice.id,
                        listOf(
                            VatBreakdownRow(
                                vatCategoryCode = "S",
                                vatRate = BigDecimal("19.00"),
                                taxableAmount = BigDecimal("100.1234"),
                                vatAmount = BigDecimal("19.0234"),
                            ),
                        ),
                    )
                    invoice.id
                }

            transaction {
                val rows = repo.vatBreakdownFor(listOf(invoiceId)).getValue(invoiceId)
                assertEquals(1, rows.size)
                assertEquals(BigDecimal("100.1234"), rows[0].taxableAmount)
                assertEquals(BigDecimal("19.0234"), rows[0].vatAmount)
            }
        }
    }

    @Test
    fun `replaceVatBreakdown replaces rather than merges`() {
        scenario {
            transaction {
                val invoice = repo.create(null, header("RE-6"))
                repo.replaceVatBreakdown(
                    invoice.id,
                    listOf(
                        VatBreakdownRow("S", BigDecimal("19.00"), BigDecimal("100.00"), BigDecimal("19.00")),
                        VatBreakdownRow("S", BigDecimal("7.00"), BigDecimal("50.00"), BigDecimal("3.50")),
                    ),
                )
                repo.replaceVatBreakdown(
                    invoice.id,
                    listOf(
                        VatBreakdownRow("Z", BigDecimal("0.00"), BigDecimal("10.00"), BigDecimal("0.00")),
                    ),
                )

                val rows = repo.vatBreakdownFor(listOf(invoice.id)).getValue(invoice.id)
                assertEquals(1, rows.size)
                assertEquals("Z", rows[0].vatCategoryCode)
            }
        }
    }

    @Test
    fun `replaceInvoiceLines replaces the whole set`() {
        scenario {
            transaction {
                val invoice = repo.create(null, header("RE-7"))
                repo.replaceLines(
                    invoice.id,
                    listOf(
                        InvoiceLineRow(
                            lineId = "1",
                            itemName = "Kaffee",
                            quantity = BigDecimal("2.0000"),
                            unitCode = "C62",
                            netUnitPrice = BigDecimal("1.2345"),
                            lineNetAmount = BigDecimal("2.4690"),
                            vatCategoryCode = "S",
                            vatRate = BigDecimal("19.00"),
                        ),
                        InvoiceLineRow(
                            lineId = "2",
                            itemName = "Tee",
                            quantity = BigDecimal("1.0000"),
                            unitCode = "C62",
                            netUnitPrice = BigDecimal("2.0000"),
                            lineNetAmount = BigDecimal("2.0000"),
                            vatCategoryCode = "S",
                            vatRate = BigDecimal("19.00"),
                        ),
                    ),
                )
                // Same lineId "1" again — a merge would collide on the (invoiceId, lineId) unique index.
                repo.replaceLines(
                    invoice.id,
                    listOf(
                        InvoiceLineRow(
                            lineId = "1",
                            itemName = "Kakao",
                            quantity = BigDecimal("1.0000"),
                            unitCode = "C62",
                            netUnitPrice = BigDecimal("3.3333"),
                            lineNetAmount = BigDecimal("3.3333"),
                            vatCategoryCode = "S",
                            vatRate = BigDecimal("19.00"),
                        ),
                    ),
                )

                val lines = repo.linesFor(listOf(invoice.id)).getValue(invoice.id)
                assertEquals(1, lines.size)
                assertEquals("Kakao", lines[0].itemName)
                assertEquals(BigDecimal("3.3333"), lines[0].netUnitPrice)
            }
        }
    }

    /**
     * Split across two transactions for the same reason as the VAT-breakdown round trip: within one
     * transaction the former Exposed identity map could serve the entity from memory rather than the DB.
     */
    @Test
    fun `allowance and charge rows survive a round trip`() {
        scenario {
            val invoiceId =
                transaction {
                    val invoice = repo.create(null, header("RE-AC-1"))
                    repo.replaceAllowancesCharges(
                        invoice.id,
                        listOf(
                            AllowanceChargeRow(
                                isCharge = false,
                                amount = BigDecimal("5.0000"),
                                vatCategoryCode = "S",
                                vatRate = BigDecimal("19.00"),
                                baseAmount = BigDecimal("100.0000"),
                                percentage = BigDecimal("5.00"),
                                reasonCode = "95",
                                reasonText = "Skonto",
                            ),
                            AllowanceChargeRow(
                                isCharge = true,
                                amount = BigDecimal("9.9900"),
                                vatCategoryCode = "S",
                                vatRate = BigDecimal("19.00"),
                                reasonText = "Versandkosten",
                            ),
                        ),
                    )
                    invoice.id
                }

            transaction {
                val rows = repo.allowancesChargesFor(listOf(invoiceId)).getValue(invoiceId).sortedBy { it.id }
                assertEquals(2, rows.size)

                assertEquals(false, rows[0].isCharge)
                assertEquals(BigDecimal("5.0000"), rows[0].amount)
                assertEquals(BigDecimal("100.0000"), rows[0].baseAmount)
                assertEquals(BigDecimal("5.00"), rows[0].percentage)
                assertEquals("95", rows[0].reasonCode)
                assertEquals("Skonto", rows[0].reasonText)
                assertEquals("S", rows[0].vatCategoryCode)
                assertEquals(BigDecimal("19.00"), rows[0].vatRate)

                assertEquals(true, rows[1].isCharge)
                assertEquals(BigDecimal("9.9900"), rows[1].amount)
                assertEquals("Versandkosten", rows[1].reasonText)
                assertNull(rows[1].baseAmount)
                assertNull(rows[1].percentage)
                assertNull(rows[1].reasonCode)
            }
        }
    }

    @Test
    fun `replaceAllowancesCharges replaces the whole set`() {
        scenario {
            val invoiceId =
                transaction {
                    val invoice = repo.create(null, header("RE-AC-2"))
                    repo.replaceAllowancesCharges(
                        invoice.id,
                        listOf(
                            AllowanceChargeRow(
                                isCharge = false,
                                amount = BigDecimal("5.0000"),
                                vatCategoryCode = "S",
                                vatRate = BigDecimal("19.00"),
                                reasonText = "Skonto",
                            ),
                            AllowanceChargeRow(
                                isCharge = true,
                                amount = BigDecimal("9.9900"),
                                vatCategoryCode = "S",
                                vatRate = BigDecimal("19.00"),
                                reasonText = "Versandkosten",
                            ),
                        ),
                    )
                    repo.replaceAllowancesCharges(
                        invoice.id,
                        listOf(
                            AllowanceChargeRow(
                                isCharge = true,
                                amount = BigDecimal("1.5000"),
                                vatCategoryCode = "Z",
                                vatRate = BigDecimal("0.00"),
                                reasonText = "Verpackung",
                            ),
                        ),
                    )
                    invoice.id
                }

            transaction {
                val rows = repo.allowancesChargesFor(listOf(invoiceId)).getValue(invoiceId)
                assertEquals(1, rows.size)
                assertEquals(true, rows[0].isCharge)
                assertEquals(BigDecimal("1.5000"), rows[0].amount)
                assertEquals("Verpackung", rows[0].reasonText)
                assertEquals("Z", rows[0].vatCategoryCode)
            }
        }
    }

    @Test
    fun `firstBySourceDocument finds the invoice for its document`() {
        scenario {
            val admin = db.seed.employeeByUsername("admin")
            val document =
                db.seed.createDocument(
                    filename = "re-8.pdf",
                    fileType = "INVOICE",
                    filePath = "/tmp/re-8.pdf",
                    fileSize = 1024L,
                    uploadedAt = currentTimeStamp(),
                    uploadedBy = admin.id,
                    contentHash = "hash-re-8",
                )
            transaction {
                val invoice = repo.create(document.id, header("RE-8"))

                assertEquals(invoice.id, repo.firstBySourceDocument(document.id)?.id)
                assertNull(repo.firstBySourceDocument(999_999L))
            }
        }
    }
}
