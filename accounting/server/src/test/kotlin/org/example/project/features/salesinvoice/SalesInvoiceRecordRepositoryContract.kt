package org.example.project.features.salesinvoice

import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDateTime
import org.example.project.core.domain.enums.salesinvoice.RevenueOrigin
import org.example.project.core.domain.enums.salesinvoice.SalesInvoiceStatus
import org.example.project.db.DatabaseEngine
import org.example.project.db.adapters.LocalDateTimeTextAdapter
import org.example.project.features.salesinvoice.data.repository.ONE_LIVE_PER_BILL_KEY
import org.example.project.features.salesinvoice.data.repository.SalesInvoiceRecordRepositoryImpl
import org.example.project.features.salesinvoice.domain.models.NewSalesInvoice
import org.example.project.features.salesinvoice.domain.models.NewSalesInvoiceAllowance
import org.example.project.features.salesinvoice.domain.models.NewSalesInvoiceLine
import org.example.project.features.salesinvoice.domain.models.NewSalesInvoiceVatRow
import org.example.project.features.salesinvoice.domain.models.SalesInvoiceIssueSettlement
import org.example.project.features.salesinvoice.domain.models.SalesInvoiceListFilter
import org.example.project.features.salesinvoice.domain.models.SalesInvoiceParty
import org.example.project.features.salesinvoice.domain.models.SalesInvoiceRecord
import org.example.project.features.salesinvoice.domain.models.SalesInvoiceSellerSnapshot
import org.example.project.features.salesinvoice.domain.models.SalesInvoiceTotals
import org.example.project.features.salesinvoice.domain.models.SalesInvoiceTseSnapshot
import org.example.project.features.salesinvoice.domain.repository.SalesInvoiceRecordRepository
import org.example.project.features.salesinvoice.domain.service.StandaloneInvoiceContent
import org.example.project.features.salesinvoice.domain.service.StandaloneLineContent
import org.example.project.features.salesinvoice.domain.service.StandaloneVatRowContent
import org.example.project.features.supplier.AccountingTestRows
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Behaviour [SalesInvoiceRecordRepositoryImpl] must show on every engine. Subclasses supply a fresh, empty database
 * with the accounting schema per test through [newEngine]. Every call runs inside the engine's own write
 * transaction, as the services run it; the ecr stubs (`bill`, `t_order_item`, `bill_promotion`) are key-only rows.
 */
abstract class SalesInvoiceRecordRepositoryContract {
    abstract fun newEngine(): DatabaseEngine

    /** Cleanup that must run once the engine is closed (deleting a database file). */
    protected open fun afterEngineClosed() = Unit

    protected lateinit var engine: DatabaseEngine
    private lateinit var repository: SalesInvoiceRecordRepository
    private var now = LocalDateTime.parse("2026-07-01T08:00:00")

    @BeforeEach
    fun setUpContract() {
        engine = newEngine()
        repository = SalesInvoiceRecordRepositoryImpl(engine, { now })
        write { AccountingTestRows.shop(engine) }
    }

    @AfterEach
    fun closeEngine() {
        engine.close()
        afterEngineClosed()
    }

    private fun <T> write(block: () -> T): T = runBlocking { engine.transactor.run(write = true, block = block) }

    private fun exec(sql: String) = write { engine.driver.execute(null, sql, 0) }

    private fun stub(table: String): Long = write { AccountingTestRows.keyStub(engine, table) }

    private fun draft(
        billId: Long? = null,
        issueDate: String = "2026-03-01T10:00:00",
        buyer: String = "Kunde GmbH",
        debtorId: Long? = null,
        open: String? = null,
        due: String? = null,
        gross: String? = null,
        precedingId: Long? = null,
    ): SalesInvoiceRecord =
        write {
            repository.createDraft(
                NewSalesInvoice(
                    shopId = 1L,
                    revenueOrigin = if (billId == null) RevenueOrigin.STANDALONE else RevenueOrigin.POS_SETTLED,
                    buyer = SalesInvoiceParty(name = buyer),
                    issueDate = LocalDateTime.parse(issueDate),
                    serviceDate = LocalDateTime.parse(issueDate),
                    billId = billId,
                    debtorId = debtorId,
                    precedingSalesInvoiceId = precedingId,
                    totals =
                        SalesInvoiceTotals(
                            openAmount = open?.let(::BigDecimal),
                            amountDue = due?.let(::BigDecimal),
                            taxInclusiveTotal = gross?.let(::BigDecimal),
                        ),
                ),
            )
        }

