package org.example.project.features.salesinvoice

import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.runBlocking
import org.example.project.core.domain.dto.bill.BillDto
import org.example.project.core.domain.dto.payment.PaymentDto
import org.example.project.core.domain.dto.salesinvoice.SalesInvoiceDto
import org.example.project.core.domain.enums.salesinvoice.SalesInvoiceStatus
import org.example.project.core.error.PosErrorCode
import org.example.project.features.allocation.domain.models.AllocationSourceKind
import org.example.project.features.bill.data.service.BillNumberTracker
import org.example.project.features.bill.domain.service.BillService
import org.example.project.features.employee.domain.models.EmployeeRecord
import org.example.project.features.salesinvoice.data.service.ClearingBillWriter
import org.example.project.features.salesinvoice.domain.service.InvoiceBuyer
import org.example.project.features.salesinvoice.domain.service.SalesInvoiceService
import org.example.project.infrastructure.errors.PosException
import org.example.project.testutils.seed.TestDbScope
import org.example.project.testutils.seed.createProduct
import org.example.project.testutils.seed.invoicing.deviceTerminal
import org.example.project.testutils.seed.invoicing.invoicingTestApp
import org.example.project.testutils.seed.invoicing.salesInvoices
import org.example.project.testutils.seed.sales.receivablePaymentType
import org.example.project.testutils.seed.sales.setPaymentTypeActive
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.koin.core.context.GlobalContext
import java.math.BigDecimal
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Slice 4c-2c: a receivable opened at the till (`POS_RECEIVABLE`) is cleared at the counter by
 * `settleAtTill`, which writes one TSE-signed clearing [Bill] carrying no order items and no VAT
 * detail, its single payment leg, and the `TILL_RECEIPT` allocation that drops `open_amount`.
 *
 * Bills are built through `BillService.createBill`, like [BillReceivableGuardTest], so the settlement
 * that opens the receivable runs on the real path rather than being written by hand.
 *
 * On TestDb since step 5 S4j: master data through the repositories, the clearing bill, its payments and the
 * allocations read with plain SQL, the archive in a temp storage directory.
 */
@Tag("testdb")
@DisplayName("Clearing a till receivable at the counter")
class TillClearingTest {
    private val deviceId = "till-clear-device"

    /** Reserved bill numbers leak across tests otherwise — same reason as BillReceivableGuardTest. */
    @AfterEach
    fun resetBillNumberTracker() = BillNumberTracker.clearAll()

    private val buyer =
        InvoiceBuyer(name = "Catering Nord GmbH", street = "Hafenweg 3", zip = "20457", city = "Hamburg")

    private fun invoices(): SalesInvoiceService = GlobalContext.get().get()

    private lateinit var db: TestDbScope

    private fun seedTerminal() = db.seed.deviceTerminal(deviceId, "TILL-CLEAR-CLIENT")

    /** One 80.00 @19% OPEN item on a fresh session owned by [admin]; returns (itemId, sessionId). */
    private fun seedOrderItem(
        admin: EmployeeRecord,
        suffix: String,
    ): Pair<Long, Long> {
        val seed = db.seed
        val vat19 = seed.defaultVatRates().first()
        val tws = seed.tableWithSession("TC_$suffix", owner = admin.id)
        val category = seed.category("TC Cat $suffix")
        val product =
            seed.createProduct(
                categoryId = category.id,
                productName = "TC Product $suffix",
                productNumber = "TC_$suffix",
                price = BigDecimal("80.0000"),
            )
        val itemId = seed.orderItem(tws.sessionId, product.id, "80.00", vat19)
        return itemId to tws.sessionId
    }

    private fun receivableType(name: String): Long = db.seed.receivablePaymentType(name)

    private fun scenario(block: () -> Unit) =
        invoicingTestApp(setupData = { it.seed.shop() }) { _, scope ->
            db = scope
            block()
        }

    /** Settles one 80.00 bill fully on account and returns its id. */
    private fun settleOnAccount(
        admin: EmployeeRecord,
        suffix: String,
        transfer: Long,
    ): Long {
        val (itemId, sessionId) = seedOrderItem(admin, suffix)
        seedTerminal()
        return runBlocking {
            GlobalContext.get().get<BillService>().createBill(
                employeeId = admin.id.toString(),
                deviceId = deviceId,
                request =
                    BillDto.CreateBillRequestDto(
                        tableSessionId = sessionId,
                        orderItems = listOf(itemId),
                        billAmount = "80.00",
                        tips = "0.00",
                        payments = listOf(PaymentDto.PaymentRequest("80.00", transfer)),
                    ),
            )
        }.billId
    }

