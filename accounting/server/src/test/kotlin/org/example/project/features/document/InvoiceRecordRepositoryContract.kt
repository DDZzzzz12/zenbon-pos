package org.example.project.features.document

import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDateTime
import org.example.project.accounting.db.AccountingDatabases
import org.example.project.core.domain.enums.document.ClearableBookingField
import org.example.project.db.DatabaseEngine
import org.example.project.features.document.data.repository.INVOICE_BOOKING_KEY
import org.example.project.features.document.data.repository.INVOICE_LINE_KEY
import org.example.project.features.document.data.repository.InvoiceRecordRepositoryImpl
import org.example.project.features.document.data.service.InvoiceStornoPairIds
import org.example.project.features.document.data.service.InvoiceStornoResolver
import org.example.project.features.document.domain.models.InvoiceBookingChange
import org.example.project.features.document.domain.models.InvoiceBookingRecord
import org.example.project.features.document.domain.models.InvoiceHeader
import org.example.project.features.document.domain.models.InvoiceRecord
import org.example.project.features.document.domain.models.InvoiceStornoKey
import org.example.project.features.document.domain.models.UncapturedInvoiceDocument
import org.example.project.features.document.domain.repository.AllowanceChargeRow
import org.example.project.features.document.domain.repository.InvoiceLineRow
import org.example.project.features.document.domain.repository.InvoiceRecordRepository
import org.example.project.features.document.domain.repository.VatBreakdownRow
import org.example.project.features.supplier.AccountingTestRows
import org.example.project.money.Decimal
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Behaviour [InvoiceRecordRepositoryImpl] must show on every engine. Subclasses supply a fresh, empty
 * database with the accounting schema per test through [newEngine]. Every call runs inside the engine's own
 * write transaction, as the services run it; `created_at`/`updated_at` come from the mutable [now].
 */
abstract class InvoiceRecordRepositoryContract {
    abstract fun newEngine(): DatabaseEngine

    /** Cleanup that must run once the engine is closed (deleting a database file). */
    protected open fun afterEngineClosed() = Unit

    protected lateinit var engine: DatabaseEngine
    private lateinit var repository: InvoiceRecordRepository
    private var now = LocalDateTime.parse("2026-07-01T08:00:00")

    @BeforeEach
    fun setUpContract() {
        engine = newEngine()
        repository = InvoiceRecordRepositoryImpl(engine) { now }
    }

    @AfterEach
    fun closeEngine() {
        engine.close()
        afterEngineClosed()
    }

    private fun <T> write(block: () -> T): T = runBlocking { engine.transactor.run(write = true, block = block) }

    private fun at(text: String) = LocalDateTime.parse(text)

    private fun document(): Long = write { AccountingTestRows.document(engine, fileType = "INVOICE") }

    /** Every header field set, money at the column scale so it reads back equal. */
    private fun fullHeader(number: String = "RE-1") =
        InvoiceHeader(
            eInvoiceFormat = "XRECHNUNG_CII",
            extractionSource = "EINVOICE_XML",
            invoiceNumber = number,
            issueDate = at("2026-03-02T00:00:00"),
            dueDate = at("2026-04-01T00:00:00"),
            deliveryDate = at("2026-02-28T00:00:00"),
            currency = "USD",
            invoiceTypeCode = "384",
            precedingInvoiceReference = "RE-0",
            buyerReference = "LEITWEG-1",
            sellerName = "ACME GmbH",
            sellerVatId = "DE123456789",
            sellerTaxNumber = "12/345/67890",
            sellerStreet = "Hauptstr. 1",
            sellerZip = "10115",
            sellerCity = "Berlin",
            sellerCountry = "DE",
            sellerPhone = "+49 30 1234",
            sellerEmail = "rechnung@acme.example",
            paymentIban = "DE89370400440532013000",
            paymentReference = "RE-1 / Kd 7",
            paymentTermsText = "14 Tage netto",
            lineNetTotal = BigDecimal("100.0000"),
            taxExclusiveTotal = BigDecimal("100.0000"),
            taxTotal = BigDecimal("19.0000"),
            taxInclusiveTotal = BigDecimal("119.0000"),
            amountDue = BigDecimal("119.0000"),
        )