    /** A timestamp literal in the stored text form, so SQLite compares it as the adapter writes it. */
    private fun stamp(value: String): String = "'${LocalDateTimeTextAdapter.encode(LocalDateTime.parse(value))}'"

    private fun setStatus(
        id: Long,
        status: SalesInvoiceStatus,
    ) = exec("UPDATE sales_invoice SET status = '${status.name}' WHERE id = $id")

    @Test
    fun `a draft round-trips every column, money at scale 4 and rates at scale 2, children in written order`() {
        val bill = stub("bill")
        val item = stub("t_order_item")
        val promotion = stub("bill_promotion")
        val start = LocalDateTime.parse("2026-02-28T19:00:00")
        val stored =
            write {
                repository.createDraft(
                    NewSalesInvoice(
                        shopId = 1L,
                        revenueOrigin = RevenueOrigin.POS_RECEIVABLE,
                        buyer = SalesInvoiceParty("Kunde GmbH", "DE123", "Weg 1", "10117", "Berlin", "DE", "k@x.de"),
                        issueDate = LocalDateTime.parse("2026-03-01T10:00:00"),
                        serviceDate = LocalDateTime.parse("2026-02-28T20:00:00"),
                        invoiceTypeCode = "380",
                        billId = bill,
                        seller = SalesInvoiceSellerSnapshot("Shop", "DE999", "12/345", "Str 2", "80331", "München", "DE"),
                        dueDate = LocalDateTime.parse("2026-03-15T00:00:00"),
                        currency = "EUR",
                        totals =
                            SalesInvoiceTotals(
                                lineNetTotal = BigDecimal("10.1234"),
                                allowanceTotal = BigDecimal("1.5"),
                                chargeTotal = null,
                                taxExclusiveTotal = BigDecimal("8.62345"),
                                taxTotal = BigDecimal("1.6385"),
                                taxInclusiveTotal = BigDecimal("10.2620"),
                                prepaidAmount = BigDecimal("2"),
                                amountDue = BigDecimal("8.2620"),
                                openAmount = BigDecimal("8.2620"),
                            ),
                        paymentTermsText = "14 Tage",
                        notes = "Danke",
                        tse =
                            SalesInvoiceTseSnapshot(
                                "SER",
                                42L,
                                7L,
                                "SIG",
                                "ecdsa",
                                "unixTime",
                                "Kassenbeleg-V1",
                                start,
                                start,
                                1_700_000_000L,
                                1_699_999_999L,
                                "V0;payload",
                            ),
                        lines =
                            listOf(
                                line(lineNo = 2, name = "Second", sourceOrderItemId = item),
                                line(lineNo = 1, name = "First", sourceOrderItemId = null),
                            ),
                        vatRows =
                            listOf(
                                NewSalesInvoiceVatRow("S", BigDecimal("19"), BigDecimal("8.6235"), BigDecimal("1.6385")),
                                NewSalesInvoiceVatRow("Z", BigDecimal("0"), BigDecimal("0"), BigDecimal("0"), "exempt"),
                            ),
                        allowances =
                            listOf(
                                NewSalesInvoiceAllowance(
                                    position = 1,
                                    isCharge = false,
                                    amount = BigDecimal("1.5"),
                                    vatCategoryCode = "S",
                                    vatRate = BigDecimal("19"),
                                    vatAmount = BigDecimal("0.285"),
                                    grossAmount = BigDecimal("1.785"),
                                    baseAmount = BigDecimal("10"),
                                    percentage = BigDecimal("15"),
                                    reasonText = "Aktion: Happy Hour",
                                    reasonCode = "95",
                                    billPromotionId = promotion,
                                ),
                            ),
                    ),
                )
            }

        assertEquals(SalesInvoiceStatus.DRAFT, stored.status)
        assertNull(stored.invoiceNumber)
        assertEquals(now, stored.createdAt)
        assertNull(stored.updatedAt)
        assertEquals(bill, stored.billId)
        assertEquals("Berlin", stored.buyer.city)
        assertEquals("München", stored.seller.city)
        assertEquals(BigDecimal("10.1234"), stored.totals.lineNetTotal)
        assertEquals(BigDecimal("1.5000"), stored.totals.allowanceTotal, "scale 4 at the record")
        assertEquals(BigDecimal("8.6235"), stored.totals.taxExclusiveTotal, "written HALF_UP at the column scale")
        assertEquals(BigDecimal("2.0000"), stored.totals.prepaidAmount)
        assertNull(stored.totals.chargeTotal)
        assertEquals(
            SalesInvoiceTseSnapshot("SER", 42L, 7L, "SIG", "ecdsa", "unixTime", "Kassenbeleg-V1", start, start, 1_700_000_000L, 1_699_999_999L, "V0;payload"),
            stored.tse,
        )

        val aggregate = assertNotNull(write { repository.loadAggregate(stored.id) })
        assertEquals(stored, aggregate.header)
        assertEquals(listOf("Second", "First"), aggregate.lines.map { it.itemName }, "id order, the order written")
        assertEquals(listOf(2, 1), aggregate.lines.map { it.lineNo })
        assertEquals(BigDecimal("19.00"), aggregate.lines.first().vatRate, "a rate at scale 2")
        assertEquals(BigDecimal("1.0000"), aggregate.lines.first().quantity)
        assertEquals(item, aggregate.lines.first().sourceOrderItemId)
        assertEquals(listOf("S", "Z"), aggregate.vatBreakdown.map { it.vatCategoryCode })
        assertEquals(BigDecimal("0.00"), aggregate.vatBreakdown.last().vatRate)
        assertEquals("exempt", aggregate.vatBreakdown.last().exemptionReasonText)
        val allowance = aggregate.allowances.single()
        assertEquals(BigDecimal("0.2850"), allowance.vatAmount)
        assertEquals(BigDecimal("15.00"), allowance.percentage)
        assertEquals(promotion, allowance.billPromotionId)
        assertFalse(allowance.isCharge)
        assertNull(aggregate.booking)
        assertNull(aggregate.preceding)
        assertNull(aggregate.debtor)
    }