    /** Opens an ISSUED, fully-open POS_RECEIVABLE invoice of 80.00 and returns its id. */
    private fun issuedReceivable(
        admin: EmployeeRecord,
        suffix: String,
        transfer: Long,
    ): Long {
        val billId = settleOnAccount(admin, suffix, transfer)
        val draftId = runBlocking { invoices().createFromBill(billId, buyer, createdBy = null) }.id
        runBlocking { invoices().issue(draftId, issuedBy = admin.id) }
        return draftId
    }

    /** The clearing bill of [invoiceId] (`bill.clears_sales_invoice_id`): its row, or null. */
    private fun clearingBillFor(invoiceId: Long): Map<String, Any?>? =
        db.sql.rows("SELECT id, clears_sales_invoice_id, bill_amount FROM bill WHERE clears_sales_invoice_id = ?", invoiceId).firstOrNull()

    private fun Map<String, Any?>.billId(): Long = (this["id"] as Number).toLong()

    /** The Kassenbeleg payload `settleAtTill` hands the signer for [bill], built from its stored rows. */
    private fun clearingPayload(bill: Map<String, Any?>): String = db.seed.read { GlobalContext.get().get<ClearingBillWriter>().processDataOf(bill.billId()) }

    @Test
    fun `a cash clearing closes the receivable and books a payment-only bill`() =
        scenario {
            val admin = db.seed.admin(employeeNumber = "TC_A", username = "tc_a")
            val transfer = receivableType("Ueberweisung_TC_A")
            val cash = db.seed.paymentType("Bar_TC_A", isCash = true)
            val invoiceId = issuedReceivable(admin, "A", transfer)

            runBlocking {
                invoices().settleAtTill(
                    invoiceId = invoiceId,
                    request = SalesInvoiceDto.SettleAtTillRequestDto(cash.id, "80.00"),
                    employeeId = admin.id,
                    deviceId = deviceId,
                )
            }

            run {
                val bill = assertNotNull(clearingBillFor(invoiceId), "a clearing bill was written")
                assertEquals(invoiceId, (bill["clears_sales_invoice_id"] as Number).toLong())
                assertEquals(0, BigDecimal("80.00").compareTo(bill["bill_amount"] as BigDecimal), "billAmount is the tender")
                assertEquals(0L, db.sql.long("SELECT count(*) FROM bill_vat_detail WHERE bill_id = ?", bill.billId()), "a clearing carries no VAT detail")
                val payments = db.sql.rows("SELECT amount, creates_receivable FROM payment WHERE bill_id = ? ORDER BY id", bill.billId())
                assertEquals(1, payments.size, "one payment leg, no order items")
                assertEquals(0, BigDecimal("80.00").compareTo(payments.first()["amount"] as BigDecimal))
                assertTrue(!(payments.first()["creates_receivable"] as Boolean), "the clearing tender opens no receivable")
                assertEquals(CASH_PAYLOAD, clearingPayload(bill), "the signed Kassenbeleg: no VAT, the tender as Bar")

                val invoice = db.salesInvoices.findById(invoiceId)!!
                assertEquals(0, BigDecimal.ZERO.compareTo(invoice.openAmount), "the receivable is closed")

                val allocations = db.sql.rows("SELECT source_kind, bill_id FROM payment_allocation WHERE sales_invoice_id = ? ORDER BY id", invoiceId)
                assertEquals(1, allocations.size, "one TILL_RECEIPT allocation")
                assertEquals(AllocationSourceKind.TILL_RECEIPT.name, allocations.first()["source_kind"])
                assertEquals(bill.billId(), (allocations.first()["bill_id"] as Number?)?.toLong())
            }
        }