    /** Only the NOT NULL header fields set. */
    private fun bareHeader(number: String? = null) =
        InvoiceHeader(
            eInvoiceFormat = null,
            extractionSource = "MANUAL",
            invoiceNumber = number,
            issueDate = null,
            dueDate = null,
            deliveryDate = null,
            currency = "EUR",
            invoiceTypeCode = "380",
            precedingInvoiceReference = null,
            buyerReference = null,
            sellerName = null,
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

    private fun create(
        header: InvoiceHeader = bareHeader(),
        sourceDocumentId: Long? = null,
    ): InvoiceRecord = write { repository.create(sourceDocumentId, header) }

    private fun line(
        lineId: String,
        name: String = "Kaffee",
    ) = InvoiceLineRow(
        lineId = lineId,
        itemName = name,
        quantity = BigDecimal("2.0000"),
        unitCode = "C62",
        netUnitPrice = BigDecimal("1.2345"),
        lineNetAmount = BigDecimal("2.4690"),
        vatCategoryCode = "S",
        vatRate = BigDecimal("19.00"),
        itemDescription = "Bohnen",
        sellerItemId = "S-$lineId",
        buyerItemId = "B-$lineId",
        itemStandardId = "GTIN-$lineId",
    )

    private fun vat(
        rate: String,
        description: String? = null,
    ) = VatBreakdownRow(
        vatCategoryCode = "S",
        vatRate = BigDecimal(rate),
        taxableAmount = BigDecimal("100.0000"),
        vatAmount = BigDecimal("19.0000"),
        exemptionReasonCode = "VATEX-1",
        exemptionReasonText = "Befreit",
        description = description,
    )

    private fun allowance(
        isCharge: Boolean,
        reason: String,
    ) = AllowanceChargeRow(
        isCharge = isCharge,
        amount = BigDecimal("5.0000"),
        vatCategoryCode = "S",
        vatRate = BigDecimal("19.00"),
        baseAmount = BigDecimal("100.0000"),
        percentage = BigDecimal("5.00"),
        reasonCode = "95",
        reasonText = reason,
    )

    @Test
    fun `create stores every header field and returns the stored row`() {
        val documentId = document()
        now = at("2026-07-01T08:00:00.123456")

        val created = create(fullHeader(), sourceDocumentId = documentId)

        assertEquals(fullHeader(), created.header)
        assertEquals(documentId, created.sourceDocumentId)
        assertEquals(at("2026-07-01T08:00:00.123456"), created.createdAt)
        assertNull(created.updatedAt)
        assertNull(created.reviewedAt)
        assertNull(created.openAmount)
        assertNull(created.supplierId)
        assertNull(created.contractId)
        assertEquals(created, write { repository.findById(created.id) })

        val bare = create(bareHeader("RE-BARE"), sourceDocumentId = null)
        assertNull(bare.sourceDocumentId, "a bare XRechnung has no Beleg")
        assertEquals(bareHeader("RE-BARE"), bare.header)
        assertNull(write { repository.findById(bare.id + 1000) })
    }

    @Test
    fun `create refuses an unknown source document with NoSuchElementException`() {
        val error = assertFailsWith<NoSuchElementException> { create(bareHeader(), sourceDocumentId = 4711) }

        assertEquals("Document not found: 4711", error.message)
        assertEquals(emptyList(), write { repository.findAll() })
    }

    @Test
    fun `updateHeader replaces every header field including nulls and stamps updated_at, and an unknown id is false`() {
        val created = create(fullHeader(), sourceDocumentId = document())
        now = at("2026-07-02T09:00:00")

        assertTrue(write { repository.updateHeader(created.id, bareHeader("RE-NEU")) })

        val updated = assertNotNull(write { repository.findById(created.id) })
        assertEquals(bareHeader("RE-NEU"), updated.header, "every field written, nulls included")
        assertEquals(at("2026-07-02T09:00:00"), updated.updatedAt)
        assertEquals(created.createdAt, updated.createdAt)
        assertEquals(created.sourceDocumentId, updated.sourceDocumentId, "identity is not reachable from the header")

        now = at("2026-07-03T09:00:00")
        assertTrue(write { repository.updateHeader(created.id, fullHeader("RE-2")) })
        assertEquals(fullHeader("RE-2"), write { repository.findById(created.id) }?.header)

        assertFalse(write { repository.updateHeader(created.id + 1000, fullHeader()) })
    }

    @Test
    fun `decimals round half up to the column scale and read back at it`() {
        val header =
            bareHeader().copy(
                lineNetTotal = BigDecimal("100.12345"),
                taxTotal = BigDecimal("-0.00005"),
                amountDue = BigDecimal("850"),
            )
        val created = create(header)
        write { repository.replaceVatBreakdown(created.id, listOf(vat("19.005").copy(taxableAmount = BigDecimal("-12.34565")))) }
        write { repository.replaceLines(created.id, listOf(line("1").copy(quantity = BigDecimal("1"), vatRate = BigDecimal("7")))) }
        write {
            repository.upsertBooking(created.id, InvoiceBookingChange(costAmount = BigDecimal("0.00005")))
        }

        val stored = assertNotNull(write { repository.findById(created.id) })
        assertEquals(BigDecimal("100.1235"), stored.header.lineNetTotal)
        assertEquals(BigDecimal("-0.0001"), stored.header.taxTotal)
        assertEquals(BigDecimal("850.0000"), stored.header.amountDue)
        assertEquals(created.header, stored.header, "create returns the stored, rounded row")
        val breakdown = write { repository.vatBreakdownFor(listOf(created.id)) }.getValue(created.id).single()
        assertEquals(BigDecimal("19.01"), breakdown.vatRate)
        assertEquals(BigDecimal("-12.3457"), breakdown.taxableAmount)
        val stored1 = write { repository.linesFor(listOf(created.id)) }.getValue(created.id).single()
        assertEquals(BigDecimal("1.0000"), stored1.quantity)
        assertEquals(BigDecimal("7.00"), stored1.vatRate)
        assertEquals(BigDecimal("0.0001"), write { repository.bookingsFor(listOf(created.id)) }.getValue(created.id).costAmount)
    }

    @Test
    fun `the three child replacements replace the whole set in input order, stamp updated_at and refuse an unknown invoice`() {
        val invoice = create()
        val other = create()
        write { repository.replaceLines(other.id, listOf(line("x"))) }

        now = at("2026-07-02T10:00:00")
        write { repository.replaceLines(invoice.id, listOf(line("b", "Tee"), line("a", "Kaffee"), line("c", "Kakao"))) }
        assertEquals(at("2026-07-02T10:00:00"), write { repository.findById(invoice.id) }?.updatedAt)
        val lines = write { repository.linesFor(listOf(invoice.id)) }.getValue(invoice.id)
        assertEquals(listOf("b", "a", "c"), lines.map { it.lineId }, "input order, not line-id order")
        assertEquals(line("b", "Tee"), lines[0].toRow())

        now = at("2026-07-02T11:00:00")
        write { repository.replaceLines(invoice.id, listOf(line("a", "Ersatz"))) }
        assertEquals(listOf("Ersatz"), write { repository.linesFor(listOf(invoice.id)) }.getValue(invoice.id).map { it.itemName })
        assertEquals(at("2026-07-02T11:00:00"), write { repository.findById(invoice.id) }?.updatedAt)

        now = at("2026-07-02T12:00:00")
        write { repository.replaceVatBreakdown(invoice.id, listOf(vat("19.00", "Waren"), vat("7.00"))) }
        val breakdown = write { repository.vatBreakdownFor(listOf(invoice.id)) }.getValue(invoice.id)
        assertEquals(listOf(BigDecimal("19.00"), BigDecimal("7.00")), breakdown.map { it.vatRate })
        assertEquals(vat("19.00", "Waren"), breakdown[0].toRow())
        assertEquals(at("2026-07-02T12:00:00"), write { repository.findById(invoice.id) }?.updatedAt)
        write { repository.replaceVatBreakdown(invoice.id, listOf(vat("0.00"))) }
        assertEquals(listOf(BigDecimal("0.00")), write { repository.vatBreakdownFor(listOf(invoice.id)) }.getValue(invoice.id).map { it.vatRate })

        now = at("2026-07-02T13:00:00")
        write { repository.replaceAllowancesCharges(invoice.id, listOf(allowance(true, "Versand"), allowance(false, "Skonto"))) }
        val charges = write { repository.allowancesChargesFor(listOf(invoice.id)) }.getValue(invoice.id)
        assertEquals(listOf("Versand", "Skonto"), charges.map { it.reasonText })
        assertEquals(allowance(true, "Versand"), charges[0].toRow())
        assertEquals(at("2026-07-02T13:00:00"), write { repository.findById(invoice.id) }?.updatedAt)

        now = at("2026-07-02T14:00:00")
        write {
            repository.replaceLines(invoice.id, emptyList())
            repository.replaceVatBreakdown(invoice.id, emptyList())
            repository.replaceAllowancesCharges(invoice.id, emptyList())
        }
        assertNull(write { repository.linesFor(listOf(invoice.id)) }[invoice.id], "an empty list clears")
        assertNull(write { repository.vatBreakdownFor(listOf(invoice.id)) }[invoice.id])
        assertNull(write { repository.allowancesChargesFor(listOf(invoice.id)) }[invoice.id])
        assertEquals(at("2026-07-02T14:00:00"), write { repository.findById(invoice.id) }?.updatedAt, "clearing is a change too")
        assertEquals(listOf("x"), write { repository.linesFor(listOf(other.id)) }.getValue(other.id).map { it.lineId }, "another invoice keeps its rows")

        val missing = invoice.id + 1000
        listOf<() -> Unit>(
            { repository.replaceLines(missing, listOf(line("1"))) },
            { repository.replaceVatBreakdown(missing, listOf(vat("19.00"))) },
            { repository.replaceAllowancesCharges(missing, emptyList()) },
        ).forEach { call ->
            val error = assertFailsWith<NoSuchElementException> { write { call() } }
            assertEquals("Invoice not found: $missing", error.message)
        }
    }

    @Test
    fun `the unique key refuses a duplicate line id on one invoice`() {
        val invoice = create()
        write { repository.replaceLines(invoice.id, listOf(line("1"))) }

        val error =
            runCatching {
                write {
                    AccountingDatabases.create(engine.driver).invoiceChildrenQueries.insertLine(
                        invoiceId = invoice.id,
                        lineId = "1",
                        itemName = "Doppelt",
                        itemDescription = null,
                        quantity = Decimal.parse("1"),
                        unitCode = "C62",
                        netUnitPrice = Decimal.parse("1"),
                        lineNetAmount = Decimal.parse("1"),
                        vatCategoryCode = "S",
                        vatRate = Decimal.parse("19"),
                        sellerItemId = null,
                        buyerItemId = null,
                        itemStandardId = null,
                    )
                }
            }.exceptionOrNull()

        assertNotNull(error, "the second line with id 1 is refused")
        assertTrue(engine.errors.violates(error, INVOICE_LINE_KEY), "by the (invoice_id, line_id) key: $error")
        assertEquals(1, write { repository.linesFor(listOf(invoice.id)) }.getValue(invoice.id).size)
    }

    @Test
    fun `upsertBooking creates with the defaults, leaves what is null, clears what is named, and never touches the invoice`() {
        val invoice = create(fullHeader())
        now = at("2026-07-05T08:00:00")

        val created = write { repository.upsertBooking(invoice.id, InvoiceBookingChange(accountNo = "3400", bookingText = "Wareneinkauf")) }
        assertEquals(invoice.id, created.invoiceId)
        assertEquals("3400", created.accountNo)
        assertEquals("Wareneinkauf", created.bookingText)
        assertFalse(created.paymentDunningBlock, "the column default")
        assertNull(created.bpAccountNo)
        assertNull(created.paidAt)
        assertEquals(created, write { repository.bookingsFor(listOf(invoice.id)) }[invoice.id])

        val paidAt = at("2026-02-01T09:15:30")
        val updated =
            write {
                repository.upsertBooking(
                    invoice.id,
                    InvoiceBookingChange(
                        bpAccountNo = "70001",
                        costAmount = BigDecimal("10.50"),
                        paymentDunningBlock = true,
                        paidAt = paidAt,
                        clearFields = setOf(ClearableBookingField.BOOKING_TEXT),
                    ),
                )
            }
        assertEquals(created.id, updated.id, "one row per invoice")
        assertEquals("3400", updated.accountNo, "a null leaves the stored value")
        assertEquals("70001", updated.bpAccountNo)
        assertNull(updated.bookingText, "a named field is cleared")
        assertEquals(BigDecimal("10.5000"), updated.costAmount)
        assertTrue(updated.paymentDunningBlock)
        assertEquals(paidAt, updated.paidAt)

        val cleared =
            write {
                repository.upsertBooking(
                    invoice.id,
                    InvoiceBookingChange(accountNo = "4400", clearFields = setOf(ClearableBookingField.ACCOUNT_NO, ClearableBookingField.PAID_AT)),
                )
            }
        assertNull(cleared.accountNo, "clearing wins")
        assertNull(cleared.paidAt)
        assertEquals("70001", cleared.bpAccountNo)

        assertEquals(invoice, write { repository.findById(invoice.id) }, "the invoice row, updated_at included, is untouched")

        val missing = invoice.id + 1000
        val error = assertFailsWith<NoSuchElementException> { write { repository.upsertBooking(missing, InvoiceBookingChange(accountNo = "1")) } }
        assertEquals("Invoice not found: $missing", error.message)
    }

    @Test
    fun `the unique key refuses a second booking row for one invoice`() {
        val invoice = create()
        write { repository.upsertBooking(invoice.id, InvoiceBookingChange(accountNo = "3400")) }

        val error =
            runCatching {
                write {
                    AccountingDatabases.create(engine.driver).invoiceChildrenQueries.insertBooking(
                        invoiceId = invoice.id,
                        accountNo = "9999",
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
                }
            }.exceptionOrNull()

        assertNotNull(error, "the second booking row is refused")
        assertTrue(engine.errors.violates(error, INVOICE_BOOKING_KEY), "by the invoice_id key: $error")
        assertEquals("3400", write { repository.bookingsFor(listOf(invoice.id)) }[invoice.id]?.accountNo)
    }

    @Test
    fun `a booking write leaves the header untouched and a header update leaves the booking untouched`() {
        val invoice = create(fullHeader())
        val booking = write { repository.upsertBooking(invoice.id, InvoiceBookingChange(accountNo = "70000", bookingText = "Ware")) }
        assertEquals(invoice, write { repository.findById(invoice.id) })

        now = at("2026-07-06T08:00:00")
        write { repository.updateHeader(invoice.id, fullHeader("RE-NEU").copy(sellerName = "Neu GmbH")) }
        write { repository.replaceVatBreakdown(invoice.id, listOf(vat("19.00"))) }

        assertEquals(booking, write { repository.bookingsFor(listOf(invoice.id)) }[invoice.id])
        assertEquals("Neu GmbH", write { repository.findById(invoice.id) }?.header?.sellerName)
    }

    @Test
    fun `linkSupplierIfUnlinked links once and leaves updated_at alone`() {
        write { AccountingTestRows.shop(engine) }
        val first = write { AccountingTestRows.supplierWithParty(engine, "Erste GmbH") }
        val second = write { AccountingTestRows.supplierWithParty(engine, "Zweite GmbH") }
        val invoice = create()
        now = at("2026-07-07T08:00:00")

        assertTrue(write { repository.linkSupplierIfUnlinked(invoice.id, first) })
        assertFalse(write { repository.linkSupplierIfUnlinked(invoice.id, second) }, "an existing link wins")
        assertFalse(write { repository.linkSupplierIfUnlinked(invoice.id + 1000, first) })

        val stored = assertNotNull(write { repository.findById(invoice.id) })
        assertEquals(first, stored.supplierId)
        assertNull(stored.updatedAt)
    }

    @Test
    fun `markReviewed keeps the first stamp and leaves updated_at alone`() {
        val invoice = create()

        assertTrue(write { repository.markReviewed(invoice.id, at("2026-07-08T08:00:00")) })
        assertFalse(write { repository.markReviewed(invoice.id, at("2026-07-09T08:00:00")) }, "the first stamp wins")
        assertFalse(write { repository.markReviewed(invoice.id + 1000, at("2026-07-09T08:00:00")) })

        val stored = assertNotNull(write { repository.findById(invoice.id) })
        assertEquals(at("2026-07-08T08:00:00"), stored.reviewedAt)
        assertNull(stored.updatedAt)
    }

    @Test
    fun `settleStornoHalf zeroes the residual, keeps an earlier review stamp and stamps updated_at`() {
        val reviewed =
            write {
                AccountingTestRows.invoice(engine, null, openAmount = "123.4567", reviewedAt = at("2026-03-01T12:00:00"))
            }
        val unreviewed = write { AccountingTestRows.invoice(engine, null, openAmount = "50.00") }
        now = at("2026-07-10T08:00:00")

        write {
            repository.settleStornoHalf(reviewed, at("2026-07-10T07:59:59"))
            repository.settleStornoHalf(unreviewed, at("2026-07-10T07:59:59"))
        }

        val first = assertNotNull(write { repository.findById(reviewed) })
        assertEquals(BigDecimal("0.0000"), first.openAmount)
        assertEquals(at("2026-03-01T12:00:00"), first.reviewedAt, "an earlier stamp is kept")
        assertEquals(at("2026-07-10T08:00:00"), first.updatedAt)
        val second = assertNotNull(write { repository.findById(unreviewed) })
        assertEquals(BigDecimal("0.0000"), second.openAmount)
        assertEquals(at("2026-07-10T07:59:59"), second.reviewedAt)
        assertEquals(at("2026-07-10T08:00:00"), second.updatedAt)

        val missing = unreviewed + 1000
        val error = assertFailsWith<NoSuchElementException> { write { repository.settleStornoHalf(missing, now) } }
        assertEquals("Invoice not found: $missing", error.message)
    }

    @Test
    fun `findByIds and the child reads chunk past 500 ids and keep id order per invoice`() {
        val ids =
            write {
                (1..501).map { n -> repository.create(null, bareHeader("RE-$n")).id }
            }
        val first = ids.first()
        val last = ids.last()
        write {
            repository.replaceLines(first, listOf(line("b"), line("a")))
            repository.replaceLines(last, listOf(line("z"), line("y"), line("x")))
            repository.replaceVatBreakdown(last, listOf(vat("7.00"), vat("19.00")))
            repository.replaceVatBreakdown(first, listOf(vat("19.00"), vat("0.00")))
            repository.replaceAllowancesCharges(last, listOf(allowance(false, "Skonto"), allowance(true, "Fracht")))
            repository.upsertBooking(first, InvoiceBookingChange(accountNo = "1"))
            repository.upsertBooking(last, InvoiceBookingChange(accountNo = "501"))
        }
        val asked = ids.reversed() + ids.first() + (last + 1000)

        val invoices = write { repository.findByIds(asked) }
        assertEquals(ids.toSet(), invoices.keys, "every id across both chunks, an unknown one absent")
        assertEquals("RE-501", invoices.getValue(last).header.invoiceNumber)

        val lines = write { repository.linesFor(asked) }
        assertEquals(setOf(first, last), lines.keys, "an invoice without rows is absent")
        assertEquals(listOf("b", "a"), lines.getValue(first).map { it.lineId })
        assertEquals(listOf("z", "y", "x"), lines.getValue(last).map { it.lineId })
        val breakdown = write { repository.vatBreakdownFor(asked) }
        assertEquals(listOf(BigDecimal("19.00"), BigDecimal("0.00")), breakdown.getValue(first).map { it.vatRate })
        assertEquals(listOf(BigDecimal("7.00"), BigDecimal("19.00")), breakdown.getValue(last).map { it.vatRate })
        assertEquals(listOf("Skonto", "Fracht"), write { repository.allowancesChargesFor(asked) }.getValue(last).map { it.reasonText })
        val bookings = write { repository.bookingsFor(asked) }
        assertEquals(mapOf(first to "1", last to "501"), bookings.mapValues { it.value.accountNo })

        assertEquals(emptyMap(), write { repository.findByIds(emptyList()) })
        assertEquals(emptyMap(), write { repository.linesFor(emptyList()) })
        assertEquals(emptyMap<Long, InvoiceBookingRecord>(), write { repository.bookingsFor(emptyList()) })
    }

    @Test
    fun `firstBySourceDocument(s) take the earliest invoice by id, omit documents without one and key no invoice without a document`() {
        val withTwo = document()
        val withOne = document()
        val withNone = document()
        val earliest = create(bareHeader("RE-ERSTE"), withTwo)
        create(bareHeader("RE-ZWEITE"), withTwo)
        val single = create(bareHeader("RE-EINZEL"), withOne)
        create(bareHeader("RE-OHNE-PDF"), null)

        assertEquals(earliest, write { repository.firstBySourceDocument(withTwo) })
        assertEquals(single, write { repository.firstBySourceDocument(withOne) })
        assertNull(write { repository.firstBySourceDocument(withNone) })

        val batch = write { repository.firstBySourceDocuments(listOf(withTwo, withOne, withNone, withTwo)) }
        assertEquals(mapOf(withTwo to earliest, withOne to single), batch)
        assertEquals(emptyMap(), write { repository.firstBySourceDocuments(emptyList()) })
    }

    private fun invoiceRow(
        documentId: Long? = null,
        number: String? = null,
        issueDate: String? = null,
        reviewedAt: String? = null,
        source: String = "MANUAL",
        preceding: String? = null,
    ): Long =
        write {
            AccountingTestRows.invoice(
                engine,
                null,
                invoiceNumber = number,
                sourceDocumentId = documentId,
                extractionSource = source,
                precedingInvoiceReference = preceding,
                issueDate = issueDate?.let(::at),
                reviewedAt = reviewedAt?.let(::at),
            )
        }

    private fun ids(records: List<InvoiceRecord>) = records.map { it.id }

    @Test
    fun `byReviewState partitions and orders a missing issue date last`() {
        val early = invoiceRow(issueDate = "2026-03-01T00:00:00")
        val reviewed = invoiceRow(issueDate = "2026-03-05T00:00:00", reviewedAt = "2026-03-06T00:00:00")
        val undated = invoiceRow()
        val sameDay = invoiceRow(issueDate = "2026-03-05T00:00:00")
        val undatedReviewed = invoiceRow(reviewedAt = "2026-03-06T00:00:00")

        assertEquals(listOf(sameDay, reviewed, early, undatedReviewed, undated), ids(write { repository.byReviewState(null, 50, 0) }))
        assertEquals(listOf(sameDay, early, undated), ids(write { repository.byReviewState(false, 50, 0) }))
        assertEquals(listOf(reviewed, undatedReviewed), ids(write { repository.byReviewState(true, 50, 0) }))
        assertEquals(listOf(reviewed, early), ids(write { repository.byReviewState(null, 2, 1) }), "paged after ordering")
        assertEquals(5L, write { repository.countByReviewState(null) })
        assertEquals(3L, write { repository.countByReviewState(false) })
        assertEquals(2L, write { repository.countByReviewState(true) })
        assertEquals(write { repository.findById(reviewed) }, write { repository.byReviewState(true, 1, 0) }.single(), "the whole record")
    }

    @Test
    fun `uncaptured documents are active INVOICE documents without an invoice, newest first, ties by id`() {
        fun doc(
            name: String,
            uploadedAt: String,
            fileType: String = "INVOICE",
            isActive: Boolean = true,
        ) = write { AccountingTestRows.document(engine, filename = name, uploadedAt = at(uploadedAt), fileType = fileType, isActive = isActive) }
        val oldest = doc("a.pdf", "2026-03-01T10:00:00")
        val tieFirst = doc("b.pdf", "2026-03-03T10:00:00")
        val tieSecond = doc("c.pdf", "2026-03-03T10:00:00")
        doc("inaktiv.pdf", "2026-03-09T10:00:00", isActive = false)
        doc("zbon.pdf", "2026-03-09T10:00:00", fileType = "ZBON_REPORT")
        val captured = doc("erfasst.pdf", "2026-03-09T10:00:00")
        invoiceRow(documentId = captured)
        val capturedTwice = doc("zwei.pdf", "2026-03-09T10:00:00")
        invoiceRow(documentId = capturedTwice)
        invoiceRow(documentId = capturedTwice)

        assertEquals(
            listOf(
                UncapturedInvoiceDocument(tieSecond, "c.pdf"),
                UncapturedInvoiceDocument(tieFirst, "b.pdf"),
                UncapturedInvoiceDocument(oldest, "a.pdf"),
            ),
            write { repository.uncapturedDocuments(50, 0) },
        )
        assertEquals(3L, write { repository.countUncapturedDocuments() })
        assertEquals(listOf(tieFirst), write { repository.uncapturedDocuments(1, 1) }.map { it.documentId })
    }

    @Test
    fun `issuedBetween includes both bounds, drops an inactive Beleg and keeps an invoice without one`() {
        val active = write { AccountingTestRows.document(engine, fileType = "INVOICE") }
        val inactive = write { AccountingTestRows.document(engine, fileType = "INVOICE", isActive = false) }
        val atTo = invoiceRow(documentId = null, issueDate = "2026-03-31T23:59:59")
        invoiceRow(documentId = active, issueDate = "2026-02-28T23:59:59.999999")
        val atFrom = invoiceRow(documentId = active, issueDate = "2026-03-01T00:00:00")
        invoiceRow(documentId = inactive, issueDate = "2026-03-15T00:00:00")
        invoiceRow(documentId = active, issueDate = "2026-03-31T23:59:59.500000")
        invoiceRow(documentId = active, issueDate = "2026-04-01T00:00:00")
        invoiceRow(documentId = active, issueDate = null)
        invoiceRow(documentId = null, issueDate = null)
        val mid = invoiceRow(documentId = active, issueDate = "2026-03-10T12:00:00")

        val scope = write { repository.issuedBetween(at("2026-03-01T00:00:00"), at("2026-03-31T23:59:59")) }

        assertEquals(listOf(atTo, atFrom, mid), ids(scope), "id order")
        assertEquals(write { repository.findById(mid) }, scope.last(), "the whole record")
    }

    /**
     * The AP export's composition: the period's rows, minus [InvoiceStornoResolver.frozenIdsAmong]. The Storno
     * candidates come from the whole Beleg, not the period, so a pair split across months still drops out:
     * an original inside the period cancelled after it, and a correction inside the period of an earlier original.
     */
    @Test
    fun `the AP scope drops either half of a Storno whose other half lies outside the period`() {
        val laterBeleg = document()
        val earlierBeleg = document()
        val liveBeleg = document()
        val cancelledLater = invoiceRow(documentId = laterBeleg, number = "AP-SPAET", issueDate = "2026-03-15T00:00:00")
        val lateCorrection =
            invoiceRow(documentId = laterBeleg, source = "STORNO", preceding = "AP-SPAET", issueDate = "2026-04-02T00:00:00")
        val earlyOriginal = invoiceRow(documentId = earlierBeleg, number = "AP-FRUEH", issueDate = "2026-02-20T00:00:00")
        val correctionInPeriod =
            invoiceRow(documentId = earlierBeleg, source = "STORNO", preceding = "AP-FRUEH", issueDate = "2026-03-05T00:00:00")
        val live = invoiceRow(documentId = liveBeleg, number = "AP-LIVE", issueDate = "2026-03-20T00:00:00")
        val bareLive = invoiceRow(documentId = null, number = "AP-SPAET", issueDate = "2026-03-21T00:00:00")
        val resolver = InvoiceStornoResolver(repository)

        val (scope, frozen) =
            write {
                val rows = repository.issuedBetween(at("2026-03-01T00:00:00"), at("2026-03-31T23:59:59"))
                rows to resolver.frozenIdsAmong(rows)
            }

        assertEquals(listOf(cancelledLater, correctionInPeriod, live, bareLive), ids(scope), "the period's rows, id order")
        assertEquals(setOf(cancelledLater, correctionInPeriod), frozen)
        assertEquals(listOf(live, bareLive), ids(scope).filterNot { it in frozen }, "what the export keeps")
        assertFalse(lateCorrection in ids(scope) || earlyOriginal in ids(scope), "the other halves are outside the period")
    }

    @Test
    fun `stornoKeysOnDocuments lists every invoice on those documents`() {
        val first = document()
        val second = document()
        val unasked = document()
        val original = invoiceRow(documentId = first, number = "RE-1")
        invoiceRow(documentId = unasked, number = "RE-X")
        val onSecond = invoiceRow(documentId = second, number = null)
        val correction = invoiceRow(documentId = first, source = "STORNO", preceding = "RE-1")
        invoiceRow(documentId = null, number = "RE-1")

        assertEquals(
            listOf(
                InvoiceStornoKey(original, first, "MANUAL", "RE-1", null),
                InvoiceStornoKey(onSecond, second, "MANUAL", null, null),
                InvoiceStornoKey(correction, first, "STORNO", null, "RE-1"),
            ),
            write { repository.stornoKeysOnDocuments(listOf(second, first, second)) },
        )
        assertEquals(emptyList(), write { repository.stornoKeysOnDocuments(emptyList()) })
    }

    @Test
    fun `hasAllocations sees any allocation row`() {
        val allocated = create()
        val negative = create()
        val free = create()
        write {
            AccountingTestRows.allocation(engine, allocated.id, "10.00", at("2026-03-02T10:00:00"))
            AccountingTestRows.allocation(engine, negative.id, "-5.00", at("2026-03-02T10:00:00"))
        }

        assertTrue(write { repository.hasAllocations(allocated.id) })
        assertTrue(write { repository.hasAllocations(negative.id) }, "any row, whatever its amount")
        assertFalse(write { repository.hasAllocations(free.id) })
        assertFalse(write { repository.hasAllocations(free.id + 1000) })
    }

    @Test
    fun `findAll walks id order`() {
        val created = listOf(create(bareHeader("RE-3")), create(bareHeader("RE-1")), create(bareHeader("RE-2")))

        assertEquals(created, write { repository.findAll() })
    }

    @Test
    fun `the resolver pairs a correction with its original from either side`() {
        val documentId = document()
        val original = create(bareHeader("RE-1"), documentId)
        val live = create(bareHeader("RE-2"), documentId)
        val correction = create(bareHeader().copy(extractionSource = "STORNO", precedingInvoiceReference = "RE-1"), documentId)
        val bare = create(bareHeader("RE-1"), null)
        val resolver = InvoiceStornoResolver(repository)
        val pair = InvoiceStornoPairIds(originalId = original.id, correctionId = correction.id)

        assertEquals(mapOf(correction.id to pair), write { resolver.pairsFor(listOf(correction)) })
        assertEquals(mapOf(original.id to pair), write { resolver.pairsFor(listOf(original)) })
        assertEquals(
            mapOf(original.id to pair, correction.id to pair),
            write { resolver.pairsFor(listOf(live, correction, bare, original)) },
        )
        assertTrue(write { resolver.isFrozen(original) })
        assertTrue(write { resolver.isFrozen(correction) })
        assertFalse(write { resolver.isFrozen(live) })
        assertFalse(write { resolver.isFrozen(bare) })
        assertEquals(setOf(original.id, correction.id), write { resolver.frozenIdsAmong(listOf(original, live, correction, bare)) })
        assertEquals(setOf(original.id), write { resolver.cancelledIdsAmong(listOf(original, live, correction, bare)) })
        assertEquals(emptyMap(), write { resolver.pairsFor(emptyList()) })
    }

    private fun org.example.project.features.document.domain.models.InvoiceLineRecord.toRow() =
        InvoiceLineRow(
            lineId = lineId,
            itemName = itemName,
            quantity = quantity,
            unitCode = unitCode,
            netUnitPrice = netUnitPrice,
            lineNetAmount = lineNetAmount,
            vatCategoryCode = vatCategoryCode,
            vatRate = vatRate,
            itemDescription = itemDescription,
            sellerItemId = sellerItemId,
            buyerItemId = buyerItemId,
            itemStandardId = itemStandardId,
        )

    private fun org.example.project.features.document.domain.models.InvoiceVatBreakdownRecord.toRow() =
        VatBreakdownRow(
            vatCategoryCode = vatCategoryCode,
            vatRate = vatRate,
            taxableAmount = taxableAmount,
            vatAmount = vatAmount,
            exemptionReasonCode = exemptionReasonCode,
            exemptionReasonText = exemptionReasonText,
            description = description,
        )

    private fun org.example.project.features.document.domain.models.InvoiceAllowanceChargeRecord.toRow() =
        AllowanceChargeRow(
            isCharge = isCharge,
            amount = amount,
            vatCategoryCode = vatCategoryCode,
            vatRate = vatRate,
            baseAmount = baseAmount,
            percentage = percentage,
            reasonCode = reasonCode,
            reasonText = reasonText,
        )
}