    @Test
    fun `the aggregate loads the preceding invoice, the debtor with its party and the booking row`() {
        val party = write { AccountingTestRows.party(engine, "Muster AG") }
        val debtorId = write { AccountingTestRows.debtor(engine, party) }
        val original = draft(debtorId = debtorId)
        val gutschrift = draft(debtorId = debtorId, precedingId = original.id)
        write { repository.upsertBooking(gutschrift.id, " 8400 ", "3") }

        val aggregate = assertNotNull(write { repository.loadAggregate(gutschrift.id) })
        assertEquals(original.id, aggregate.preceding?.id)
        assertEquals("Muster AG", aggregate.debtor?.party?.name)
        assertEquals("8400", aggregate.booking?.revenueAccountNo)
        assertEquals("3", aggregate.booking?.buCode)
        assertNull(write { repository.loadAggregate(999_999L) })
    }

    @Test
    fun `liveForBill skips cancelled invoices and hasLiveInvoiceForBill can exclude one`() {
        val bill = stub("bill")
        assertNull(write { repository.liveForBill(bill) })
        assertFalse(write { repository.hasLiveInvoiceForBill(bill) })

        val first = draft(billId = bill)
        assertEquals(first.id, write { repository.liveForBill(bill) }?.id)
        assertTrue(write { repository.hasLiveInvoiceForBill(bill) })
        assertFalse(write { repository.hasLiveInvoiceForBill(bill, excludingInvoiceId = first.id) })

        setStatus(first.id, SalesInvoiceStatus.CANCELLED)
        assertNull(write { repository.liveForBill(bill) })
        assertFalse(write { repository.hasLiveInvoiceForBill(bill) })
    }