    @Test
    fun `a card clearing closes the receivable with the chosen tender`() =
        scenario {
            val admin = db.seed.admin(employeeNumber = "TC_B", username = "tc_b")
            val transfer = receivableType("Ueberweisung_TC_B")
            val card = db.seed.paymentType("Karte_TC_B", isCash = false)
            val invoiceId = issuedReceivable(admin, "B", transfer)

            runBlocking {
                invoices().settleAtTill(
                    invoiceId = invoiceId,
                    request = SalesInvoiceDto.SettleAtTillRequestDto(card.id, "80.00"),
                    employeeId = admin.id,
                    deviceId = deviceId,
                )
            }

            run {
                val bill = assertNotNull(clearingBillFor(invoiceId))
                assertEquals(
                    card.id,
                    db.sql.longs("SELECT payment_type_id FROM payment WHERE bill_id = ? ORDER BY id", bill.billId()).first(),
                    "the card tender was booked",
                )
                assertEquals(CARD_PAYLOAD, clearingPayload(bill), "the signed Kassenbeleg: no VAT, the tender as Unbar")
                val invoice = db.salesInvoices.findById(invoiceId)!!
                assertEquals(0, BigDecimal.ZERO.compareTo(invoice.openAmount), "the receivable is closed")
            }
        }

    @Test
    fun `a partial clearing leaves the rest open and the invoice ISSUED`() =
        scenario {
            val admin = db.seed.admin(employeeNumber = "TC_C", username = "tc_c")
            val transfer = receivableType("Ueberweisung_TC_C")
            val cash = db.seed.paymentType("Bar_TC_C", isCash = true)
            val invoiceId = issuedReceivable(admin, "C", transfer)

            runBlocking {
                invoices().settleAtTill(
                    invoiceId = invoiceId,
                    request = SalesInvoiceDto.SettleAtTillRequestDto(cash.id, "50.00"),
                    employeeId = admin.id,
                    deviceId = deviceId,
                )
            }

            run {
                val invoice = db.salesInvoices.findById(invoiceId)!!
                assertEquals(0, BigDecimal("30.00").compareTo(invoice.openAmount), "30.00 of 80.00 remains open")
                assertEquals(SalesInvoiceStatus.ISSUED, invoice.status, "a partial payment does not close it")
            }
        }

    @Test
    fun `a receivable-creating tender is refused and writes no bill`() =
        scenario {
            val admin = db.seed.admin(employeeNumber = "TC_D", username = "tc_d")
            val transfer = receivableType("Ueberweisung_TC_D")
            val onAccount = receivableType("Ziel_TC_D")
            val invoiceId = issuedReceivable(admin, "D", transfer)

            val error =
                assertFailsWith<PosException> {
                    runBlocking {
                        invoices().settleAtTill(
                            invoiceId = invoiceId,
                            request = SalesInvoiceDto.SettleAtTillRequestDto(onAccount, "80.00"),
                            employeeId = admin.id,
                            deviceId = deviceId,
                        )
                    }
                }

            assertEquals(PosErrorCode.SALES_INVOICE_TENDER_NOT_SETTLING, error.code)
            run {
                assertNull(clearingBillFor(invoiceId), "a refused settlement writes no bill")
                assertEquals(
                    0,
                    BigDecimal("80.00").compareTo(db.salesInvoices.findById(invoiceId)!!.openAmount),
                    "the receivable is untouched",
                )
            }
        }

    /** MD-06: a deactivated tender takes no new money, a till clearing included. */
    @Test
    fun `a deactivated tender is refused with 409 and writes no bill`() =
        scenario {
            val admin = db.seed.admin(employeeNumber = "TC_I", username = "tc_i")
            val transfer = receivableType("Ueberweisung_TC_I")
            val retired = db.seed.paymentType("EC_TC_I", isCash = false).also { db.seed.setPaymentTypeActive(it.id, false) }
            val invoiceId = issuedReceivable(admin, "I", transfer)

            val error =
                assertFailsWith<PosException> {
                    runBlocking {
                        invoices().settleAtTill(
                            invoiceId = invoiceId,
                            request = SalesInvoiceDto.SettleAtTillRequestDto(retired.id, "80.00"),
                            employeeId = admin.id,
                            deviceId = deviceId,
                        )
                    }
                }

            assertEquals(PosErrorCode.PAYMENT_TYPE_INACTIVE, error.code)
            assertEquals(HttpStatusCode.Conflict, error.httpStatus)
            run {
                assertNull(clearingBillFor(invoiceId), "a refused settlement writes no bill")
                assertEquals(0, BigDecimal("80.00").compareTo(db.salesInvoices.findById(invoiceId)!!.openAmount))
            }
        }