    @Test
    fun `a second live invoice for one bill is refused, a cancelled one frees the slot`() {
        val bill = stub("bill")
        val first = draft(billId = bill)

        val error =
            try {
                draft(billId = bill)
                fail("a second live invoice for bill $bill was accepted")
            } catch (e: Exception) {
                e
            }
        assertTrue(engine.errors.violates(error, ONE_LIVE_PER_BILL_KEY), "violation not recognised: $error")
        assertEquals(first.id, write { repository.liveForBill(bill) }?.id, "the refused insert left nothing behind")

        setStatus(first.id, SalesInvoiceStatus.CANCELLED)
        val second = draft(billId = bill)
        assertEquals(second.id, write { repository.liveForBill(bill) }?.id)
    }

    @Test
    fun `billLinksFor maps every existing invoice to its bill across chunks, standalone ones to null`() {
        val bill = stub("bill")
        val fromBill = draft(billId = bill)
        val standalone = draft()
        val ids = listOf(fromBill.id) + (100_000L until 101_200L) + listOf(standalone.id, fromBill.id)

        val links = write { repository.billLinksFor(ids) }

        assertEquals(mapOf(fromBill.id to bill, standalone.id to null), links)
        assertEquals(emptyMap(), write { repository.billLinksFor(emptyList()) })
    }

    @Test
    fun `replaceDraftContent rewrites a draft whole and refuses an issued invoice`() {
        val promotion = stub("bill_promotion")
        val created =
            write {
                repository.createDraft(
                    NewSalesInvoice(
                        shopId = 1L,
                        revenueOrigin = RevenueOrigin.STANDALONE,
                        buyer = SalesInvoiceParty("Alt"),
                        issueDate = now,
                        serviceDate = now,
                        totals = SalesInvoiceTotals(allowanceTotal = BigDecimal.ONE, chargeTotal = BigDecimal.ONE),
                        lines = listOf(line(1, "old"), line(2, "old 2")),
                        allowances =
                            listOf(
                                NewSalesInvoiceAllowance(
                                    1,
                                    false,
                                    BigDecimal.ONE,
                                    "S",
                                    BigDecimal("19"),
                                    BigDecimal.ZERO,
                                    BigDecimal.ONE,
                                    billPromotionId = promotion,
                                ),
                            ),
                    ),
                )
            }
        now = LocalDateTime.parse("2026-07-02T09:00:00")

        assertTrue(write { repository.replaceDraftContent(created.id, content(" Neu GmbH ", "  ")) })

        val aggregate = assertNotNull(write { repository.loadAggregate(created.id) })
        assertEquals("Neu GmbH", aggregate.header.buyer.name)
        assertNull(aggregate.header.buyer.vatId, "a blank optional is stored as NULL")
        assertEquals(BigDecimal("20.0000"), aggregate.header.totals.lineNetTotal)
        assertEquals(BigDecimal("20.0000"), aggregate.header.totals.taxExclusiveTotal)
        assertEquals(BigDecimal("23.8000"), aggregate.header.totals.taxInclusiveTotal)
        assertNull(aggregate.header.totals.allowanceTotal)
        assertNull(aggregate.header.totals.chargeTotal)
        assertEquals(now, aggregate.header.updatedAt)
        assertEquals(listOf(1), aggregate.lines.map { it.lineNo })
        assertEquals(listOf("Neu"), aggregate.lines.map { it.itemName })
        assertEquals(1, aggregate.vatBreakdown.size)
        assertTrue(aggregate.allowances.isEmpty())

        setStatus(created.id, SalesInvoiceStatus.ISSUED)
        assertFalse(write { repository.replaceDraftContent(created.id, content("Später", null)) })
        assertEquals("Neu GmbH", write { repository.findById(created.id) }?.buyer?.name)
        assertFalse(write { repository.replaceDraftContent(999_999L, content("x", null)) })
    }

    @Test
    fun `deleteDraft removes a draft with its children and refuses an issued invoice`() {
        val draft =
            write {
                repository.createDraft(
                    NewSalesInvoice(1L, RevenueOrigin.STANDALONE, SalesInvoiceParty("x"), now, now, lines = listOf(line(1, "a"))),
                )
            }
        val issued = draft()
        setStatus(issued.id, SalesInvoiceStatus.ISSUED)

        assertTrue(write { repository.deleteDraft(draft.id) })
        assertNull(write { repository.findById(draft.id) })
        assertFalse(write { repository.deleteDraft(issued.id) })
        assertNotNull(write { repository.findById(issued.id) })
    }