    @Test
    fun `an overpayment is refused and leaves the receivable open`() =
        scenario {
            val admin = db.seed.admin(employeeNumber = "TC_E", username = "tc_e")
            val transfer = receivableType("Ueberweisung_TC_E")
            val cash = db.seed.paymentType("Bar_TC_E", isCash = true)
            val invoiceId = issuedReceivable(admin, "E", transfer)

            val error =
                assertFailsWith<PosException> {
                    runBlocking {
                        invoices().settleAtTill(
                            invoiceId = invoiceId,
                            request = SalesInvoiceDto.SettleAtTillRequestDto(cash.id, "100.00"),
                            employeeId = admin.id,
                            deviceId = deviceId,
                        )
                    }
                }

            assertEquals(PosErrorCode.SALES_INVOICE_OVERPAYMENT, error.code)
            run {
                assertNull(clearingBillFor(invoiceId))
                assertEquals(
                    0,
                    BigDecimal("80.00").compareTo(db.salesInvoices.findById(invoiceId)!!.openAmount),
                    "80.00 stays open",
                )
            }
        }

    @Test
    fun `a standalone invoice cannot be cleared at the till`() =
        scenario {
            val admin = db.seed.admin(employeeNumber = "TC_F", username = "tc_f")
            val cash = db.seed.paymentType("Bar_TC_F", isCash = true)

            val standaloneId =
                runBlocking {
                    invoices()
                        .createStandaloneAsDto(
                            request =
                                SalesInvoiceDto.CreateStandaloneRequestDto(
                                    buyerName = "Kanzlei Maas",
                                    serviceDate = "2026-08-18T00:00:00",
                                    lines =
                                        listOf(
                                            SalesInvoiceDto.StandaloneLineInputDto(
                                                itemName = "Beratung",
                                                quantity = "1",
                                                grossUnitPrice = "119.00",
                                                vatRate = "19.00",
                                            ),
                                        ),
                                ),
                            createdBy = null,
                        ).id
                }
            runBlocking { invoices().issue(standaloneId, issuedBy = admin.id) }

            val error =
                assertFailsWith<PosException> {
                    runBlocking {
                        invoices().settleAtTill(
                            invoiceId = standaloneId,
                            request = SalesInvoiceDto.SettleAtTillRequestDto(cash.id, "119.00"),
                            employeeId = admin.id,
                            deviceId = deviceId,
                        )
                    }
                }

            assertEquals(PosErrorCode.SALES_INVOICE_ORIGIN_MISMATCH, error.code)
            assertTrue(
                error.message?.contains("STANDALONE") == true,
                "the refusal names why a standalone cannot be cleared here, was: ${error.message}",
            )
        }

    @Test
    fun `a draft receivable cannot be cleared at the till`() =
        scenario {
            val admin = db.seed.admin(employeeNumber = "TC_G", username = "tc_g")
            val transfer = receivableType("Ueberweisung_TC_G")
            val cash = db.seed.paymentType("Bar_TC_G", isCash = true)
            val billId = settleOnAccount(admin, "G", transfer)
            // A draft — createFromBill without issue.
            val draftId = runBlocking { invoices().createFromBill(billId, buyer, createdBy = null) }.id

            val error =
                assertFailsWith<PosException> {
                    runBlocking {
                        invoices().settleAtTill(
                            invoiceId = draftId,
                            request = SalesInvoiceDto.SettleAtTillRequestDto(cash.id, "80.00"),
                            employeeId = admin.id,
                            deviceId = deviceId,
                        )
                    }
                }

            assertEquals(PosErrorCode.SALES_INVOICE_NOT_ISSUABLE, error.code)
            run {
                assertNull(clearingBillFor(draftId), "a draft opens no clearing bill")
            }
        }

    private companion object {
        /** A clearing bill carries no VAT detail, so every VAT bucket is zero and the whole tender is the payment. */
        const val CASH_PAYLOAD = "Beleg^0.00_0.00_0.00_0.00_0.00^80.00:Bar"
        const val CARD_PAYLOAD = "Beleg^0.00_0.00_0.00_0.00_0.00^80.00:Unbar"
    }
}