    @Test
    fun `upsertBooking inserts only with a value, updates an existing row, trims and blanks to NULL`() {
        val invoice = draft()
        write { repository.upsertBooking(invoice.id, null, null) }
        assertNull(write { repository.loadAggregate(invoice.id) }?.booking, "no values, no row")

        write { repository.upsertBooking(invoice.id, "8400", null) }
        assertEquals("8400", write { repository.loadAggregate(invoice.id) }?.booking?.revenueAccountNo)

        write { repository.upsertBooking(invoice.id, "  ", " 9 ") }
        val booking = assertNotNull(write { repository.loadAggregate(invoice.id) }?.booking)
        assertNull(booking.revenueAccountNo)
        assertEquals("9", booking.buCode)
    }

    @Test
    fun `list filters by status, type, open residual, overdue and debtor, newest first with an id tie-break`() {
        val party = write { AccountingTestRows.party(engine, "Muster AG") }
        val debtorId = write { AccountingTestRows.debtor(engine, party) }
        val openByDue = draft(issueDate = "2026-03-02T10:00:00", due = "5.0000", debtorId = debtorId)
        val settled = draft(issueDate = "2026-03-02T10:00:00", open = "0.0000", due = "5", gross = "5")
        val openByGross = draft(issueDate = "2026-03-01T10:00:00", gross = "7.1234")
        val negative = draft(issueDate = "2026-03-03T10:00:00", open = "-1")
        val stillDraft = draft(issueDate = "2026-03-04T10:00:00", open = "9")
        // Reversed by a Gutschrift: a positive residual, but not a live obligation.
        val cancelled = draft(issueDate = "2026-02-27T10:00:00", open = "9")
        // A stated zero amount_due closes the invoice; the gross behind it is not reached.
        val zeroDue = draft(issueDate = "2026-02-28T10:00:00", due = "0", gross = "5")
        listOf(openByDue, settled, openByGross, negative, zeroDue).forEach { setStatus(it.id, SalesInvoiceStatus.ISSUED) }
        setStatus(cancelled.id, SalesInvoiceStatus.CANCELLED)
        exec("UPDATE sales_invoice SET due_date = ${stamp("2026-03-10T00:00:00")} WHERE id = ${openByDue.id}")
        exec("UPDATE sales_invoice SET due_date = ${stamp("2026-03-20T00:00:00")} WHERE id = ${openByGross.id}")
        exec("UPDATE sales_invoice SET invoice_type_code = '381' WHERE id = ${negative.id}")

        fun ids(filter: SalesInvoiceListFilter) = write { repository.list(filter, 50, 0) }.map { it.id }

        assertEquals(
            listOf(stillDraft.id, negative.id, settled.id, openByDue.id, openByGross.id, zeroDue.id, cancelled.id),
            ids(SalesInvoiceListFilter()),
            "issue_date DESC, then id DESC for the two invoices of 2026-03-02",
        )
        assertEquals(listOf(stillDraft.id), ids(SalesInvoiceListFilter(status = "DRAFT")))
        assertEquals(listOf(cancelled.id), ids(SalesInvoiceListFilter(status = "CANCELLED")))
        assertEquals(listOf(negative.id), ids(SalesInvoiceListFilter(invoiceTypeCode = "381")))
        assertEquals(listOf(openByDue.id, openByGross.id), ids(SalesInvoiceListFilter(open = true)))
        val cutoff = LocalDateTime.parse("2026-03-20T00:00:00")
        assertEquals(listOf(openByDue.id), ids(SalesInvoiceListFilter(open = true, overdueBefore = cutoff)), "strictly before")
        assertEquals(listOf(openByDue.id), ids(SalesInvoiceListFilter(debtorId = debtorId)))
        assertEquals(7L, write { repository.count(SalesInvoiceListFilter()) })
        assertEquals(2L, write { repository.count(SalesInvoiceListFilter(open = true)) })
        assertEquals(listOf(settled.id, openByDue.id), write { repository.list(SalesInvoiceListFilter(), 2, 2) }.map { it.id })
    }

    @Test
    fun `standaloneBookedBetween selects issued and cancelled standalone invoices of the period, by number then id`() {
        fun numbered(
            issueDate: String,
            number: String,
            status: SalesInvoiceStatus,
            billId: Long? = null,
        ): Long {
            val invoice = draft(issueDate = issueDate, billId = billId)
            exec("UPDATE sales_invoice SET invoice_number = '$number', status = '${status.name}' WHERE id = ${invoice.id}")
            return invoice.id
        }
        // Inserted against number order, so an id order or an issue-date order would fail the assertion.
        val third = numbered("2026-08-01T00:00:00", "RE-2026-00003", SalesInvoiceStatus.ISSUED)
        val first = numbered("2026-08-31T23:59:59", "RE-2026-00001", SalesInvoiceStatus.CANCELLED)
        val second = numbered("2026-08-15T12:00:00", "RE-2026-00002", SalesInvoiceStatus.ISSUED)
        numbered("2026-08-10T10:00:00", "POS-1", SalesInvoiceStatus.ISSUED, billId = stub("bill"))
        draft(issueDate = "2026-08-10T10:00:00")
        numbered("2026-07-31T23:59:59", "RE-2026-00000", SalesInvoiceStatus.ISSUED)
        numbered("2026-09-01T00:00:00", "RE-2026-00004", SalesInvoiceStatus.ISSUED)

        val selected =
            write {
                repository.standaloneBookedBetween(
                    LocalDateTime.parse("2026-08-01T00:00:00"),
                    LocalDateTime.parse("2026-08-31T23:59:59"),
                )
            }

        assertEquals(listOf(first, second, third), selected.map { it.id }, "both bounds included; POS, DRAFT and out-of-period rows left out")
    }

    @Test
    fun `countIssuedWithoutDocument counts only issued invoices lacking their archive`() {
        val issuedBare = draft()
        val issuedArchived = draft()
        draft()
        setStatus(issuedBare.id, SalesInvoiceStatus.ISSUED)
        setStatus(issuedArchived.id, SalesInvoiceStatus.ISSUED)
        val document = write { AccountingTestRows.document(engine) }
        exec("UPDATE sales_invoice SET document_id = $document WHERE id = ${issuedArchived.id}")

        assertEquals(1L, write { repository.countIssuedWithoutDocument() })
    }

    @Test
    fun `markIssued is a compare-and-set on DRAFT and stamps number, issuer and time`() {
        val issuer = UUID.randomUUID().also { id -> write { AccountingTestRows.employee(engine, id) } }
        val invoice = draft()
        now = LocalDateTime.parse("2026-07-02T09:30:00")

        assertTrue(write { repository.markIssued(invoice.id, "RE-2026-00001", issuer) })
        val issued = write { repository.findById(invoice.id) }!!
        assertEquals(SalesInvoiceStatus.ISSUED, issued.status)
        assertEquals("RE-2026-00001", issued.invoiceNumber)
        assertEquals(issuer, issued.issuedBy)
        assertEquals(now, issued.issuedAt)
        assertEquals(now, issued.updatedAt)

        assertFalse(write { repository.markIssued(invoice.id, "RE-2026-00002", issuer) }, "an issued invoice is not a draft")
        assertFalse(write { repository.markIssued(999_999L, "RE-2026-00003", issuer) }, "a missing invoice is not a draft")
        assertEquals("RE-2026-00001", write { repository.findById(invoice.id) }!!.invoiceNumber, "the lost CAS wrote nothing")
    }

    @Test
    fun `markCancelled is a compare-and-set on ISSUED and records who, when and why`() {
        val by = UUID.randomUUID().also { id -> write { AccountingTestRows.employee(engine, id) } }
        val draftOnly = draft()
        val issued = draft()
        setStatus(issued.id, SalesInvoiceStatus.ISSUED)
        now = LocalDateTime.parse("2026-07-03T11:00:00")

        assertFalse(write { repository.markCancelled(draftOnly.id, by, "Tippfehler") }, "a draft cannot be cancelled")
        assertTrue(write { repository.markCancelled(issued.id, by, "Tippfehler") })
        val cancelled = write { repository.findById(issued.id) }!!
        assertEquals(SalesInvoiceStatus.CANCELLED, cancelled.status)
        assertEquals(by, cancelled.cancelledBy)
        assertEquals(now, cancelled.cancelledAt)
        assertEquals("Tippfehler", cancelled.cancellationReason)
        assertFalse(write { repository.markCancelled(issued.id, by, "nochmal") }, "a cancelled invoice is not issued")
        assertEquals("Tippfehler", write { repository.findById(issued.id) }!!.cancellationReason)
        assertEquals(SalesInvoiceStatus.DRAFT, write { repository.findById(draftOnly.id) }!!.status)
    }

    @Test
    fun `applyIssueSettlement writes the issue-time money split, note, reference and payload at scale 4`() {
        val invoice = draft(gross = "119")

        write {
            repository.applyIssueSettlement(
                invoice.id,
                SalesInvoiceIssueSettlement(
                    revenueOrigin = RevenueOrigin.POS_RECEIVABLE,
                    prepaidAmount = BigDecimal("19.00005"),
                    amountDue = BigDecimal("100"),
                    openAmount = BigDecimal("100"),
                    notes = "Restbetrag offen",
                    paymentReference = "RE-2026-00009",
                    tseQrCodePayload = "V0;kasse;payload",
                ),
            )
        }

        val stored = write { repository.findById(invoice.id) }!!
        assertEquals(RevenueOrigin.POS_RECEIVABLE, stored.revenueOrigin)
        assertEquals(BigDecimal("19.0001"), stored.totals.prepaidAmount)
        assertEquals(BigDecimal("100.0000"), stored.totals.amountDue)
        assertEquals(BigDecimal("100.0000"), stored.totals.openAmount)
        assertEquals(BigDecimal("119.0000"), stored.totals.taxInclusiveTotal, "the totals it does not own are untouched")
        assertEquals("Restbetrag offen", stored.notes)
        assertEquals("RE-2026-00009", stored.paymentReference)
        assertEquals("V0;kasse;payload", stored.tse.qrCodePayload)
    }

    @Test
    fun `linkDocument points the invoice at its archive and insertBooking writes the row as given`() {
        val invoice = draft()
        val document = write { AccountingTestRows.document(engine) }

        write {
            repository.linkDocument(invoice.id, document)
            repository.insertBooking(invoice.id, revenueAccountNo = null, buCode = null)
        }

        assertEquals(document, write { repository.findById(invoice.id) }!!.documentId)
        val booking = assertNotNull(write { repository.loadAggregate(invoice.id) }!!.booking, "a booking row even with no values")
        assertNull(booking.revenueAccountNo)
        assertNull(booking.buCode)
    }

    private fun line(
        lineNo: Int,
        name: String,
        sourceOrderItemId: Long? = null,
    ) = NewSalesInvoiceLine(
        lineNo = lineNo,
        itemName = name,
        quantity = BigDecimal.ONE,
        netUnitPrice = BigDecimal("8.4034"),
        lineNetAmount = BigDecimal("8.4034"),
        vatRate = BigDecimal("19"),
        vatAmount = BigDecimal("1.5966"),
        lineGrossAmount = BigDecimal("10"),
        grossUnitPrice = BigDecimal("10"),
        sourceOrderItemId = sourceOrderItemId,
    )

    private fun content(
        buyerName: String,
        vatId: String?,
    ) = StandaloneInvoiceContent(
        buyerName = buyerName,
        buyerVatId = vatId,
        buyerStreet = null,
        buyerZip = null,
        buyerCity = null,
        buyerCountry = null,
        buyerEmail = null,
        serviceDate = now,
        dueDate = null,
        paymentTermsText = null,
        notes = null,
        lines =
            listOf(
                StandaloneLineContent(
                    "Neu",
                    null,
                    BigDecimal.ONE,
                    "C62",
                    BigDecimal("23.80"),
                    BigDecimal("20"),
                    BigDecimal("20"),
                    BigDecimal("19"),
                    "S",
                    BigDecimal("3.8"),
                    BigDecimal("23.8"),
                ),
            ),
        vatRows = listOf(StandaloneVatRowContent(BigDecimal("19"), "S", BigDecimal("20"), BigDecimal("3.8"))),
        lineNetTotal = BigDecimal("20"),
        taxTotal = BigDecimal("3.8"),
        taxInclusiveTotal = BigDecimal("23.8"),
    )
}
